//! Slint surfaces for map controls, sheets, forms and route cards.
//! The UI thread owns the components. The map never goes through this buffer.

mod menu;
mod guide;
mod watch_picker;
mod offline;
mod options;
mod places;
mod places_editor;
mod point;
mod popup;
mod scene;
mod sheet;
mod transport;
mod trip;
mod ui;
mod widgets;

use slint::platform::{
    software_renderer::{
        MinimalSoftwareWindow, PremultipliedRgbaColor as Pixel, RepaintBufferType,
    },
    Platform, PlatformError, PointerEventButton, WindowAdapter, WindowEvent,
};
use slint::{ComponentHandle, LogicalPosition, PhysicalSize};
use std::cell::{Cell, RefCell};
use std::rc::Rc;

slint::slint! {
    #[edition = "1.19"]
    import { MarkSEARCH, MarkROUTE, MarkBUS } from "icons.slint";
    export component Dock inherits Window {
        in property <bool> dark;
        in property <bool> watching;
        in property <bool> reduced-motion;
        in property <float> font-scale: 1;
        callback chosen(int);
        private property <color> primary: dark ? #9abbf5 : #305fbc;
        private property <color> on-primary: dark ? #142d54 : #fff;
        private property <color> selected: dark ? #2c3b54 : #e4edff;
        private property <color> selected-ink: dark ? #bdd2f8 : #224f9e;
        private property <color> surface: dark ? #1e2127 : #fff;
        private property <color> ink: dark ? #e7e9ed : #1e2430;
        private property <length> route-width: 118px;
        background: transparent;
        default-font-family: "Roboto";
        Rectangle {
            background: root.surface;
            border-radius: 25px;
        }
        search := TouchArea {
            x: 6px; y: 6px;
            height: parent.height - 12px; width: route.x - self.x - 4px;
            Rectangle {
                x: (parent.width - self.width)/2; y: (parent.height - self.height)/2;
                height: parent.height * (search.pressed ? 0.98 : 1); width: parent.width * (search.pressed ? 0.98 : 1);
                animate x, y, width, height { duration: root.reduced-motion ? 0ms : 160ms; easing: ease; }
                border-radius: 19px;
                MarkSEARCH {
                    x: 10px; y: (parent.height - 24px) / 2; width: 24px; height: 24px;
                    fill: root.selected-ink;
                }
                Text {
                    x: 45px; width: parent.width - self.x - 4px; height: parent.height;
                    text: "Поиск"; color: root.ink;
                    font-weight: 500; font-size: 16px * root.font-scale;
                    vertical-alignment: center; overflow: elide;
                }
            }
            clicked => { root.chosen(1); }
        }
        route := TouchArea {
            x: bus.x - self.width - 4px; y: 6px;
            width: root.route-width; height: parent.height - 12px;
            Rectangle {
                x: (parent.width - self.width)/2; y: (parent.height - self.height)/2;
                width: parent.width * (route.pressed ? 0.98 : 1); height: parent.height * (route.pressed ? 0.98 : 1);
                animate x, y, width, height { duration: root.reduced-motion ? 0ms : 160ms; easing: ease; }
                border-radius: 19px;
                background: root.primary;
                MarkROUTE {
                    x: 14px; y: (parent.height - 22px) / 2; width: 22px; height: 22px;
                    fill: root.on-primary;
                }
                Text {
                    x: 43px; width: parent.width - self.x - 10px; height: parent.height;
                    text: "Маршрут"; color: root.on-primary;
                    font-weight: 500; font-size: 14px * root.font-scale;
                    horizontal-alignment: left; vertical-alignment: center; overflow: elide;
                }
            }
            clicked => { root.chosen(2); }
        }
        bus := TouchArea {
            x: parent.width - self.width - 6px; y: 6px;
            height: parent.height - 12px; width: self.height;
            Rectangle {
                x: (parent.width - self.width)/2; y: (parent.height - self.height)/2;
                width: parent.width * (bus.pressed ? 0.98 : 1); height: parent.height * (bus.pressed ? 0.98 : 1);
                animate x, y, width, height { duration: root.reduced-motion ? 0ms : 160ms; easing: ease; }
                border-radius: 19px;
                background: root.selected;
                MarkBUS {
                    x: (parent.width - 22px) / 2; y: (parent.height - 22px) / 2;
                    width: 22px; height: 22px; fill: root.selected-ink;
                }
                if root.watching : Rectangle {
                    x: parent.width - self.width - 3px; y: 3px;
                    width: 9px; height: 9px;
                    border-radius: 5px; background: root.primary;
                    border-width: 2px; border-color: root.surface;
                }
            }
            clicked => { root.chosen(3); }
        }
    }
}

