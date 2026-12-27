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

fn rows(data:&serde_json::Value)->ModelRc<WatchPickerRow>{
    ModelRc::new(VecModel::from(data.as_array().into_iter().flatten().map(|row|WatchPickerRow{
        label:row["label"].as_str().unwrap_or_default().into(),
        command:row["command"].as_i64().unwrap_or_default() as i32,
    }).collect::<Vec<_>>()))
}

impl scene::Panel for WatchPicker {
    fn update(&self, model:&str, dark:bool, font_scale:f32){
        let Ok(data)=serde_json::from_str::<serde_json::Value>(model) else{return;};
        self.panel.set_dark(dark);
        self.panel.set_font_scale(font_scale);
        self.panel.set_identity(data["identity"].as_str().unwrap_or_default().into());
        self.panel.set_mark(data["mark"].as_str().unwrap_or_default().into());
        self.panel.set_route_color(Color::from_argb_encoded(data["color"].as_i64().unwrap_or(0) as u32));
        self.panel.set_directions(rows(&data["directions"]));
        self.panel.set_stops(rows(&data["stops"]));
        self.panel.set_selected(data["selected"].as_i64().unwrap_or_default() as i32);
        self.panel.set_filtered(data["filtered"]==true);
        self.panel.set_focused(data["focused"]==true);
        self.panel.set_available(data["available"]==true);
        self.panel.set_header_height(data["header"].as_f64().unwrap_or(88.) as f32);
        self.panel.set_direction_height(data["directionHeight"].as_f64().unwrap_or(44.) as f32);
        self.panel.set_search_y(data["searchY"].as_f64().unwrap_or_default() as f32);
        self.panel.set_footer_height(data["footer"].as_f64().unwrap_or(74.) as f32);
        self.panel.set_compact(data["compact"]==true);
        self.panel.set_revision(data["revision"].as_i64().unwrap_or_default() as i32);
    }
    fn action(&self)->i32 {self.action.take()}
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
            "available":true,"header":88,"directionHeight":44,"searchY":266,"footer":74,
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
        click(120.,200.);
        assert_eq!(picker.action(),101);
        let stop=LogicalPosition::new(130.,340.);
        window.dispatch_event(WindowEvent::PointerPressed{position:stop,button});
        window.dispatch_event(WindowEvent::PointerReleased{position:LogicalPosition::new(-10.,-10.),button});
        assert_eq!(picker.action(),0);
        click(130.,340.);
        assert_eq!(picker.action(),1000);
        click(150.,645.);
        assert_eq!(picker.action(),2);
        picker.hide();
    }
}
