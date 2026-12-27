use super::ui::{WatchPickerPanel, WatchPickerRow};
use super::*;
use slint::{Color, ModelRc, VecModel};

struct WatchPicker {
    panel: WatchPickerPanel,
    action: Rc<Cell<i32>>,
}

pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let panel=WatchPickerPanel::new().ok()?;
    let action=Rc::new(Cell::new(0));
    let signal=action.clone();
    panel.on_chosen(move |value|signal.set(value));
    panel.show().ok()?;
    Some(Box::new(WatchPicker{panel,action}))
}

fn rows(data: &serde_json::Value, gap: f32) -> (ModelRc<WatchPickerRow>, f32) {
    let count = data.as_array().map_or(0, Vec::len);
    let mut top = 0.;
    let rows = data.as_array().into_iter().flatten().enumerate().map(|(i,row)| {
        let extent = row["extent"].as_f64().unwrap_or(56.) as f32;
        let item = WatchPickerRow {
            label: row["label"].as_str().unwrap_or_default().into(),
            command: row["command"].as_i64().unwrap_or_default() as i32,
            top,
            extent,
            first: row["first"].as_bool().unwrap_or(i==0),
            last: row["last"].as_bool().unwrap_or(i+1==count),
            before: row["before"].as_bool().unwrap_or(i>0),
            after: row["after"].as_bool().unwrap_or(i+1<count),
        };
        top += extent + gap;
        item
    }).collect::<Vec<_>>();
    (ModelRc::new(VecModel::from(rows)), (top-gap).max(0.))
}

impl scene::Panel for WatchPicker {
    fn update(&self, model:&str, dark:bool, font_scale:f32){
        let Ok(data)=serde_json::from_str::<serde_json::Value>(model) else{return;};
        self.panel.set_dark(dark);
        self.panel.set_font_scale(font_scale);
        self.panel.set_identity(data["identity"].as_str().unwrap_or_default().into());
        self.panel.set_mark(data["mark"].as_str().unwrap_or_default().into());
        self.panel.set_route_color(Color::from_argb_encoded(data["color"].as_i64().unwrap_or(0) as u32));
        let (directions,direction_height) = rows(&data["directions"],2.);
        let (stops,stop_height) = rows(&data["stops"],0.);
        self.panel.set_directions(directions);
        self.panel.set_directions_height(direction_height);
        self.panel.set_stops(stops);
        self.panel.set_stops_height(stop_height);
        self.panel.set_selected(data["selected"].as_i64().unwrap_or_default() as i32);
        self.panel.set_filtered(data["filtered"]==true);
        self.panel.set_focused(data["focused"]==true);
        self.panel.set_available(data["available"]==true);
        self.panel.set_header_height(data["header"].as_f64().unwrap_or(100.) as f32);
        self.panel.set_search_height(data["searchHeight"].as_f64().unwrap_or(56.) as f32);
        self.panel.set_search_y(data["searchY"].as_f64().unwrap_or_default() as f32);
        self.panel.set_footer_height(data["footer"].as_f64().unwrap_or(76.) as f32);
        self.panel.set_compact(data["compact"]==true);
        self.panel.set_tiny(data["tiny"]==true);
        self.panel.set_mobile(data["mobile"]==true);
        self.panel.set_revision(data["revision"].as_i64().unwrap_or_default() as i32);
    }
    fn action(&self)->i32 {self.action.take()}
    fn reduce_motion(&self, reduced: bool) {
        self.panel.global::<super::ui::Material>().set_reduced(reduced);
    }