thread_local! {
    static CURRENT: RefCell<Option<Toolbar>> = const { RefCell::new(None) };
    static ALLOCATED: RefCell<Option<Rc<MinimalSoftwareWindow>>> = const { RefCell::new(None) };
    static BUFFER_MODE: Cell<RepaintBufferType> = const { Cell::new(RepaintBufferType::ReusedBuffer) };
    static INITIALIZED: Cell<bool> = const { Cell::new(false) };
}

struct Host;
impl Platform for Host {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, PlatformError> {
        let window = MinimalSoftwareWindow::new(BUFFER_MODE.get());
        ALLOCATED.set(Some(window.clone()));
        Ok(window)
    }
}

fn platform(mode: RepaintBufferType) -> Option<()> {
    if !INITIALIZED.get() {
        slint::platform::set_platform(Box::new(Host)).ok()?;
        INITIALIZED.set(true);
    }
    BUFFER_MODE.set(mode);
    Some(())
}

struct Toolbar {
    id: i32,
    dock: Dock,
    window: Rc<MinimalSoftwareWindow>,
    action: Rc<Cell<i32>>,
    size: (usize, usize, f32),
}

impl Toolbar {
    fn new(id: i32) -> Option<Self> {
        platform(RepaintBufferType::ReusedBuffer)?;
        let dock = Dock::new().ok()?;
        let window = ALLOCATED.take()?;
        let action = Rc::new(Cell::new(0));
        let signal = action.clone();
        dock.on_chosen(move |index| signal.set(index));
        dock.show().ok()?;
        Some(Self {
            id,
            dock,
            window,
            action,
            size: (0, 0, 0.),
        })
    }

    fn draw(&mut self, pixels: &mut [Pixel], f: Frame) -> i32 {
        let size = (f.width, f.height, f.density);
        if self.size != size {
            self.window.dispatch_event(WindowEvent::ScaleFactorChanged {
                scale_factor: f.density,
            });
            self.window
                .set_size(PhysicalSize::new(f.width as u32, f.height as u32));
            self.size = size;
        }
        self.dock.set_dark(f.flags & 1 != 0);
        self.dock.set_watching(f.flags & 2 != 0);
        self.dock.set_reduced_motion(f.flags & 4 != 0);
        self.dock.set_font_scale(f.font_scale);
        let button = PointerEventButton::Left;
        let position = LogicalPosition::new(f.x / f.density, f.y / f.density);
        match f.event {
            0 => self
                .window
                .dispatch_event(WindowEvent::PointerPressed { position, button }),
            1 => self
                .window
                .dispatch_event(WindowEvent::PointerReleased { position, button }),
            2 => self
                .window
                .dispatch_event(WindowEvent::PointerMoved { position }),
            3 => {
                self.window.dispatch_event(WindowEvent::PointerReleased {
                    position: LogicalPosition::new(-10., -10.),
                    button,
                });
                self.action.set(0);
                self.window.dispatch_event(WindowEvent::PointerExited);
            }
            _ => {}
        }
        slint::platform::update_timers_and_animations();
        let changed = self.window.draw_if_needed(|renderer| {
            renderer.render(pixels, f.width);
        });
        self.action.take() | if changed { 8 } else { 0 }
            | if self.window.has_active_animations() { 16 } else { 0 }
    }
}

impl Drop for Toolbar {
    fn drop(&mut self) {
        let _ = self.dock.hide();
    }
}

