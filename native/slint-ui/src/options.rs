use super::*;
use serde_json::Value;
use slint::VecModel;

use super::ui::{RouteOption, RouteOptions, RouteRide, Stage};

struct Options {
    component: RouteOptions,
    action: Rc<Cell<i32>>,
    revision: Cell<i32>,
    scroll: Cell<i32>,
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
        scroll: Cell::new(-1),
    }))
}

fn text(row: &Value, key: &str) -> slint::SharedString {
    row[key].as_str().unwrap_or_default().into()
}

pub(super) fn rides(row: &Value) -> slint::ModelRc<RouteRide> {
    Rc::new(VecModel::from(row["rides"].as_array().map(|rides| {
        rides.iter().map(|ride| RouteRide {
            mark: text(ride,"mark"),
            number: text(ride,"number"),
            boarding: text(ride,"boarding"),
            tint: slint::Color::from_argb_encoded(ride["color"].as_i64().unwrap_or_default() as u32)
        }).collect::<Vec<_>>()
    }).unwrap_or_default())).into()
}

fn route(row: &Value) -> RouteOption {
    let stages: Vec<Stage> = super::widgets::stages(row["timeline"].as_str().unwrap_or_default());
    RouteOption {
        id: row["id"].as_i64().unwrap_or_default() as i32,
        duration: text(row, "duration"),
        distance: text(row, "distance"),
        arrival: text(row,"arrival"),
        rides: rides(row),
        metrics: text(row, "metrics"),
        waiting: text(row,"waiting"),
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
            component.set_scroll_start(data["scrollStart"].as_i64().unwrap_or_default().clamp(0,65535) as i32);
            let rows: Vec<RouteOption> = data["rows"]
                .as_array()
                .map(|rows| rows.iter().map(route).collect())
                .unwrap_or_default();
            component.set_routes(Rc::new(VecModel::from(rows)).into());
            component.set_revision(revision);
        }
    }

    fn action(&self) -> i32 {
        let command = self.action.take();
        if command != 0 {
            return command;
        }
        let scroll = self.component.get_scroll_position().clamp(0,65535);
        if self.scroll.replace(scroll) != scroll {
            return (32767 << 16) | scroll;
        }
        0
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

    #[test]
    fn restored_alternatives_scroll_and_filter_revision() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let panel=create().unwrap();
        let window=ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor:1. });
        window.set_size(PhysicalSize::new(320,610));
        let rides=serde_json::json!([
            {"mark":"TRAM_ROUTE","number":"45","boarding":"11:20","color":-1322000},
            {"mark":"BUS","number":"281К","boarding":"11:36","color":-16553600},
            {"mark":"SUBWAY","number":"2","boarding":"12:04","color":-16759552},
            {"mark":"TROLLEY_ROUTE","number":"10","boarding":"12:20","color":-7241728},
            {"mark":"BUS","number":"18","boarding":"12:30","color":-16553600}
        ]);
        let one=serde_json::json!({"id":101,"duration":"1 ч 18 мин","distance":"14,6 км","arrival":"12:42",
            "rides":rides,"metrics":"1,1 км пешком · 4 пересадки","waiting":"Ждать ≈ 15 мин",
            "timeline":"300	-16711936	-16777216	WALK	5 мин	5′
900	-2891280	-16759600	CLOCK	15 мин	15′
3600	-16776961	-1	BUS	281К · 60 мин	281К"
        });
        let rows:Vec<_>=(0..8).map(|i|{
            let mut row=one.clone();row["id"]=serde_json::json!(100+i);
            row
        }).collect();
        let model=serde_json::json!({"rows":rows,"revision":1,"total":8,"scrollStart":300,"filters":true});
        panel.update(&model.to_string(),false,1.25);
        let mut pixels=vec![Pixel::default();320*610];
        assert!(window.draw_if_needed(|r|{r.render(&mut pixels,320);}));
        assert_eq!(panel.action(),(32767<<16)|300);
        if let Ok(dir)=std::env::var("SLOI_JOURNEY_SNAPSHOT_DIR") {
            let mut ppm=std::fs::File::create(std::path::Path::new(&dir).join("options-narrow.ppm")).unwrap();
            use std::io::Write;
            writeln!(ppm,"P6\n320 610\n255").unwrap();
            for p in &pixels { ppm.write_all(&[p.red,p.green,p.blue]).unwrap(); }
        }
        let filtered=serde_json::json!({"rows":[one],"revision":2,"total":8,"query":true});
        panel.update(&filtered.to_string(),false,1.25);
        window.draw_if_needed(|r|{r.render(&mut pixels,320);});
        assert_eq!(panel.action(),(32767<<16));
        let position=LogicalPosition::new(120.,240.);
        let button=PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed {position,button});
        window.dispatch_event(WindowEvent::PointerReleased {position,button});
        assert_eq!(panel.action(),101,"filtered card remains tappable at larger text size");
        panel.hide();
    }
}
