use super::*;
use serde_json::Value;
use slint::{ModelRc, VecModel};

use super::ui::{MenuEntry, MenuPanel};
struct Menu {
    component: MenuPanel,
    chosen: Rc<Cell<i32>>,
}
fn list(input: &Value) -> (ModelRc<MenuEntry>, f32) {
    let mut start = 0.;
    let data = input
        .as_array()
        .into_iter()
        .flatten()
        .map(|v| {
            let extent = v["extent"].as_f64().unwrap_or(48.) as f32;
            let entry = MenuEntry {
                label: v["label"].as_str().unwrap_or_default().into(),
                selected: v["selected"] == true,
                command: v["command"].as_i64().unwrap_or_default() as i32,
                start,
                extent,
            };
            start += extent;
            entry
        })
        .collect::<Vec<_>>();
    (ModelRc::new(VecModel::from(data)), start)
}
impl scene::Panel for Menu {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let panel = &self.component;
        panel.set_dark(dark);
        panel.set_font_scale(font_scale);
        panel.set_heading(data["title"].as_str().unwrap_or_default().into());
        panel.set_header(data["header"].as_f64().unwrap_or(64.) as f32);
        panel.set_footer(data["footer"].as_f64().unwrap_or(12.) as f32);
        panel.set_closable(data["cancel"] == true);
        panel.set_description(data["description"] == true);
        panel.set_filter(data["filter"] == true);
        panel.set_query(data["query"] == true);
        panel.set_directions(list(&data["groups"]).0);
        panel.set_buttons(list(&data["actions"]).0);
        let (rows, height) = list(&data["items"]);
        panel.set_extent(height);
        panel.set_entries(rows);
        panel.set_scroll_start(data["start"].as_f64().unwrap_or_default() as f32);
        panel.set_revision(data["revision"].as_i64().unwrap_or(0) as i32);
    }
    fn action(&self) -> i32 {
        self.chosen.take()
    }
    fn reduce_motion(&self, reduced: bool) {
        self.component.global::<super::ui::Material>().set_reduced(reduced);
    }

    fn hide(&self) {
        let _ = self.component.hide();
    }
}
pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let component = MenuPanel::new().ok()?;
    let chosen = Rc::new(Cell::new(0));
    let signal = chosen.clone();
    component.on_chosen(move |i| signal.set(i));
    component.show().ok()?;
    Some(Box::new(Menu { component, chosen }))
}
