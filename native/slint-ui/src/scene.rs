//! One Slint window per visible page. Slint owns layout, pointer grabs,
//! scrolling, transitions and hit testing. The map is never part of this surface.
use super::*;
use std::collections::HashMap;

pub(super) trait Panel {
    fn update(&self, model: &str, dark: bool, font_scale: f32);
    fn action(&self) -> i32;
    // Optional viewport snapshots share the command channel, never replacing
    // a user action or scheduling a frame of their own.
    fn viewport_change(&self) -> i32 { 0 }
    fn reduce_motion(&self, reduced: bool);
    fn hide(&self);
}

struct Scene {
    panel: Box<dyn Panel>,
    window: Rc<MinimalSoftwareWindow>,
    size: (usize, usize, f32),
    reduced: bool,
}

thread_local! {
    static WINDOWS: RefCell<HashMap<i32, Scene>> = RefCell::new(HashMap::new());
}

impl Drop for Scene {
    fn drop(&mut self) {
        self.panel.hide();
    }
}

impl Scene {
    fn new(kind: i32) -> Option<Self> {
        platform(RepaintBufferType::ReusedBuffer)?;
        let panel = match kind {
            1 => super::sheet::create(),
            9 => super::point::create(),
            10 => super::popup::create(),
            11 => super::guide::create(),
            12 => super::watch_picker::create(),
            13 => super::line::create(),
            14 => super::wind::create(),
            8 => super::places_editor::create(),
            2 => super::places::create(),
            3 => super::transport::create(),
            4 => super::menu::create(),
            5 => super::trip::create(),
            6 => super::options::create(),
            7 => super::offline::create(),
            _ => None,
        }?;
        let window = ALLOCATED.take()?;
        Some(Self {
            panel,
            window,
            size: (0, 0, 0.),
            reduced: false,
        })
    }

    fn dispatch(&mut self, f: Frame, model: Option<&str>) {
        let size = (f.width, f.height, f.density);
        if self.size != size {
            self.window.dispatch_event(WindowEvent::ScaleFactorChanged {
                scale_factor: f.density,
            });
            self.window
                .set_size(PhysicalSize::new(f.width as u32, f.height as u32));
            self.size = size;
        }
        let reduced = f.flags & 4 != 0;
        if self.reduced != reduced {
            self.panel.reduce_motion(reduced);
            self.reduced = reduced;
        }
        if let Some(model) = model {
            self.panel.update(model, f.flags & 1 != 0, f.font_scale);
        }
        let button = PointerEventButton::Left;
        let position = LogicalPosition::new(f.x / f.density, f.y / f.density);
        let event = match f.event {
            0 => WindowEvent::PointerPressed { position, button },
            1 => WindowEvent::PointerReleased { position, button },
            2 => WindowEvent::PointerMoved { position },
            3 => {
                self.window.dispatch_event(WindowEvent::PointerReleased {
                    position: LogicalPosition::new(-10., -10.),
                    button,
                });
                self.panel.action();
                WindowEvent::PointerExited
            }
            8 => WindowEvent::PointerScrolled {
                position,
                delta_x: 0.,
                delta_y: (f.flags >> 8) as f32 / f.density,
            },
            _ => return,
        };
        self.window.dispatch_event(event);
    }

