use super::scene::Panel;
use serde_json::Value;
use slint::{Color, ComponentHandle, ModelRc, SharedString, VecModel};
use std::{
    cell::{Cell, RefCell},
    rc::Rc,
};

use super::ui::{PlaceChip, PlaceRow, Places};

fn text(value: &Value, key: &str) -> SharedString {
    value[key].as_str().unwrap_or_default().into()
}
fn number(value: &Value, key: &str) -> i32 {
    value[key]
        .as_i64()
        .and_then(|n| i32::try_from(n).ok())
        .unwrap_or_default()
}
fn color(value: &Value, key: &str) -> Color {
    Color::from_argb_encoded(number(value, key) as u32)
}
// Same relative luminance threshold as bookmark-style.js and the map sprite
// renderer. A custom symbol must keep its colour on every screen.
pub(super) fn bookmark_ink(fill: Color) -> Color {
    let linear = |channel: u8| {
        let c = channel as f32 / 255.;
        if c <= 0.04045 { c / 12.92 } else { ((c + 0.055) / 1.055).powf(2.4) }
    };
    let luminance = 0.2126 * linear(fill.red()) + 0.7152 * linear(fill.green()) + 0.0722 * linear(fill.blue());
    Color::from_argb_encoded(if luminance > 0.2 { 0xff16181c } else { 0xffffffff })
}
fn chip(value: &Value) -> PlaceChip {
    PlaceChip {
        title: text(value, "title"),
        icon: text(value, "icon"),
        badge: text(value, "badge"),
        color: color(value, "color"),
        marker_ink: bookmark_ink(color(value, "color")),
        action: number(value, "action"),
        plus: value["plus"].as_bool().unwrap_or_default(),
    }
}
fn rows(value: &Value, width: f32, font_scale: f32) -> Vec<PlaceRow> {
    let Some(rows) = value.as_array() else {
        return Vec::new();
    };
    let mut top = 0f32;
    rows.iter()
        .take(1500)
        .map(|row| {
            let chips = row["chips"]
                .as_array()
                .map(|chips| chips.iter().take(3).map(chip).collect::<Vec<_>>())
                .unwrap_or_default();
            let kind = number(row, "kind");
            let title = text(row, "title");
            let subtitle = text(row, "subtitle");
            let extent = match kind {
                0 => {
                    let controls =
                        (number(row, "secondary") > 0) as u8 + (number(row, "tertiary") > 0) as u8;
                    let badge_width = if !text(row, "badge").is_empty()
                        && text(row, "badge").chars().count() > 2
                        && number(row, "color") != 0 {54.} else {36.};
                    let labels = (width - 20. - badge_width - controls as f32 * 44.).max(60.);
                    let lines = |s: &str, average_width: f32, limit: f32| {
                        if s.is_empty() {
                            0.
                        } else {
                            (s.chars().count() as f32 * average_width * font_scale / labels)
                                .ceil()
                                .clamp(1., limit)
                        }
                    };
                    let title_lines = lines(&title, 7.5, if subtitle.is_empty() { 3. } else { 2. });
                    let subtitle_lines = lines(&subtitle, 6.5, 2.);
                    (14. + 19. * font_scale * title_lines
                        + 17. * font_scale * subtitle_lines
                        + if subtitle.is_empty() { 0. } else { 2. })
                    .max(56.)
                }
                1 | 4 => 52.,
                2 => 29.,
                5 => {
                    let lines = (title.chars().count() as f32 * 7. * font_scale
                        / (width - 10.).max(90.))
                    .ceil()
                    .clamp(1., 4.);
                    (10. + lines * 19. * font_scale).max(34.)
                }
                _ => 48.,
            };
            let start = top;
            top += extent;
            PlaceRow {
                kind,
                top: start,
                extent,
                title,
                subtitle,
                icon: text(row, "icon"),
                badge: text(row, "badge"),
                color: color(row, "color"),
                marker_ink: bookmark_ink(color(row, "color")),
                accented: row["accented"].as_bool().unwrap_or_default(),
                action: number(row, "action"),
                secondary: number(row, "secondary"),
                secondary_icon: text(row, "secondaryIcon"),
                tertiary: number(row, "tertiary"),
                tertiary_icon: text(row, "tertiaryIcon"),
                chips: ModelRc::new(VecModel::from(chips)),
            }
        })
        .collect()
}

struct PlacesPanel {
    component: Places,
    action: Rc<Cell<i32>>,
    previous_rows: RefCell<Value>,
    previous_size: Cell<(f32, f32)>,
    previous_scroll: Cell<i32>,
}
impl Panel for PlacesPanel {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(value) = serde_json::from_str::<Value>(model) else {
            return;
        };
        self.component.set_dark(dark);
        self.component.set_font_scale(font_scale);
        self.component.set_tab(number(&value, "tab").clamp(0, 2));
        self.component
            .set_has_query(value["hasQuery"].as_bool().unwrap_or(false));
        self.component
            .set_focused(value["focused"].as_bool().unwrap_or(false));
        let mut previous = self.previous_rows.borrow_mut();
        let width = value["width"].as_f64().unwrap_or(360.).clamp(160., 640.) as f32;
        let size = (width, font_scale);
        if *previous != value["rows"] || self.previous_size.get() != size {
            let rows = rows(&value["rows"], width, font_scale);
            let height = rows.last().map_or(0., |row| row.top + row.extent);
            self.component.set_list_height(height);
            self.component.set_rows(ModelRc::new(VecModel::from(rows)));
            *previous = value["rows"].clone();
            self.previous_size.set(size);
        }
        self.component.set_scroll_start(number(&value, "scrollStart").max(0) as f32);
        self.component.set_revision(number(&value, "revision"));
    }
    fn action(&self) -> i32 {
        let action = self.action.take();
        if action != 0 { return action; }
        let scroll = self.component.get_scroll_position().round() as i32;
        if self.previous_scroll.replace(scroll) != scroll { -scroll-1 } else { 0 }
    }
    fn hide(&self) {
        let _ = self.component.hide();
    }
}

