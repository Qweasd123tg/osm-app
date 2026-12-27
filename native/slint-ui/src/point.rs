use super::ui::PointPanel;
use super::*;

struct PointCard {
    view: PointPanel,
    command: Rc<Cell<i32>>,
}
pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let view = PointPanel::new().ok()?;
    let command = Rc::new(Cell::new(0));
    let signal = command.clone();
    view.on_chosen(move |value| signal.set(value));
    view.show().ok()?;
    Some(Box::new(PointCard { view, command }))
}
impl scene::Panel for PointCard {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<serde_json::Value>(model) else {
            return;
        };
        self.view.set_dark(dark);
        self.view.set_font_scale(font_scale);
        self.view
            .set_heading(data["name"].as_str().unwrap_or_default().into());
        self.view
            .set_detail(data["detail"].as_str().unwrap_or_default().into());
        self.view
            .set_coordinates(data["coordinates"].as_str().unwrap_or_default().into());
        self.view.set_saved(data["saved"] == true);
    }
    fn action(&self) -> i32 {
        self.command.take()
    }
    fn reduce_motion(&self, reduced: bool) {
        self.view.global::<super::ui::Material>().set_reduced(reduced);
    }

    fn hide(&self) {
        let _ = self.view.hide();
    }
}
