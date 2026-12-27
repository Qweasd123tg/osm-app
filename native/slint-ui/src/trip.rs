use super::*;
use serde_json::Value;
use slint::VecModel;

use super::ui::{Stage, TripScene};

struct Trip {
    component: TripScene,
    action: Rc<Cell<i32>>,
}

pub(super) fn create() -> Option<Box<dyn super::scene::Panel>> {
    Some(Box::new(new_trip()?))
}

fn new_trip() -> Option<Trip> {
    let component = TripScene::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    component.on_chosen(move |value| signal.set(value));
    component.show().ok()?;
    Some(Trip { component, action })
}

impl super::scene::Panel for Trip {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        self.component.set_dark(dark);
        self.component.set_font_scale(font_scale);
        self.component.set_simple(data["simple"].as_bool().unwrap_or(false));
        self.component
            .set_active(data["active"].as_bool().unwrap_or(false));
        self.component
            .set_can_start(data["start"].as_bool().unwrap_or(false));
        self.component
            .set_duration(data["duration"].as_str().unwrap_or_default().into());
        self.component
            .set_distance(data["distance"].as_str().unwrap_or_default().into());
        self.component.set_arrival(data["arrival"].as_str().unwrap_or_default().into());
        self.component.set_summary(data["summary"].as_str().unwrap_or_default().into());
        self.component.set_summary_height(data["summaryHeight"].as_f64().unwrap_or(0.) as f32);
        self.component.set_page(data["page"].as_str().unwrap_or_default().into());
        self.component.set_rides(super::options::rides(&data));
        let stages: Vec<Stage> =
            super::widgets::stages(data["timeline"].as_str().unwrap_or_default());
        self.component
            .set_stages(Rc::new(VecModel::from(stages)).into());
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
    use crate::scene::Panel;

    #[test]
    fn timeline_draws_and_navigation_requires_a_completed_tap() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let trip = new_trip().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        window.set_size(PhysicalSize::new(340, 94));
        let model = r#"{"duration":"44 мин","distance":"15,2 км","active":true,
            "start":true,"timeline":"60\t-16711936\t-16777216\tWALK\t1 мин\t1′\n180\t-16776961\t-1\tBUS\t45 · 3 мин\t45"}"#;
        trip.update(model, false, 1.);
        let mut pixels = vec![Pixel::default(); 340 * 94];
        assert!(window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 340);
        }));
        let walk = pixels[60 * 340 + 42];
        assert!(walk.green > 210 && walk.red < 32 && walk.blue < 32);
        let bus = pixels[60 * 340 + 250];
        assert!(bus.blue > 210 && bus.red < 32 && bus.green < 32);
        let button = PointerEventButton::Left;
        let start = LogicalPosition::new(285., 23.);
        window.dispatch_event(WindowEvent::PointerPressed {
            position: start,
            button,
        });
        window.dispatch_event(WindowEvent::PointerReleased {
            position: LogicalPosition::new(-10., -10.),
            button,
        });
        assert_eq!(trip.action(), 0);
        window.dispatch_event(WindowEvent::PointerPressed {
            position: start,
            button,
        });
        window.dispatch_event(WindowEvent::PointerReleased {
            position: start,
            button,
        });
        assert_eq!(trip.action(), 1);
        let body=LogicalPosition::new(42.,64.);
        window.dispatch_event(WindowEvent::PointerPressed {position:body,button});
        window.dispatch_event(WindowEvent::PointerReleased {position:body,button});
        assert_eq!(trip.action(),1,"completed tap anywhere on selected card");
        window.dispatch_event(WindowEvent::PointerPressed {position:body,button});
        window.dispatch_event(WindowEvent::PointerReleased {position:LogicalPosition::new(-10.,64.),button});
        assert_eq!(trip.action(),0,"cancelled swipe");
        trip.update(
            &model.replace(r#""start":true"#, r#""start":false"#),
            false,
            1.,
        );
        window.dispatch_event(WindowEvent::PointerPressed {
            position: start,
            button,
        });
        window.dispatch_event(WindowEvent::PointerReleased {
            position: start,
            button,
        });
        assert_eq!(trip.action(), 0);
        trip.hide();
    }
}
