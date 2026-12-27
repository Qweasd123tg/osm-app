use super::ui::{PopupEntry, PopupPanel};
use super::*;
use slint::{Color, ModelRc, VecModel};

struct MapPopup {
    panel: PopupPanel,
    action: Rc<Cell<i32>>,
}

pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let panel = PopupPanel::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    panel.on_chosen(move |value| signal.set(value));
    panel.show().ok()?;
    Some(Box::new(MapPopup { panel, action }))
}

impl scene::Panel for MapPopup {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<serde_json::Value>(model) else {
            return;
        };
        let string = |key: &str| data[key].as_str().unwrap_or_default().into();
        self.panel.set_dark(dark);
        self.panel.set_font_scale(font_scale);
        self.panel.set_heading(string("name"));
        self.panel.set_mark(string("mark"));
        self.panel
            .set_tint(Color::from_argb_encoded(data["tint"].as_i64().unwrap_or(0) as u32));
        self.panel
            .set_heading_height(data["headingHeight"].as_f64().unwrap_or(48.) as f32);
        self.panel
            .set_content_height(data["contentHeight"].as_f64().unwrap_or(0.) as f32);
        let entries = data["rows"]
            .as_array()
            .into_iter()
            .flatten()
            .map(|row| PopupEntry {
                label: row["label"].as_str().unwrap_or_default().into(),
                mark: row["mark"].as_str().unwrap_or_default().into(),
                tint: Color::from_argb_encoded(row["tint"].as_i64().unwrap_or(0) as u32),
                command: row["command"].as_i64().unwrap_or_default() as i32,
                style: row["style"].as_i64().unwrap_or_default() as i32,
                primary: row["primary"] == true,
                active: row["active"] == true,
                enabled: row["enabled"] != false,
                first: row["first"] != false,
                last: row["last"] != false,
                left: row["left"].as_f64().unwrap_or(0.) as f32,
                top: row["top"].as_f64().unwrap_or(0.) as f32,
                extent: row["extent"].as_f64().unwrap_or(0.) as f32,
                height: row["height"].as_f64().unwrap_or(0.) as f32,
            })
            .collect::<Vec<_>>();
        self.panel.set_entries(ModelRc::new(VecModel::from(entries)));
        self.panel.set_revision(data["revision"].as_i64().unwrap_or_default() as i32);
    }
    fn action(&self) -> i32 {
        self.action.take()
    }
    fn reduce_motion(&self, reduced: bool) {
        self.panel.global::<super::ui::Material>().set_reduced(reduced);
    }

    fn hide(&self) {
        let _ = self.panel.hide();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn map_popup_actions_require_a_completed_tap() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let popup = create().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        window.set_size(PhysicalSize::new(300, 180));
        popup.update(
            &serde_json::json!({
                "name":"Ст. метро Купчино","mark":"TRAM_ROUTE","tint":0xffeb5a2bu32,
                "headingHeight":36,"contentHeight":116,
                "rows":[
                    {"label":"Сюда","mark":"DIRECTIONS","tint":0xff305fbcu32,
                     "command":2,"style":1,"primary":true,"left":0,"top":0,"extent":178,"height":44},
                    {"label":"45","mark":"TRAM","tint":0xffeb5a2bu32,
                     "command":3,"style":3,"left":0,"top":56,"extent":58,"height":36}
                ]
            }).to_string(),
            false,
            1.,
        );
        let mut pixels = vec![Pixel::default(); 300 * 180];
        assert!(window.draw_if_needed(|renderer| { renderer.render(&mut pixels, 300); }));
        assert_eq!(pixels[83 * 300 + 100].alpha, 255);
        let button=PointerEventButton::Left;
        let point=LogicalPosition::new(44., 118.);
        window.dispatch_event(WindowEvent::PointerPressed { position: point, button });
        window.dispatch_event(WindowEvent::PointerReleased {
            position: LogicalPosition::new(-10., -10.), button
        });
        assert_eq!(popup.action(), 0);
        window.dispatch_event(WindowEvent::PointerPressed { position: point, button });
        window.dispatch_event(WindowEvent::PointerReleased { position: point, button });
        assert_eq!(popup.action(), 3);
        let close=LogicalPosition::new(278.,24.);
        window.dispatch_event(WindowEvent::PointerPressed { position: close, button });
        window.dispatch_event(WindowEvent::PointerReleased { position: close, button });
        assert_eq!(popup.action(), 1);
        popup.hide();
    }
    #[test]
    fn disabled_action_does_not_activate_and_entrance_rows_remain_scrollable() {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let popup=create().unwrap();
        let window=ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged {scale_factor:1.});
        window.set_size(PhysicalSize::new(300,284));
        popup.update(&serde_json::json!({
            "name":"Девяткино","mark":"SUBWAY","tint":0xffd44745u32,
            "headingHeight":48,"contentHeight":336,"revision":1,
            "rows":[
                {"label":"Загружаю остановки…","mark":"CLOCK","command":2,"style":4,"enabled":false,
                    "primary":true,"left":0,"top":0,"extent":268,"height":56},
                {"label":"Входы и выходы","style":6,"left":0,"top":64,"extent":268,"height":24},
                {"label":"Вход/выход №1","mark":"METROTAB","tint":0xffd44745u32,"command":3,
                    "style":2,"first":true,"last":false,"left":0,"top":88,"extent":268,"height":56},
                {"label":"Вход/выход №2","mark":"METROTAB","tint":0xffd44745u32,"command":4,
                    "style":2,"first":false,"last":false,"left":0,"top":146,"extent":268,"height":56},
                {"label":"Вход/выход №3","mark":"METROTAB","tint":0xffd44745u32,"command":5,
                    "style":2,"first":false,"last":false,"left":0,"top":204,"extent":268,"height":56},
                {"label":"Вход/выход №4","mark":"METROTAB","tint":0xffd44745u32,"command":6,
                    "style":2,"first":false,"last":true,"left":0,"top":262,"extent":268,"height":56}
            ]
        }).to_string(),false,1.);
        let mut pixels=vec![Pixel::default();300*284];
        assert!(window.draw_if_needed(|renderer|{renderer.render(&mut pixels,300);}));
        if let Ok(dir)=std::env::var("SLOI_MAP_CARDS_SNAPSHOT_DIR") {
            let mut ppm=std::fs::File::create(std::path::Path::new(&dir).join("popup-list.ppm")).unwrap();
            use std::io::Write;
            writeln!(ppm,"P6\n300 284\n255").unwrap();
            for p in &pixels { ppm.write_all(&[p.red,p.green,p.blue]).unwrap(); }
        }
        let click=|x,y|{
            let position=LogicalPosition::new(x,y);
            let button=PointerEventButton::Left;
            window.dispatch_event(WindowEvent::PointerPressed {position,button});
            window.dispatch_event(WindowEvent::PointerReleased {position,button});
        };
        click(140.,88.);
        assert_eq!(popup.action(),0,"loading cannot open a second request");
        click(265.,173.);
        assert_eq!(popup.action(),3,"whole entrance row opens the entrance");
        window.dispatch_event(WindowEvent::PointerScrolled {
            position:LogicalPosition::new(180.,200.),delta_x:0.,delta_y:-290.,
        });
        click(140.,240.);
        assert_eq!(popup.action(),6,"entrances hidden below the viewport are reachable");
        popup.hide();
    }

}