    fn hide(&self){let _=self.panel.hide();}
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn watch_picker_dispatches_direction_stop_and_cancelled_press() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let picker=create().unwrap();
        let window=ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged {scale_factor:1.});
        window.set_size(PhysicalSize::new(380,684));
        picker.update(&serde_json::json!({
            "identity":"Трамвай 45 · Бортовой № 1412","mark":"TRAM_ROUTE","color":0xffeb5a2bu32,
            "directions":[{"label":"Пр. Юрия Гагарина","command":100},{"label":"Ст. метро Купчино","command":101}],
            "selected":0,"stops":[{"label":"Ст. метро Купчино","command":1000},{"label":"Малая Балканская ул.","command":1001}],
            "available":true,"header":96,"searchHeight":56,"searchY":284,"footer":76,
            "revision":1
        }).to_string(),false,1.);
        let mut pixels=vec![Pixel::default();380*684];
        assert!(window.draw_if_needed(|renderer|{renderer.render(&mut pixels,380);}));
        let button=PointerEventButton::Left;
        let click=|x:f32,y:f32| {
            let position=LogicalPosition::new(x,y);
            window.dispatch_event(WindowEvent::PointerPressed{position,button});
            window.dispatch_event(WindowEvent::PointerReleased{position,button});
        };
        click(120.,218.);
        assert_eq!(picker.action(),101);
        let stop=LogicalPosition::new(130.,372.);
        window.dispatch_event(WindowEvent::PointerPressed{position:stop,button});
        window.dispatch_event(WindowEvent::PointerReleased{position:LogicalPosition::new(-10.,-10.),button});
        assert_eq!(picker.action(),0);
        click(130.,372.);
        assert_eq!(picker.action(),1000);
        click(150.,645.);
        assert_eq!(picker.action(),2);
        picker.hide();
    }
    #[test]
    fn compact_keyboard_layout_exposes_matches_and_other_directions() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let picker = create().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        window.set_size(PhysicalSize::new(320,248));
        picker.update(&serde_json::json!({
            "identity":"Троллейбус 29В · Бортовой № 123 · Госномер А123ВС",
            "mark":"TROLLEY_ROUTE","color":0xffad812du32,
            "header":48,"searchY":54,"searchHeight":48,"footer":0,
            "compact":true,"tiny":true,"focused":true,"filtered":true,"available":true,"revision":1,
            "directions":[
                {"label":"Ст. метро Проспект Просвещения","command":100,"extent":56},
                {"label":"Станция Ручьи","command":101,"extent":56}
            ],
            "selected":0,
            "stops":[
                {"label":"Площадь Мужества","command":1234,"extent":56},
                {"label":"Улица Академика Байкова","command":1235,"extent":56}
            ]
        }).to_string(),false,1.15);
        let mut pixels=vec![Pixel::default();320*248];
        assert!(window.draw_if_needed(|renderer| {renderer.render(&mut pixels,320);}));
        if let Ok(dir)=std::env::var("SLOI_MAP_CARDS_SNAPSHOT_DIR") {
            let mut ppm=std::fs::File::create(std::path::Path::new(&dir).join("watch-keyboard.ppm")).unwrap();
            use std::io::Write;
            writeln!(ppm,"P6\n320 248\n255").unwrap();
            for p in &pixels { ppm.write_all(&[p.red,p.green,p.blue]).unwrap(); }
        }
        let click=|x,y|{
            let position=LogicalPosition::new(x,y);
            let button=PointerEventButton::Left;
            window.dispatch_event(WindowEvent::PointerPressed {position,button});
            window.dispatch_event(WindowEvent::PointerReleased {position,button});
        };
        click(120.,134.);
        assert_eq!(picker.action(),1234,"first matching stop is visible beneath the keyboard");
        window.dispatch_event(WindowEvent::PointerScrolled {
            position:LogicalPosition::new(120.,164.),delta_x:0.,delta_y:400.,
        });
        click(120.,160.);
        assert_eq!(picker.action(),100,"scroll up still reveals both directions");
        window.dispatch_event(WindowEvent::PointerScrolled {
            position:LogicalPosition::new(120.,160.),delta_x:0.,delta_y:-500.,
        });
        click(160.,206.);
        assert_eq!(picker.action(),2,"map action remains reachable in the scroll");
        click(274.,78.);
        assert_eq!(picker.action(),3,"clear remains a separate action");
        picker.hide();
    }

}
