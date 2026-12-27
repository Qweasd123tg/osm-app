use super::*;
use serde_json::Value;
use slint::{Model, VecModel};

use super::ui::{OfflineButton, OfflineGroup, OfflineRow, OfflineScene};

struct Offline {
    component: OfflineScene,
    groups: Rc<VecModel<OfflineGroup>>,
    action: Rc<Cell<i32>>,
}

pub(super) fn create() -> Option<Box<dyn super::scene::Panel>> {
    let component = OfflineScene::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    component.on_chosen(move |value| signal.set(value));
    let groups = Rc::new(VecModel::default());
    component.set_groups(groups.clone().into());
    component.show().ok()?;
    Some(Box::new(Offline {
        component,
        groups,
        action,
    }))
}

fn text(value: &Value, name: &str) -> slint::SharedString {
    value[name].as_str().unwrap_or_default().into()
}
fn number(value: &Value, name: &str) -> i32 {
    value[name]
        .as_i64()
        .and_then(|n| n.try_into().ok())
        .unwrap_or_default()
}
fn parse_button(value: &Value) -> OfflineButton {
    OfflineButton {
        title: text(value, "title"),
        tone: number(value, "tone"),
        action: number(value, "action"),
    }
}
fn parse_row(value: &Value) -> OfflineRow {
    let buttons: Vec<_> = value["buttons"]
        .as_array()
        .map(|v| v.iter().map(parse_button).collect())
        .unwrap_or_default();
    OfflineRow {
        kind: number(value, "kind"),
        action: number(value, "action"),
        title: text(value, "title"),
        detail: text(value, "detail"),
        progress: value["progress"].as_f64().unwrap_or_default() as f32,
        buttons: Rc::new(VecModel::from(buttons)).into(),
    }
}
fn same(a: &OfflineRow, b: &OfflineRow) -> bool {
    a.kind == b.kind
        && a.action == b.action
        && a.title == b.title
        && a.detail == b.detail
        && a.progress == b.progress
        && a.buttons.iter().eq(b.buttons.iter())
}
fn parse_group(value: &Value) -> OfflineGroup {
    let rows: Vec<_> = value["rows"]
        .as_array()
        .map(|v| v.iter().map(parse_row).collect())
        .unwrap_or_default();
    OfflineGroup {
        title: text(value, "title"),
        card: value["card"].as_bool().unwrap_or_default(),
        rows: Rc::new(VecModel::from(rows)).into(),
    }
}
impl super::scene::Panel for Offline {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        self.component.set_dark(dark);
        self.component.set_font_scale(font_scale);
        let Some(groups) = data["groups"].as_array() else {
            return;
        };
        let next: Vec<_> = groups
            .iter()
            .filter(|v| v["rows"].as_array().is_some_and(|rows| !rows.is_empty()))
            .map(parse_group)
            .collect();
        if next.len() != self.groups.row_count() {
            self.groups.set_vec(next);
        } else {
            for (index, group) in next.into_iter().enumerate() {
                let old = self.groups.row_data(index).unwrap();
                if old.title != group.title
                    || old.card != group.card
                    || old.rows.row_count() != group.rows.row_count()
                {
                    self.groups.set_row_data(index, group);
                    continue;
                }
                if let Some(rows) = old.rows.as_any().downcast_ref::<VecModel<OfflineRow>>() {
                    for (position, row) in group.rows.iter().enumerate() {
                        if !same(&rows.row_data(position).unwrap(), &row) {
                            rows.set_row_data(position, row);
                        }
                    }
                } else {
                    self.groups.set_row_data(index, group);
                }
            }
        }
    }
    fn action(&self) -> i32 {
        self.action.take()
    }
    fn reduce_motion(&self, reduced: bool) {
        self.component.global::<super::ui::Material>().set_reduced(reduced);
    }

    fn hide(&self) {
        let _ = self.component.hide();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Screen {
        panel: Box<dyn super::super::scene::Panel>,
        window: Rc<MinimalSoftwareWindow>,
        width: usize,
        height: usize,
        scale: f32,
    }

    impl Screen {
        fn new(width: usize, height: usize, scale: f32) -> Self {
            platform(RepaintBufferType::ReusedBuffer).unwrap();
            let panel = create().unwrap();
            panel.reduce_motion(true);
            let window = ALLOCATED.take().unwrap();
            window.set_size(PhysicalSize::new(width as u32, height as u32));
            Self { panel, window, width, height, scale }
        }

        fn layout(&self, model: &str) {
            self.panel.update(model, false, self.scale);
            let mut pixels = vec![Pixel::default(); self.width * self.height];
            self.window.request_redraw();
            assert!(self.window.draw_if_needed(|renderer| { renderer.render(&mut pixels, self.width); }));
            assert!(pixels.iter().any(|pixel| pixel.alpha > 0));
        }

        fn press(&self, x: f32, y: f32) {
            self.window.dispatch_event(WindowEvent::PointerPressed {
                position: LogicalPosition::new(x, y), button: PointerEventButton::Left,
            });
        }

        fn release(&self, x: f32, y: f32) -> i32 {
            self.window.dispatch_event(WindowEvent::PointerReleased {
                position: LogicalPosition::new(x, y), button: PointerEventButton::Left,
            });
            self.panel.action()
        }

        fn tap(&self, x: f32, y: f32) -> i32 {
            self.press(x,y);
            self.release(x,y)
        }

        fn action_rows(&self, x: f32) -> Vec<i32> {
            (0..self.height).step_by(4).map(|y| self.tap(x,y as f32)).collect()
        }
    }

    impl Drop for Screen {
        fn drop(&mut self) { self.panel.hide(); }
    }

    #[test]
    fn narrow_large_text_keeps_every_package_action_reachable() {
        let screen = Screen::new(280, 650, 1.6);
        screen.layout(r#"{"groups":[{"title":"Пакет города","card":true,"rows":[
            {"kind":0,"title":"Подключение к источнику и подготовка поиска на устройстве"},
            {"kind":3,"buttons":[{"title":"Продолжить","action":5,"tone":1},
                 {"title":"Из файла","action":6,"tone":0},{"title":"Сбросить","action":7,"tone":2}]}]}]}"#);
        let rows = screen.action_rows(140.);
        for id in [5,6,7] {
            // At least 48 logical pixels of vertical target on the narrow layout.
            assert!(rows.iter().filter(|&&action| action == id).count() >= 12, "Missing target {id}");
        }
        let locations: Vec<_> = [5,6,7].into_iter().map(|id| rows.iter().position(|&a| a == id).unwrap()).collect();
        assert!(locations.windows(2).all(|pair| pair[0] < pair[1]));
    }

    #[test]
    fn compact_default_layout_keeps_two_secondary_buttons_side_by_side() {
        let screen = Screen::new(340, 300, 1.);
        screen.layout(r#"{"groups":[{"card":true,"rows":[{"kind":3,"buttons":[
            {"title":"Продолжить","action":5,"tone":1},{"title":"Из файла","action":6,"tone":0},
            {"title":"Сбросить","action":7,"tone":2}]}]}]}"#);
        let left = screen.action_rows(80.);
        let right = screen.action_rows(260.);
        let primary = left.iter().position(|&action| action == 5).unwrap();
        assert_eq!(right[primary],5);
        let secondary = left.iter().position(|&action| action == 6).unwrap();
        assert_eq!(right[secondary],7);
        assert!(primary < secondary);
    }

    #[test]
    fn long_area_name_does_not_overlap_its_refresh_and_delete_targets() {
        let screen = Screen::new(280, 550, 1.6);
        screen.layout(r#"{"groups":[{"title":"Сохранённые области","card":false,"rows":[
            {"kind":5,"title":"Очень длинное название сохранённой области Санкт-Петербурга","detail":"104 МБ","action":100,
              "buttons":[{"action":101,"tone":3},{"action":102,"tone":4}]}]}]}"#);
        let refresh = screen.action_rows(205.);
        let remove = screen.action_rows(253.);
        assert!(refresh.iter().filter(|&&action| action == 101).count() >= 12);
        assert!(remove.iter().filter(|&&action| action == 102).count() >= 12);
        let row = refresh.iter().position(|&action| action == 101).unwrap();
        assert_eq!(remove[row],102);
        assert_ne!(screen.tap(30.,row as f32 * 4.),100);
        assert!(screen.action_rows(100.).contains(&100));
    }

    #[test]
    fn progress_update_cannot_turn_pressed_download_into_cancel() {
        let screen = Screen::new(320, 240, 1.);
        screen.layout(r#"{"groups":[{"card":true,"rows":[{"kind":3,"buttons":[{"title":"Скачать","action":3,"tone":1}]}]}]}"#);
        let rows = screen.action_rows(160.);
        let y = rows.iter().position(|&action| action == 3).unwrap() as f32 * 4. + 20.;
        screen.press(160.,y);
        screen.layout(r#"{"groups":[{"card":true,"rows":[{"kind":3,"buttons":[{"title":"Отмена","action":3,"tone":1}]}]}]}"#);
        assert_eq!(screen.release(160.,y), 0);
        assert_eq!(screen.tap(160.,y), 3);
    }
}
