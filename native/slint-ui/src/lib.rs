//! Event-driven Slint toolbar embedded in an Android View over a MapLibre surface.
//! The UI thread owns the components. The map never goes through this buffer.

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
    export component Dock inherits Window {
        in property <bool> dark;
        in property <bool> live;
        in property <bool> trip;
        in property <float> font-scale: 1;
        callback chosen(int);
        private property <color> primary: dark ? #acc8ff : #2856bb;
        private property <color> on-primary: dark ? #0c2c64 : #fff;
        private property <color> selected: dark ? #394c6b : #dae6ff;
        private property <color> selected-ink: dark ? #d9e6ff : #204394;
        private property <color> surface: dark ? rgb(32,37,46) : #fff;
        private property <color> muted: dark ? #303741 : #eff3f9;
        private property <color> ink: dark ? #f1f3f8 : #1b2636;
        private property <length> route-width: self.width < 324px ? 90px : 114px;
        background: transparent;
        default-font-family: "Roboto";
        Rectangle {
            background: root.surface;
            border-radius: self.height / 2;
        }
        Rectangle {
            x: 5px; y: 5px; height: parent.height - 10px; width: route.x - 8px;
            border-radius: self.height / 2;
            background: search.pressed ? root.selected : transparent;
            Path {
                x: 14px; y: (parent.height - 22px) / 2; width: 22px; height: 22px;
                viewbox-width: 24; viewbox-height: 24;
                commands: "M 17.5 10.5 A 7 7 0 1 1 3.5 10.5 A 7 7 0 1 1 17.5 10.5 M 15.6 15.6 L 21 21";
                stroke: root.primary; stroke-width: 2px;
            }
            Text {
                x: 46px; width: parent.width - self.x - 3px; height: parent.height;
                text: "Поиск"; color: root.ink;
                font-weight: 500; font-size: 15px * root.font-scale;
                vertical-alignment: center; overflow: elide;
            }
            search := TouchArea { clicked => { root.chosen(1); } }
        }
        route := Rectangle {
            x: bus.x - self.width - 5px; y: 6px;
            width: root.route-width; height: parent.height - 12px;
            border-radius: self.height / 2;
            background: plan.pressed ? root.primary.darker(12%) : root.trip ? root.selected : root.primary;
            private property <color> foreground: (root.trip && !plan.pressed) ? root.selected-ink : root.on-primary;
            if root.route-width >= 110px : Path {
                x: 13px; y: (parent.height - 20px) / 2; width: 20px; height: 20px;
                viewbox-width: 24; viewbox-height: 24;
                commands: "M 5 16 L 5 9 C 5 4 12 4 12 9 L 12 15 C 12 20 19 20 19 15 L 19 8 M 7 18 A 2 2 0 1 1 3 18 A 2 2 0 1 1 7 18 M 21 6 A 2 2 0 1 1 17 6 A 2 2 0 1 1 21 6";
                stroke: route.foreground; stroke-width: 1.8px;
            }
            Text {
                x: parent.width >= 110px ? 29px : 0px;
                width: parent.width - self.x - (self.x > 0px ? 6px : 0px); height: parent.height;
                text: "Маршрут"; color: route.foreground;
                font-weight: 600; font-size: 13px * root.font-scale;
                horizontal-alignment: center; vertical-alignment: center; overflow: elide;
            }
            plan := TouchArea { clicked => { root.chosen(2); } }
        }
        bus := Rectangle {
            x: parent.width - self.width - 5px; y: 5px;
            height: parent.height - 10px; width: self.height;
            border-radius: self.height / 2;
            background: vehicle.pressed ? root.primary : root.live ? root.selected : root.muted;
            Path {
                x: (parent.width - 22px) / 2; y: self.x; width: 22px; height: 22px;
                viewbox-width: 24; viewbox-height: 24;
                commands: "M 4 7 Q 4 2 9 2 L 15 2 Q 20 2 20 7 L 20 16 Q 20 19 18 19 L 18 22 L 15 22 L 15 19 L 9 19 L 9 22 L 6 22 L 6 19 Q 4 19 4 16 Z M 6 6 L 6 12 L 18 12 L 18 6 Z M 9 16 A 1.3 1.3 0 1 0 6.4 16 A 1.3 1.3 0 1 0 9 16 M 17.6 16 A 1.3 1.3 0 1 0 15 16 A 1.3 1.3 0 1 0 17.6 16";
                fill-rule: evenodd;
                fill: vehicle.pressed ? root.on-primary : root.primary;
            }
            vehicle := TouchArea { clicked => { root.chosen(3); } }
        }
    }
}

thread_local! {
    static CURRENT: RefCell<Option<Toolbar>> = const { RefCell::new(None) };
    static ALLOCATED: RefCell<Option<Rc<MinimalSoftwareWindow>>> = const { RefCell::new(None) };
    static INITIALIZED: Cell<bool> = const { Cell::new(false) };
}

struct Host;
impl Platform for Host {
    fn create_window_adapter(&self) -> Result<Rc<dyn WindowAdapter>, PlatformError> {
        let window = MinimalSoftwareWindow::new(RepaintBufferType::ReusedBuffer);
        ALLOCATED.set(Some(window.clone()));
        Ok(window)
    }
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
        if !INITIALIZED.get() {
            slint::platform::set_platform(Box::new(Host)).ok()?;
            INITIALIZED.set(true);
        }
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
        self.dock.set_live(f.flags & 2 != 0);
        self.dock.set_trip(f.flags & 4 != 0);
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
            flags: 2,
            event: -1,
            x: 0.,
            y: 29.,
        };
        assert_eq!(render(1, frame, &mut pixels), 8);
        assert_eq!(pixels[0].alpha, 0);
        assert_eq!(pixels[29 * 380 + 126].alpha, 255);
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
        frame.flags = 1;
        frame.event = -1;
        assert_eq!(render(1, frame, &mut pixels), 8);
        assert!(pixels[29 * 380 + 126].red < 80);
        assert_eq!(render(1, frame, &mut pixels), 0);
        CURRENT.set(None);
    }
}
