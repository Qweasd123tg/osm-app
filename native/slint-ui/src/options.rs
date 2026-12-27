use super::*;
use serde_json::Value;
use slint::VecModel;

use super::ui::{RouteOption, RouteOptions, RouteRide, Stage};

struct Options {
    component: RouteOptions,
    action: Rc<Cell<i32>>,
    revision: Cell<i32>,
}

pub(super) fn create() -> Option<Box<dyn super::scene::Panel>> {
    let component = RouteOptions::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    component.on_chosen(move |value| signal.set(value));
    component.show().ok()?;
    Some(Box::new(Options {
        component,
        action,
        revision: Cell::new(-1),
    }))
}

fn text(row: &Value, key: &str) -> slint::SharedString {
    row[key].as_str().unwrap_or_default().into()
}

fn route(row: &Value) -> RouteOption {
    let stages: Vec<Stage> = super::widgets::stages(row["timeline"].as_str().unwrap_or_default());
    RouteOption {
        id: row["id"].as_i64().unwrap_or_default() as i32,
        duration: text(row, "duration"),
        distance: text(row, "distance"),
        lines: text(row, "lines"),
        rides: Rc::new(VecModel::from(
            row["rides"]
                .as_array()
                .map(|rides| {
                    rides
                        .iter()
                        .map(|ride| RouteRide {
                            mark: text(ride, "mark"),
                            number: text(ride, "number"),
                        })
                        .collect::<Vec<_>>()
                })
                .unwrap_or_default(),
        ))
        .into(),
        metrics: text(row, "metrics"),
        selected: row["selected"].as_bool().unwrap_or(false),
        simple: row["simple"].as_bool().unwrap_or(false),
        stages: Rc::new(VecModel::from(stages)).into(),
    }
}

impl super::scene::Panel for Options {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let component = &self.component;
        component.set_dark(dark);
        component.set_mobile(data["mobile"].as_bool().unwrap_or(false));
        component.set_font_scale(font_scale);
        component.set_query(data["query"].as_bool().unwrap_or(false));
        component.set_focused(data["focused"].as_bool().unwrap_or(false));
        component.set_filters(data["filters"].as_bool().unwrap_or(false));
        component.set_total(data["total"].as_i64().unwrap_or_default() as i32);
        let revision = data["revision"].as_i64().unwrap_or_default() as i32;
        if self.revision.replace(revision) != revision {
            let rows: Vec<RouteOption> = data["rows"]
                .as_array()
                .map(|rows| rows.iter().map(route).collect())
                .unwrap_or_default();
            component.set_routes(Rc::new(VecModel::from(rows)).into());
            component.set_revision(revision);
        }
    }

    fn action(&self) -> i32 {
        self.action.take()
    }
    fn hide(&self) {
        let _ = self.component.hide();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn options_scroll_filter_and_choose_preserve_original_route_id() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let panel = create().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        window.set_size(PhysicalSize::new(380, 640));
        let rows:Vec<_>=(0..8).map(|i| serde_json::json!({
            "id":100+i,"duration":"44 мин","distance":"12 км","lines":"Автобус 45",
            "rides":[{"mark":"BUS","number":"45"}],"metrics":"Пешком 5 мин · Ждать 4 мин",
            "timeline":"120\t-1\t-16777216\tWALK\t2 мин\t2′\n240\t-1\t-16777216\tCLOCK\t4 мин\t4′\n720\t-1\t-16777216\tBUS\t45 · 12 мин\t45"
        })).collect();
        let all = serde_json::json!({"total":rows.len(),"filters":true,"revision":1,"rows":rows});
        panel.update(&all.to_string(), false, 1.);
        let mut pixels = vec![Pixel::default(); 380 * 640];
        assert!(window.draw_if_needed(|r| {
            r.render(&mut pixels, 380);
        }));
        assert_eq!(pixels[0].alpha, 0, "dialog corner should be transparent");
        window.dispatch_event(WindowEvent::PointerScrolled {
            position: LogicalPosition::new(100., 400.),
            delta_x: 0.,
            delta_y: -180.,
        });
        let tap = |x, y| {
            let position = LogicalPosition::new(x, y);
            let button = PointerEventButton::Left;
            window.dispatch_event(WindowEvent::PointerPressed { position, button });
            window.dispatch_event(WindowEvent::PointerReleased { position, button });
        };
        tap(130., 250.);
        assert_eq!(panel.action(), 101);
        let filtered = serde_json::json!({"total":rows.len(),"filters":true,"revision":2,"query":true,
            "rows":[rows[6].clone()]});
        panel.update(&filtered.to_string(), false, 1.);
        tap(100., 250.);
        assert_eq!(panel.action(), 106);
        tap(332., 40.);
        assert_eq!(panel.action(), 1);
        panel.hide();
    }
}
