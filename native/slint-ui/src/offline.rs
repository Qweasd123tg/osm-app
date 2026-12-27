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
    fn hide(&self) {
        let _ = self.component.hide();
    }
}
