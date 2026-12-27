use slint::Color;
use super::ui::GuidePanel;
use super::*;

struct Guide {
    view: GuidePanel,
    command: Rc<Cell<i32>>,
}

pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let view = GuidePanel::new().ok()?;
    let command = Rc::new(Cell::new(0));
    let signal = command.clone();
    view.on_chosen(move |value| signal.set(value));
    view.show().ok()?;
    Some(Box::new(Guide { view, command }))
}

impl scene::Panel for Guide {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<serde_json::Value>(model) else {
            return;
        };
        let value = |key: &str| data[key].as_str().unwrap_or_default().into();
        self.view.set_dark(dark);
        self.view.set_font_scale(font_scale);
        self.view.set_following(data["following"] == true);
        self.view.set_expanded(data["expanded"] == true);
        self.view.set_expandable(data["expandable"] == true);
        self.view.set_fraction(data["fraction"].as_f64().unwrap_or(0.).clamp(0., 1.) as f32);
        self.view.set_remaining(value("remaining"));
        self.view.set_total(value("total"));
        self.view.set_cue_title(value("title"));
        self.view.set_detail(value("detail"));
        self.view.set_mark(value("mark"));
        self.view.set_boarding(value("boarding"));
        self.view.set_metrics_height(data["metricsHeight"].as_f64().unwrap_or(48.).max(48.) as f32);
        let color = |key: &str, fallback: u32| {
            Color::from_argb_encoded(data[key].as_i64().map(|n| n as u32).unwrap_or(fallback))
        };
        self.view.set_badge_fill(color("badgeFill", 0xffe4edff));
        self.view.set_badge_ink(color("badgeInk", 0xff18458f));
        self.view.set_progress_ink(color("progressInk", 0xff305fbc));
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