pub(super) fn create() -> Option<Box<dyn Panel>> {
    let component = Places::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let result = action.clone();
    component.on_chosen(move |value| result.set(value));
    component.show().ok()?;
    Some(Box::new(PlacesPanel {
        component,
        action,
        previous_rows: RefCell::new(Value::Null),
        previous_size: Cell::new((0., 0.)),
        previous_scroll: Cell::new(0),
    }))
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn place_rows_preserve_badges_and_actions() {
        let model = serde_json::json!([{
            "kind":0,"title":"Дом","subtitle":"Невский проспект",
            "action":101,"secondary":102,"tertiary":103,"badge":"🏠",
            "color": -16776961,"accented":true
        },{
            "kind":1,"chips":[{"title":"Работа","icon":"WORK","action":104,"plus":true}]
        }]);
        let got = rows(&model, 360., 1.);
        use slint::Model;
        assert_eq!(got[0].badge, "🏠");
        assert_eq!(got[0].color, Color::from_argb_encoded(0xff0000ff));
        assert_eq!(got[0].secondary, 102);
        assert!(got[0].accented);
        assert_eq!(got[1].chips.row_data(0).unwrap().title, "Работа");
        assert!(got[1].chips.row_data(0).unwrap().plus);
    }
    fn click(window: &crate::MinimalSoftwareWindow, x: f32, y: f32) {
        use crate::{LogicalPosition, PointerEventButton, WindowEvent};
        let position = LogicalPosition::new(x, y);
        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed { position, button });
        window.dispatch_event(WindowEvent::PointerReleased { position, button });
    }

    #[test]
    fn search_tabs_rows_secondary_actions_and_scroll_hit_testing() {
        use crate::{
            LogicalPosition, PhysicalSize, Pixel, PointerEventButton, RepaintBufferType,
            WindowEvent, ALLOCATED,
        };
        crate::platform(RepaintBufferType::NewBuffer).unwrap();
        let panel = create().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        window.set_size(PhysicalSize::new(360, 500));
        let list = (0..20)
            .map(|i| {
                serde_json::json!({
                    "kind":0,"title": format!("Остановка {}",i+1),
                    "subtitle":"Санкт-Петербург","icon":"PIN",
                    "action":100+i,"secondary":200+i,"secondaryIcon":"DIRECTIONS",
                    "tertiary":300+i,"tertiaryIcon":"CLOSE",
                })
            })
            .collect::<Vec<_>>();
        panel.update(
            &serde_json::json!({
                "tab":0,"revision":1,"focused":true,"hasQuery":true,"rows":list,
            })
            .to_string(),
            false,
            1.,
        );
        let mut pixels = vec![Pixel::default(); 360 * 500];
        assert!(window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 360);
        }));
        assert_eq!(pixels[0].alpha, 255);
        click(&window, 18., 22.);
        assert_eq!(panel.action(), 1);
        click(&window, 180., 75.);
        assert_eq!(panel.action(), 11);
        click(&window, 260., 76.);
        assert_eq!(panel.action(), 12);
        click(&window, 294., 25.);
        assert_eq!(panel.action(), 3);
        click(&window, 340., 25.);
        assert_eq!(panel.action(), 2);
        click(&window, 90., 133.);
        assert_eq!(panel.action(), 100);
        click(&window, 293., 133.);
        assert_eq!(panel.action(), 200);
        click(&window, 337., 133.);
        assert_eq!(panel.action(), 300);
        // Touch dragging must scroll content without activating the row
        // underneath the beginning or the end of the gesture.
        let position = LogicalPosition::new(120., 360.);
        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed { position, button });
        for y in [341., 306., 278., 244., 205., 170.] {
            window.dispatch_event(WindowEvent::PointerMoved {
                position: LogicalPosition::new(120., y),
            });
        }
        window.dispatch_event(WindowEvent::PointerReleased {
            position: LogicalPosition::new(120., 170.),
            button,
        });
        assert!(panel.action() <= 0);
        // Settle the drag then wheel-scroll deeper to exercise the reused
        // viewport. The first source item cannot still be hit here.
        window.dispatch_event(WindowEvent::PointerScrolled {
            position: LogicalPosition::new(120., 240.),
            delta_x: 0.,
            delta_y: -220.,
        });
        window.request_redraw();
        assert!(window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 360);
        }));
        click(&window, 90., 145.);
        let scrolled = panel.action();
        assert!(
            (101..120).contains(&scrolled),
            "scrolled row action {scrolled}"
        );
        panel.hide();
    }
}