    // Keep the 32-bit action independent from redraw and timer metadata.
    // A resting panel never requests continuous Choreographer callbacks.
    fn result(&self, changed: bool) -> i64 {
        let after = if self.window.has_active_animations() {
            1
        } else {
            slint::platform::duration_until_next_timer_update()
                .map_or(0, |d| d.as_millis().clamp(1, 60_000) as i64)
        };
        let mut command = self.panel.action();
        if command == 0 { command = self.panel.viewport_change(); }
        ((command as i64) << 32) | (after << 1) | i64::from(changed)
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{
        objects::{JClass, JObject, JString},
        sys::jobject,
        JNIEnv,
    };
    use std::ffi::c_void;

    #[repr(C)]
    #[derive(Default)]
    struct Info {
        width: u32,
        height: u32,
        stride: u32,
        format: i32,
        flags: u32,
    }
    #[link(name = "jnigraphics")]
    extern "C" {
        fn AndroidBitmap_getInfo(
            env: *mut jni::sys::JNIEnv,
            image: jobject,
            info: *mut Info,
        ) -> i32;
        fn AndroidBitmap_lockPixels(
            env: *mut jni::sys::JNIEnv,
            image: jobject,
            pixels: *mut *mut c_void,
        ) -> i32;
        fn AndroidBitmap_unlockPixels(env: *mut jni::sys::JNIEnv, image: jobject) -> i32;
    }
    struct Lock(*mut jni::sys::JNIEnv, jobject);
    impl Drop for Lock {
        fn drop(&mut self) {
            // SAFETY: created only on successful lock within the same JNI call.
            unsafe {
                AndroidBitmap_unlockPixels(self.0, self.1);
            }
        }
    }

    fn draw(scene: &Scene, env: &JNIEnv, bitmap: &JObject) -> Option<bool> {
        let (w, h, _) = scene.size;
        let mut ok = true;
        let changed = scene.window.draw_if_needed(|renderer| {
            let mut info = Info::default();
            let mut data = std::ptr::null_mut();
            let (raw, obj) = (env.get_raw(), bitmap.as_raw());
            // SAFETY: Java retains a mutable ARGB_8888 Bitmap on the UI thread.
            // Validate actual dimensions, stride and RGBA_8888 format before
            // accessing the locked memory. No slice lives beyond the guard.
            unsafe {
                if AndroidBitmap_getInfo(raw, obj, &mut info) != 0
                    || info.format != 1
                    || info.width as usize != w
                    || info.height as usize != h
                    || info.stride % 4 != 0
                    || info.stride as usize / 4 < w
                    || u64::from(info.stride) * h as u64 > 64 * 1024 * 1024
                    || AndroidBitmap_lockPixels(raw, obj, &mut data) != 0
                {
                    ok = false;
                    return;
                }
                let _guard = Lock(raw, obj);
                if data.is_null() {
                    ok = false;
                    return;
                }
                let stride = info.stride as usize / 4;
                let pixels = std::slice::from_raw_parts_mut(data.cast::<Pixel>(), stride * h);
                renderer.render(pixels, stride);
            }
        });
        ok.then_some(changed)
    }

    #[no_mangle]
    pub extern "system" fn Java_app_sloi_map_SlintScene_frame(
        mut env: JNIEnv,
        _: JClass,
        id: i32,
        kind: i32,
        bitmap: JObject,
        width: i32,
        height: i32,
        density: f32,
        font_scale: f32,
        flags: i32,
        model: JString,
        event: i32,
        x: f32,
        y: f32,
    ) -> i64 {
        if !(1..=8192).contains(&width)
            || !(1..=8192).contains(&height)
            || !(0.5..=10.).contains(&density)
            || !(0.5..=3.).contains(&font_scale)
            || !x.is_finite()
            || !y.is_finite()
            || bitmap.is_null()
        {
            return -1;
        }
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let update = if model.is_null() {
                None
            } else {
                Some(String::from(env.get_string(&model).ok()?))
            };
            slint::platform::update_timers_and_animations();
            WINDOWS.with_borrow_mut(|all| {
                if let std::collections::hash_map::Entry::Vacant(entry) = all.entry(id) {
                    update.as_ref()?;
                    entry.insert(Scene::new(kind)?);
                }
                let scene = all.get_mut(&id)?;
                scene.dispatch(
                    Frame {
                        width: width as usize,
                        height: height as usize,
                        density,
                        font_scale,
                        flags,
                        event,
                        x,
                        y,
                    },
                    update.as_deref(),
                );
                let changed = draw(scene, &env, &bitmap)?;
                Some(scene.result(changed))
            })
        }))
        .ok()
        .flatten()
        .unwrap_or(-1)
    }
    #[no_mangle]
    pub extern "system" fn Java_app_sloi_map_SlintScene_dispose(_: JNIEnv, _: JClass, id: i32) {
        let _ = std::panic::catch_unwind(|| {
            WINDOWS.with_borrow_mut(|windows| {
                windows.remove(&id);
            })
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn frame(event: i32, x: f32, y: f32) -> Frame {
        Frame {
            event,
            x,
            y,
            width: 380,
            height: 220,
            density: 1.,
            font_scale: 1.,
            flags: 0,
        }
    }
    fn tap(scene: &mut Scene, x: f32, y: f32, cancel: bool) -> i32 {
        let height = scene.size.1;
        scene.dispatch(Frame { height, ..frame(0, x, y) }, None);
        scene.dispatch(Frame { height, ..frame(if cancel { 3 } else { 1 }, x, y) }, None);
        (scene.result(true) >> 32) as i32
    }
    fn layout(scene: &mut Scene, model: &str) {
        layout_at(scene, model, 220);
    }
    fn layout_at(scene: &mut Scene, model: &str, height: usize) {
        let mut pixels = vec![Pixel::default(); 380 * height];
        scene.dispatch(Frame { height, ..frame(-1, 0., 0.) }, Some(model));
        slint::platform::update_timers_and_animations();
        scene.window.request_redraw();
        assert!(scene.window.draw_if_needed(|r| {
            r.render(&mut pixels, 380);
        }));
        assert!(pixels.iter().any(|pixel| pixel.alpha > 0));
    }
    #[test]
    fn wind_chip_dispatches_expand_and_collapse_only_after_a_completed_tap() {
        let mut chip = Scene::new(14).unwrap();
        layout_at(
            &mut chip,
            r#"{"chipMode":true,"chip":"5,3 м/с","bearing":90,"band":1}"#,
            48,
        );
        assert_eq!(tap(&mut chip, 58., 24., true), 0);
        assert_eq!(tap(&mut chip, 58., 24., false), 1);
        layout_at(
            &mut chip,
            r#"{"chipMode":true,"expanded":true,"chip":"Ветер…","bearing":null}"#,
            48,
        );
        assert_eq!(tap(&mut chip, 58., 24., false), 2);
    }

    #[test]
    fn wind_inspector_exposes_forecast_scroll_and_all_actions() {
        let mut inspector = Scene::new(14).unwrap();
        let hours = (0..10)
            .map(|i| {
                serde_json::json!({
                    "label":format!("{i}:00"),"speed":"3,5","selected":i==0
                })
            })
            .collect::<Vec<_>>();
        let mut model = serde_json::json!({
            "title":"Ветер в точке","detail":"2,3 м/с · 52% от открытого места",
            "reference":"На 10 м · 5,3 м/с · от СЗ","source":"Open-Meteo",
            "bearing":35,"band":0,"header":80,"referenceHeight":50,"hours":hours
        });
        layout_at(&mut inspector, &model.to_string(), 292);
        assert_eq!(tap(&mut inspector, 342., 35., true), 0);
        assert_eq!(tap(&mut inspector, 342., 35., false), 2);
        assert_eq!(tap(&mut inspector, 85., 250., false), 4);
        assert_eq!(tap(&mut inspector, 265., 250., false), 3);
        assert_eq!(tap(&mut inspector, 44., 195., false), 100);
        assert_eq!(tap(&mut inspector, 128., 195., false), 101);
        // Horizontal drag moves the hour strip and cannot select a stale hour.
        for (event, x) in [(0, 300.), (2, 230.), (2, 160.), (2, 90.), (1, 90.)] {
            inspector.dispatch(
                Frame {
                    height: 292,
                    ..frame(event, x, 195.)
                },
                None,
            );
        }
        assert_eq!(inspector.result(true) >> 32, 0);
        let action = tap(&mut inspector, 44., 195., false);
        assert!(action > 100 && action < 110, "hour command {action}");

        // Rotating the compass and switching theme must keep the current hour
        // strip's position when its data is otherwise unchanged.
        model["bearing"] = 153.into();
        inspector.dispatch(
            Frame {
                flags: 1,
                height: 292,
                ..frame(-1, 0., 0.)
            },
            Some(&model.to_string()),
        );
        assert_eq!(tap(&mut inspector, 44., 195., false), action);
        // Manual mode is shorter and still retains settings and model actions.
        model["hours"] = serde_json::json!([]);
        model["source"] = "Ручные данные".into();
        layout_at(&mut inspector, &model.to_string(), 230);
        assert_eq!(tap(&mut inspector, 265., 190., false), 3);
        assert_eq!(tap(&mut inspector, 85., 190., false), 4);
    }

    #[test]
    fn wind_skin_renders_narrow_in_both_themes() {
        let model = serde_json::json!({
            "title":"Ветер в точке","detail":"2,3 м/с · 52% от открытого места",
            "reference":"На 10 м · 5,3 м/с · от СЗ · порывы 11 м/с",
            "source":"Open-Meteo · Оценка в точке","bearing":125,"band":0,
            "header":100,"referenceHeight":70,
            "hours":[{"label":"Сейчас","speed":"5,3","selected":true},
                {"label":"14:00","speed":"6,4"},{"label":"15:00","speed":"6,1"},
                {"label":"16:00","speed":"4,9"}]
        });
        for flags in [4, 5] {
            let mut scene = Scene::new(14).unwrap();
            let width = 296;
            let height = 332;
            let f = Frame {
                width,
                height,
                flags,
                font_scale: 1.2,
                ..frame(-1, 0., 0.)
            };
            scene.dispatch(f, Some(&model.to_string()));
            slint::platform::update_timers_and_animations();
            let mut pixels = vec![Pixel::default(); width * height];
            scene.window.request_redraw();
            assert!(scene.window.draw_if_needed(|r| {
                r.render(&mut pixels, width);
            }));
            let colored = if flags & 1 == 0 {
                pixels
                    .iter()
                    .filter(|p| p.green > 85 && p.red < 45 && p.blue > 90)
                    .count()
            } else {
                pixels
                    .iter()
                    .filter(|p| p.green > 185 && p.red < 145 && p.blue > 185)
                    .count()
            };
            assert!(colored > 20, "Missing colored wind indication and legend");
        }
    }

    #[test]
    fn wind_profile_slices_share_a_scale_and_actions_survive_short_windows() {
        let mut scene = Scene::new(14).unwrap();
        let mut model = serde_json::json!({
            "title": "Полевая улица",
            "detail": "1,5 м/с",
            "reference": "На 10 м · 5 м/с · З → В",
            "source": "Задано вручную",
            "bearing": 90,
            "header": 80,
            "referenceHeight": 50,
            "hours": [{"label":"Сейчас","speed":"5 м/с","selected":true}],
            "profileAvailable": true,
            "profileShowing": false,
            "activeLevel": 0,
            "profileRowHeight": 28,
            "profileNote": "Риска — ветер на открытом месте · север ↑",
            "profileNoteHeight": 24,
            "levels": [
                {"height":"103 м","speed":"8 м/с","bearing":90,"band":2,"fraction":1.0,"referenceFraction":0.9},
                {"height":"66 м","speed":"6 м/с","bearing":45,"band":1,"fraction":0.75,"referenceFraction":0.9},
                {"height":"42 м","speed":"4 м/с","bearing":0,"band":0,"fraction":0.50,"referenceFraction":0.6},
                {"height":"27 м","speed":"2 м/с","bearing":20,"band":0,"fraction":0.25,"referenceFraction":0.3},
                {"height":"17 м","speed":"Здание","bearing":null,"band":1,"fraction":-1.0,"referenceFraction":0.9},
                {"height":"10 м","speed":"Нет данных","bearing":null,"band":1,"fraction":-1.0,"referenceFraction":0.9},
                {"height":"5,25 м","speed":"0 м/с","bearing":null,"band":0,"fraction":0.0,"referenceFraction":0.25},
                {"height":"1,75 м","speed":"1 м/с","bearing":70,"band":0,"fraction":0.125,"referenceFraction":0.18}
            ]
        });
        layout_at(&mut scene, &model.to_string(), 292);
        assert_eq!(tap(&mut scene, 85., 250., true), 0);
        assert_eq!(tap(&mut scene, 85., 250., false), 5);
        assert_eq!(tap(&mut scene, 265., 250., false), 3);
        model["profileShowing"] = true.into();
        for flags in [0, 1] {
            let width = 380;
            let height = 450;
            scene.dispatch(
                Frame {
                    width,
                    height,
                    flags,
                    ..frame(-1, 0., 0.)
                },
                Some(&model.to_string()),
            );
            slint::platform::update_timers_and_animations();
            let mut pixels = vec![Pixel::default(); width * height];
            scene.window.request_redraw();
            assert!(scene.window.draw_if_needed(|r| {
                r.render(&mut pixels, width);
            }));
            let strong = if flags == 0 {
                (166, 90, 16)
            } else {
                (255, 183, 107)
            };
            let normal = if flags == 0 {
                (48, 95, 188)
            } else {
                (168, 200, 255)
            };
            let weak = if flags == 0 {
                (8, 127, 131)
            } else {
                (98, 216, 215)
            };
            let colored = |y: usize, expected: (u8, u8, u8)| -> usize {
                pixels[y * width + 80..y * width + 240]
                    .iter()
                    .filter(|p| {
                        p.red.abs_diff(expected.0) < 12
                            && p.green.abs_diff(expected.1) < 12
                            && p.blue.abs_diff(expected.2) < 12
                    })
                    .count()
            };
            let longest = colored(176, strong);
            let next = colored(204, normal);
            let half = colored(232, weak);
            assert!(longest >= 140 && next > 100 && half > 65);
            assert!(longest > next && next > half);
            assert_eq!(colored(176 + 4 * 28, normal), 0);
            assert_eq!(colored(176 + 6 * 28, weak), 0);
            let marker = |y: usize| -> bool {
                let samples = &pixels[y * width + 225..y * width + 232];
                let core = samples.iter().any(|p| {
                    p.red < 140
                        && p.green < 140
                        && p.blue < 145
                        && p.red.abs_diff(p.blue) < 55
                        && p.green.abs_diff(p.blue) < 55
                });
                let surround = samples
                    .iter()
                    .any(|p| p.red > 185 && p.green > 185 && p.blue > 185);
                core && surround
            };
            assert!(
                marker(176),
                "Reference mark is missing on the coloured track"
            );
            assert!(marker(204), "Reference mark is missing on the empty track");
            assert!(!marker(288), "A blocked level drew a reference mark");
            let selected = if flags == 0 {
                (215, 228, 255)
            } else {
                (53, 72, 102)
            };
            let ground = pixels[360 * width + 200];
            assert!(
                ground.red.abs_diff(selected.0) < 12
                    && ground.green.abs_diff(selected.1) < 12
                    && ground.blue.abs_diff(selected.2) < 12,
                "Selected ground row needs a tone"
            );
        }
        assert_eq!(tap(&mut scene, 50., 176., true), 0);
        assert_eq!(tap(&mut scene, 50., 176., false), 207);
        assert_eq!(tap(&mut scene, 180., 288., false), 203);
        assert_eq!(tap(&mut scene, 180., 372., false), 200);
        for (event, x) in [(0, 80.), (2, 110.), (2, 150.), (1, 150.)] {
            scene.dispatch(
                Frame {
                    height: 450,
                    ..frame(event, x, 176.)
                },
                None,
            );
        }
        assert_eq!(
            scene.result(true) >> 32,
            0,
            "Sliding across a row must not select a height"
        );
        assert_eq!(tap(&mut scene, 85., 414., false), 5);
        assert_eq!(tap(&mut scene, 265., 414., false), 4);
        assert_eq!(tap(&mut scene, 292., 38., false), 7);
        assert_eq!(tap(&mut scene, 334., 36., false), 2);

        // Folding keeps the active map slice, gives the chart's space back
        // to the map and turns the same footer into neighboring heights.
        model["folded"] = true.into();
        model["profileTitle"] = "Ветер на 1,75 м".into();
        model["foldedDetail"] = "1 м/с".into();
        model["lowerLabel"] = "Ниже".into();
        model["lowerCommand"] = 0.into();
        model["higherLabel"] = "Выше · 5,25 м".into();
        model["higherCommand"] = 201.into();
        layout_at(&mut scene, &model.to_string(), 134);
        assert_eq!(tap(&mut scene, 90., 100., false), 0);
        assert_eq!(tap(&mut scene, 270., 100., false), 201);
        assert_eq!(tap(&mut scene, 292., 38., true), 0);
        assert_eq!(tap(&mut scene, 292., 38., false), 7);
        assert_eq!(tap(&mut scene, 334., 36., false), 2);
        model["activeLevel"] = 7.into();
        model["profileTitle"] = "Ветер на 103 м".into();
        model["foldedDetail"] = "8 м/с".into();
        model["lowerLabel"] = "Ниже · 66 м".into();
        model["lowerCommand"] = 206.into();
        model["higherLabel"] = "Выше".into();
        model["higherCommand"] = 0.into();
        layout_at(&mut scene, &model.to_string(), 134);
        assert_eq!(tap(&mut scene, 270., 100., false), 0);
        assert_eq!(tap(&mut scene, 90., 100., false), 206);
        assert_eq!(tap(&mut scene, 292., 38., false), 7);
        model["folded"] = false.into();
        model["activeLevel"] = 0.into();

        layout_at(&mut scene, &model.to_string(), 320);
        for (event, y) in [(0, 246.), (2, 208.), (2, 178.), (1, 178.)] {
            scene.dispatch(
                Frame {
                    height: 320,
                    ..frame(event, 160., y)
                },
                None,
            );
        }
        assert_eq!(scene.result(true) >> 32, 0);
        model["activeLevel"] = 7.into();
        layout_at(&mut scene, &model.to_string(), 320);
        assert_eq!(tap(&mut scene, 50., 176., false), 207);
        assert_eq!(tap(&mut scene, 85., 286., false), 5);
        assert_eq!(tap(&mut scene, 265., 286., false), 4);

        model["profileShowing"] = false.into();
        model["returnToPoint"] = true.into();
        layout_at(&mut scene, &model.to_string(), 292);
        assert_eq!(tap(&mut scene, 85., 250., false), 6);
        assert_eq!(tap(&mut scene, 265., 250., false), 3);
    }

    #[test]
    fn line_panel_restores_exact_platform_and_scroll_per_direction() {
        let mut line=Scene::new(13).unwrap();
        let mut model=serde_json::json!({
            "directions":[{"label":"Туда","terminal":"Назначение"},
                          {"label":"Обратно","terminal":"Исходная остановка"}],
            "stops":(0..8).map(|i|serde_json::json!({
                "label": format!("Остановка {i}"),"top":i*58,"height":56
            })).collect::<Vec<_>>(),
            "color":-12660088, "height":462,"header":64,"direction":0,
            "current":-1, "offset":0
        });
        layout(&mut line,&model.to_string());
        assert_eq!(tap(&mut line, 50., 30., false),0);
        assert_eq!(tap(&mut line, 300., 30., true),0);
        assert_eq!(tap(&mut line, 300., 30., false),2 << 16);
        assert_eq!(tap(&mut line, 60., 99., true),0);
        assert_eq!(tap(&mut line, 60., 99., false),1);
        model["offset"]=116.into();
        model["positionVersion"]=2.into();
        layout(&mut line,&model.to_string());
        assert_eq!(line.panel.viewport_change(),0x7fff0000 + 116);
        assert_eq!(line.panel.viewport_change(),0);
        assert_eq!(tap(&mut line, 60., 99., false),3);
        assert_eq!(tap(&mut line, 290., 35., false),(2 << 16)+116);
        // A theme redraw must not jump back to the last cached tab offset.
        model["offset"]=0.into();
        line.dispatch(Frame { flags: 1, ..frame(-1,0.,0.) }, Some(&model.to_string()));
        assert_eq!(tap(&mut line, 60., 99., false),3);
        model["current"]=7.into();
        model["positionVersion"]=3.into();
        model["reveal"]=true.into();
        layout(&mut line,&model.to_string());
        assert_eq!(tap(&mut line, 60., 192., false),8);
    }

    #[test]
    fn navigation_tools_and_expansion_use_separate_targets() {
        let mut guide = Scene::new(11).unwrap();
        layout(
            &mut guide,
            r#"{"remaining":"12 мин","following":true,"expandable":true,"title":"Трамвай 45","mark":"TRAM_ROUTE"}"#,
        );
        for (x, id) in [(22., 1), (270., 2), (314., 3), (358., 4)] {
            assert_eq!(tap(&mut guide, x, 20., true), 0);
            assert_eq!(tap(&mut guide, x, 20., false), id);
        }
        assert_eq!(tap(&mut guide, 200., 104., false), 5);
        layout(&mut guide, r#"{"expandable":false}"#);
        assert_eq!(tap(&mut guide, 200., 104., false), 0);
    }

    #[test]
    fn menu_controls_keep_their_full_target_while_pressed() {
        let mut menu = Scene::new(4).unwrap();
        layout_at(&mut menu, r#"{
            "header":64, "footer":68, "cancel":true, "filter":true, "query":true,
            "groups":[{"label":"Туда","command":100,"selected":true},{"label":"Обратно","command":101}],
            "actions":[{"label":"Назад","command":11},{"label":"Выбрать","command":12,"selected":true}]
        }"#, 360);
        assert_eq!(tap(&mut menu,326.,34.,true),0);
        assert_eq!(tap(&mut menu,323.,34.,false),1);
        assert_eq!(tap(&mut menu,144.,95.,false),100);
        assert_eq!(tap(&mut menu,244.,95.,false),101);
        assert_eq!(tap(&mut menu,325.,147.,false),2);
        assert_eq!(tap(&mut menu,271.,344.,true),0);
        assert_eq!(tap(&mut menu,271.,344.,false),12);
    }

    #[test]
    fn independent_trees_and_cancelled_touches() {
        let mut transport = Scene::new(3).unwrap();
        layout_at(
            &mut transport,
            r#"{"metro":false,"recent":[{"label":"45","mark":"TRAM","command":100}]}"#,
            270,
        );
        let mut menu = Scene::new(4).unwrap();
        layout(
            &mut menu,
            r#"{"header":64,"footer":12,"items":[{"label":"Дом","command":1007,"extent":54}]}"#,
        );
        assert_eq!(tap(&mut menu, 58., 84., true), 0);
        assert_eq!(tap(&mut menu, 58., 84., false), 1007);
        drop(menu);
        assert_eq!(tap(&mut transport, 230., 43., false), 2);
        assert_eq!(tap(&mut transport, 38., 98., false), 5);
        assert_eq!(tap(&mut transport, 108., 226., false), 100);
        assert!(Scene::new(666).is_none());
    }
    #[test]
    fn offline_back_stays_in_the_fixed_header() {
        let mut offline = Scene::new(7).unwrap();
        layout(&mut offline, r#"{"groups":[]}"#);
        assert_eq!(tap(&mut offline, 24., 27., false), 1);
        assert_eq!(tap(&mut offline, 24., 113., false), 0);
    }

    #[test]
    fn place_actions_match_classic_order() {
        let mut point = Scene::new(9).unwrap();
        layout(
            &mut point,
            r#"{"name":"Место","coordinates":"59.93, 30.33","saved":true}"#,
        );
        assert_eq!(tap(&mut point, 55., 137., false), 2);
        for (i, x) in [53., 202., 289., 343.].into_iter().enumerate() {
            assert_eq!(tap(&mut point, x, 188., false), 3 + i as i32);
        }
    }
}
