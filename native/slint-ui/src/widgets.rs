use super::ui::{Stage, Surface};
use super::*;

use slint::{Color, VecModel};

thread_local! {
    static SURFACE: RefCell<Option<Presenter>> = const { RefCell::new(None) };
}

// Android owns independent, cached textures for the visible controls. A single
// short-lived render target avoids one window and font cache per list item.
struct Presenter {
    component: Surface,
    window: Rc<MinimalSoftwareWindow>,
    size: (usize, usize, f32),
}

struct State<'a> {
    width: usize,
    height: usize,
    density: f32,
    role: i32,
    flags: i32,
    text_size: f32,
    ink: i32,
    accent: i32,
    fill: i32,
    radius: f32,
    mark: &'a str,
    mark_size: f32,
    text: &'a str,
    detail: &'a str,
    value: f32,
}

pub(super) fn stages(raw: &str) -> Vec<Stage> {
    let mut rows = Vec::new();
    let mut total = 0.;
    for line in raw.lines().take(256) {
        let mut data = line.splitn(6, '\t');
        let Some(seconds) = data.next().and_then(|s| s.parse::<f64>().ok()) else {
            continue;
        };
        if !seconds.is_finite() || seconds <= 0. || seconds > 1e9 {
            continue;
        }
        let fill = data
            .next()
            .and_then(|v| v.parse::<i32>().ok())
            .unwrap_or(-1);
        let ink = data
            .next()
            .and_then(|v| v.parse::<i32>().ok())
            .unwrap_or(-1);
        let mark = data.next().unwrap_or_default();
        let label = data.next().unwrap_or_default();
        let short = data.next().unwrap_or_default();
        rows.push((total, seconds, fill, ink, mark, label, short));
        total += seconds;
    }
    rows.into_iter()
        .map(|(start, seconds, fill, ink, mark, label, short)| Stage {
            start: (start / total) as f32,
            span: (seconds / total) as f32,
            color: Color::from_argb_encoded(fill as u32),
            ink: Color::from_argb_encoded(ink as u32),
            mark: mark.into(),
            label: label.into(),
            short_label: short.into(),
            compact_label: label.replace(" мин", "′").into(),
            numbered: label.contains(" · "),
            waiting: mark == "CLOCK",
        })
        .collect()
}

impl Presenter {
    fn new() -> Option<Self> {
        platform(RepaintBufferType::NewBuffer)?;
        let component = Surface::new().ok()?;
        let window = ALLOCATED.take()?;
        component.show().ok()?;
        Some(Self {
            component,
            window,
            size: (0, 0, 0.),
        })
    }
    fn paint(&mut self, s: State<'_>, pixels: &mut [Pixel]) -> bool {
        if s.width * s.height != pixels.len() {
            return false;
        }
        let size = (s.width, s.height, s.density);
        if self.size != size {
            self.window.dispatch_event(WindowEvent::ScaleFactorChanged {
                scale_factor: s.density,
            });
            self.window
                .set_size(PhysicalSize::new(s.width as u32, s.height as u32));
            self.size = size;
        }
        let widget = &self.component;
        widget.set_role(s.role);
        widget.set_dark(s.flags & 1 != 0);
        widget.set_emphasis(s.flags & 2 != 0);
        widget.set_centered(s.flags & 4 != 0);
        widget.set_trailing(s.flags & 8 != 0);
        widget.set_active(s.flags & 16 != 0);
        widget.set_multiline(s.flags & 32 != 0);
        widget.set_pressed(s.flags & 64 != 0);
        widget.set_ink(Color::from_argb_encoded(s.ink as u32));
        widget.set_accent(Color::from_argb_encoded(s.accent as u32));
        widget.set_surface(Color::from_argb_encoded(s.fill as u32));
        widget.set_radius(s.radius.max(0.) / s.density);
        widget.set_mark(s.mark.into());
        widget.set_glyph_size(s.mark_size / s.density);
        widget.set_text_size(s.text_size / s.density);
        widget.set_progress(s.value.clamp(0., 1.));
        if s.role == 8 {
            widget.set_stages(Rc::new(VecModel::from(stages(s.text))).into());
        } else {
            widget.set_copy(s.text.into());
            widget.set_detail(s.detail.into());
        }
        pixels.fill(Pixel::default());
        self.window.request_redraw();
        self.window.draw_if_needed(|renderer| {
            renderer.render(pixels, s.width);
        })
    }
}