#[derive(Clone, Copy)]
struct Frame {
    width: usize,
    height: usize,
    density: f32,
    font_scale: f32,
    flags: i32,
    event: i32,
    x: f32,
    y: f32,
}

fn render(id: i32, frame: Frame, pixels: &mut [Pixel]) -> i32 {
    CURRENT.with_borrow_mut(|current| {
        if current.as_ref().is_none_or(|toolbar| toolbar.id != id) {
            *current = Toolbar::new(id);
        }
        current
            .as_mut()
            .map_or(-1, |toolbar| toolbar.draw(pixels, frame))
    })
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni::{
        objects::{JByteBuffer, JClass},
        JNIEnv,
    };

    #[no_mangle]
    pub extern "system" fn Java_app_sloi_map_SlintDock_frame(
        env: JNIEnv,
        _: JClass,
        id: i32,
        buffer: JByteBuffer,
        width: i32,
        height: i32,
        density: f32,
        font_scale: f32,
        flags: i32,
        event: i32,
        x: f32,
        y: f32,
    ) -> i32 {
        if !(1..=8192).contains(&width)
            || !(1..=1024).contains(&height)
            || !(0.5..=10.).contains(&density)
            || !(0.5..=3.).contains(&font_scale)
            || !x.is_finite()
            || !y.is_finite()
        {
            return -1;
        }
        let (width, height) = (width as usize, height as usize);
        let len = width * height;
        if env.get_direct_buffer_capacity(&buffer).ok() != Some(len * std::mem::size_of::<Pixel>())
        {
            return -1;
        }
        let Ok(data) = env.get_direct_buffer_address(&buffer) else {
            return -1;
        };
        // SAFETY: frame() owns the direct ByteBuffer on Android's UI thread until
        // this call returns. Pixel is repr(C) RGBA8 with alignment 1, length checked above.
        let pixels = unsafe { std::slice::from_raw_parts_mut(data.cast::<Pixel>(), len) };
        std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            render(
                id,
                Frame {
                    width,
                    height,
                    density,
                    font_scale,
                    flags,
                    event,
                    x,
                    y,
                },
                pixels,
            )
        }))
        .unwrap_or(-1)
    }

    #[no_mangle]
    pub extern "system" fn Java_app_sloi_map_SlintDock_release(_: JNIEnv, _: JClass, id: i32) {
        let _ = std::panic::catch_unwind(|| {
            CURRENT.with_borrow_mut(|state| {
                if state.as_ref().is_some_and(|toolbar| toolbar.id == id) {
                    *state = None;
                }
            })
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn toolbar_layout_input_theme_and_idle() {
        let mut pixels = vec![Pixel::default(); 380 * 58];
        let mut frame = Frame {
            width: 380,
            height: 58,
            density: 1.,
            font_scale: 1.,
            flags: 2|4,
            event: -1,
            x: 0.,
            y: 29.,
        };
        assert_eq!(render(1, frame, &mut pixels), 8);
        assert_eq!(pixels[0].alpha, 0);
        assert_eq!(pixels[29 * 380 + 126].alpha, 255);
        // Only an active watch changes the always-tonal transport button.
        let dot=13*380+366;
        let watched=pixels[dot];
        frame.flags=4;
        assert_eq!(render(1, frame, &mut pixels), 8);
        let idle=pixels[dot];
        assert!(watched.blue>watched.red);
        assert!(idle.red>watched.red);
        for (x, index) in [(40., 1), (274., 2), (347., 3)] {
            frame.event = 0;
            frame.x = x;
            render(1, frame, &mut pixels);
            frame.event = 1;
            assert_eq!(render(1, frame, &mut pixels) & 7, index);
        }
        frame.event = 0;
        render(1, frame, &mut pixels);
        frame.event = 3;
        assert_eq!(render(1, frame, &mut pixels) & 7, 0);
        frame.flags = 1|4;
        frame.event = -1;
        assert_eq!(render(1, frame, &mut pixels), 8);
        assert!(pixels[29 * 380 + 126].red < 80);
        assert_eq!(render(1, frame, &mut pixels), 0);
        CURRENT.set(None);
    }
}
