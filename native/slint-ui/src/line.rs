use super::ui::{LineDirection, LinePanel, LineStop};
use super::*;
use serde_json::Value;
use slint::{Color, ModelRc, VecModel};

struct Line {
    view: LinePanel,
    action: Rc<Cell<i32>>,
    offset: Cell<i32>,
}

pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let view = LinePanel::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    view.on_chosen(move |command| signal.set(command));
    view.show().ok()?;
    Some(Box::new(Line { view, action, offset: Cell::new(0) }))
}

impl scene::Panel for Line {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else { return };
        let items = data["stops"].as_array().into_iter().flatten().map(|row| LineStop {
            label: row["label"].as_str().unwrap_or_default().into(),
            top: row["top"].as_f64().unwrap_or_default() as f32,
            extent: row["height"].as_f64().unwrap_or(56.) as f32,
        }).collect::<Vec<_>>();
        let dirs = data["directions"].as_array().into_iter().flatten().map(|row| LineDirection {
            label: row["label"].as_str().unwrap_or_default().into(),
            destination: row["terminal"].as_str().unwrap_or_default().into(),
        }).collect::<Vec<_>>();
        let panel = &self.view;
        let direction = data["direction"].as_i64().unwrap_or(0) as i32;
        let revision = data["positionVersion"].as_i64().map_or_else(
            || panel.get_revision().wrapping_add(1), |value| value as i32);
        let moved = revision != panel.get_revision() || direction != panel.get_direction();
        panel.set_dark(dark);
        panel.set_font_scale(font_scale);
        panel.set_route_color(Color::from_argb_encoded(data["color"].as_i64().unwrap_or(-1) as u32));
        panel.set_direction(direction);
        panel.set_directions(ModelRc::new(VecModel::from(dirs)));
        panel.set_stops(ModelRc::new(VecModel::from(items)));
        panel.set_header(data["header"].as_f64().unwrap_or(64.) as f32);
        panel.set_content_extent(data["height"].as_f64().unwrap_or_default() as f32);
        if moved {
            panel.set_current(data["current"].as_i64().unwrap_or(-1) as i32);
            panel.set_initial_scroll(data["offset"].as_f64().unwrap_or_default() as f32);
            panel.set_reveal(data["reveal"] == true);
            panel.set_revision(revision);
        }
    }

    fn action(&self) -> i32 { self.action.take() }
    fn viewport_change(&self) -> i32 {
        let next = self.view.get_viewport_offset();
        if self.offset.replace(next) == next { 0 } else { 0x7fff0000 | next }
    }
    fn reduce_motion(&self, reduced: bool) {
        self.view.global::<super::ui::Material>().set_reduced(reduced);
    }
    fn hide(&self) { let _ = self.view.hide(); }
}