impl Drop for Presenter {
    fn drop(&mut self) {
        let _ = self.component.hide();
    }
}

fn paint(s: State<'_>, pixels: &mut [Pixel]) -> bool {
    SURFACE.with_borrow_mut(|slot| {
        if slot.is_none() {
            *slot = Presenter::new();
        }
        slot.as_mut().is_some_and(|view| view.paint(s, pixels))
    })
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{
        objects::{JByteBuffer, JClass, JString},
        JNIEnv,
    };

    #[no_mangle]
    pub extern "system" fn Java_app_sloi_map_SlintRender_draw(
        mut env: JNIEnv,
        _: JClass,
        buffer: JByteBuffer,
        width: i32,
        height: i32,
        density: f32,
        role: i32,
        flags: i32,
        text_size: f32,
        ink: i32,
        accent: i32,
        fill: i32,
        radius: f32,
        mark: JString,
        mark_size: f32,
        text: JString,
        detail: JString,
        value: f32,
    ) -> u8 {
        if !(1..=8192).contains(&width)
            || !(1..=8192).contains(&height)
            || !(0.5..=10.).contains(&density)
            || !(0..=9).contains(&role)
            || ![text_size, radius, mark_size, value]
                .iter()
                .all(|n| n.is_finite())
        {
            return 0;
        }
        let (width, height) = (width as usize, height as usize);
        let len = width * height;
        if env.get_direct_buffer_capacity(&buffer).unwrap_or(0) < len * std::mem::size_of::<Pixel>()
        {
            return 0;
        }
        let Ok(ptr) = env.get_direct_buffer_address(&buffer) else {
            return 0;
        };
        let Ok(mark) = env.get_string(&mark).map(String::from) else {
            return 0;
        };
        let Ok(text) = env.get_string(&text).map(String::from) else {
            return 0;
        };
        let Ok(detail) = env.get_string(&detail).map(String::from) else {
            return 0;
        };
        // SAFETY: this direct buffer is exclusive to the calling UI thread for
        // the duration of one draw. The checked slice never escapes this call.
        let pixels = unsafe { std::slice::from_raw_parts_mut(ptr.cast::<Pixel>(), len) };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            paint(
                State {
                    width,
                    height,
                    density,
                    role,
                    flags,
                    text_size,
                    ink,
                    accent,
                    fill,
                    radius,
                    mark: &mark,
                    mark_size,
                    text: &text,
                    detail: &detail,
                    value,
                },
                pixels,
            )
        }))
        .unwrap_or(false) as u8
    }
    #[no_mangle]
    pub extern "system" fn Java_app_sloi_map_SlintRender_dispose(_: JNIEnv, _: JClass) {
        let _ = std::panic::catch_unwind(|| SURFACE.set(None));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn seconds_define_stage_positions() {
        let model=stages("60\t-1\t-1\tWALK\t1 мин\t1′\n0\nNaN\n180\t-1\t-1\tCLOCK\t3 мин\t3′\n360\t-1\t-1\tBUS\t45 · 6 мин\t45");
        assert_eq!(model.len(), 3);
        assert!(model[1].waiting);
        assert_eq!(model[1].span, 0.3);
        assert_eq!(model[2].start, 0.4);
        assert_eq!(model[2].short_label, "45");
    }
    #[test]
    fn slint_draws_every_control_and_repaints_same_state_into_fresh_buffer() {
        for role in 0..=9 {
            let mut pixels = vec![Pixel::default(); 360 * 56];
            let text = if role == 8 {
                "60\t-16776961\t-1\tBUS\t45\t45"
            } else {
                "Маршрут"
            };
            let state = || State {
                width: 360,
                height: 56,
                density: 1.,
                role,
                flags: 3,
                text_size: 15.,
                ink: -1,
                accent: -1,
                fill: 0,
                radius: 0.,
                mark: "WALK",
                mark_size: 22.,
                text,
                detail: "Трамвай",
                value: 0.5,
            };
            assert!(paint(state(), &mut pixels));
            assert!(pixels.iter().any(|p| p.alpha > 0), "empty role {role}");
            let mut other = vec![Pixel::default(); pixels.len()];
            assert!(paint(state(), &mut other));
            assert_eq!(
                other.iter().map(|p| p.alpha).collect::<Vec<_>>(),
                pixels.iter().map(|p| p.alpha).collect::<Vec<_>>(),
                "role {role}"
            );
        }
        SURFACE.set(None);
    }
}
