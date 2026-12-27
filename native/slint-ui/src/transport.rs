use super::*;
use serde_json::Value;
use slint::{Color, ModelRc, VecModel};

use super::ui::{TransitEntry, TransitPanel};

struct Transit {
    panel: TransitPanel,
    action: Rc<Cell<i32>>,
}

fn rows(data: &Value) -> (ModelRc<TransitEntry>, f32) {
    let mut start = 0.;
    let values = data
        .as_array()
        .into_iter()
        .flatten()
        .map(|row| {
            let label = row["label"].as_str().unwrap_or_default();
            let extent = 46. + label.chars().count() as f32 * 9.;
            let item = TransitEntry {
                label: label.into(),
                detail: row["detail"].as_str().unwrap_or_default().into(),
                number: row["number"].as_str().unwrap_or_default().into(),
                mark: row["mark"].as_str().unwrap_or_default().into(),
                command: row["command"].as_i64().unwrap_or(0) as i32,
                tint: Color::from_argb_encoded(row["tint"].as_i64().unwrap_or_default() as u32),
                selected: row["selected"].as_bool().unwrap_or(false),
                start,
                extent,
            };
            start += extent + 6.;
            item
        })
        .collect::<Vec<_>>();
    (ModelRc::new(VecModel::from(values)), start)
}

impl scene::Panel for Transit {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let panel = &self.panel;
        panel.set_dark(dark);
        panel.set_font_scale(font_scale);
        panel.set_live(data["live"] == true);
        panel.set_all(data["all"] == true);
        panel.set_watching(data["watching"] == true);
        panel.set_loading(data["loading"] == true);
        panel.set_route_name(data["route"].as_str().unwrap_or_default().into());
        let (recent, width) = rows(&data["recent"]);
        panel.set_recent_length(width);
        panel.set_recent(recent);
        panel.set_lines(rows(&data["lines"]).0);
        panel.set_entries(rows(&data["items"]).0);
        panel.set_metro(data["metro"] == true);
    }
    fn action(&self) -> i32 {
        self.action.take()
    }
    fn hide(&self) {
        let _ = self.panel.hide();
    }
}
pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let panel = TransitPanel::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    panel.on_chosen(move |v| signal.set(v));
    panel.show().ok()?;
    Some(Box::new(Transit { panel, action }))
}
