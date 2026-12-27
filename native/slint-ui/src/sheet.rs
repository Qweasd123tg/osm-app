use super::*;
use serde_json::Value;
use slint::{Model, VecModel};

use super::ui::{SheetRow, SheetScene};

struct Sheet {
    component: SheetScene,
    rows: Rc<VecModel<SheetRow>>,
    action: Rc<Cell<i32>>,
    last_scroll: Cell<i32>,
    initialized: Cell<bool>,
}

pub(super) fn create() -> Option<Box<dyn super::scene::Panel>> {
    new_sheet().map(|sheet| Box::new(sheet) as Box<dyn super::scene::Panel>)
}

fn new_sheet() -> Option<Sheet> {
    let component = SheetScene::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    component.on_chosen(move |value| signal.set(value));
    let rows = Rc::new(VecModel::default());
    component.set_rows(rows.clone().into());
    component.show().ok()?;
    Some(Sheet {
        component,
        rows,
        action,
        last_scroll: Cell::new(0),
        initialized: Cell::new(false),
    })
}

fn number(value: &Value, name: &str) -> i32 {
    value[name]
        .as_i64()
        .and_then(|n| n.try_into().ok())
        .unwrap_or_default()
}

fn copy(value: &Value, name: &str) -> slint::SharedString {
    value[name].as_str().unwrap_or_default().into()
}

fn flag(value: &Value, name: &str) -> bool {
    value[name].as_bool().unwrap_or(false)
}

impl super::scene::Panel for Sheet {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let component = &self.component;
        component.set_dark(dark);
        component.set_font_scale(font_scale);
        component.set_heading(copy(&data, "title"));
        component.set_header_title(copy(&data, "headerTitle"));
        component.set_header_action(number(&data, "headerAction"));
        component.set_back_action(number(&data, "backAction"));
        component.set_page(flag(&data, "page"));
        component.set_layers(flag(&data, "layers"));
        let Some(rows) = data["rows"].as_array() else {
            return;
        };
        let same_length = self.rows.row_count() == rows.len();
        if !same_length {
            self.rows
                .set_vec(rows.iter().map(parse_row).collect::<Vec<_>>());
        } else {
            for (i, value) in rows.iter().enumerate() {
                let row = parse_row(value);
                let previous = self.rows.row_data(i).unwrap();
                if row_changed(&previous, &row) {
                    self.rows.set_row_data(i, row);
                }
            }
        }
        if !self.initialized.replace(true) {
            let offset = number(&data, "scroll").max(0) as f32;
            component.set_initial_scroll(offset);
        }
    }

    fn action(&self) -> i32 {
        let action = self.action.take();
        if action != 0 {
            return action;
        }
        let offset = (-self.component.get_scroll_y()).round().clamp(0., 65535.) as i32;
        if self.last_scroll.replace(offset) != offset {
            // The host remembers the scroll position across settings navigation.
            // This reserved command never invokes a control.
            return (32767 << 16) | offset;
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

fn parse_row(row: &Value) -> SheetRow {
    let options: Vec<slint::SharedString> = row["options"]
        .as_array()
        .map(|options| {
            options
                .iter()
                .map(|value| slint::SharedString::from(value.as_str().unwrap_or_default()))
                .collect()
        })
        .unwrap_or_default();
    SheetRow {
        kind: number(row, "kind"),
        title: copy(row, "title"),
        detail: copy(row, "detail"),
        glyph: copy(row, "glyph"),
        tint: slint::Color::from_argb_encoded(number(row, "tint") as u32),
        action: number(row, "action"),
        alternate: number(row, "alternate"),
        value: number(row, "value"),
        minimum: number(row, "minimum"),
        maximum: number(row, "maximum"),
        first: flag(row, "first"),
        last: flag(row, "last"),
        formatted_range: flag(row, "formattedRange"),
        options: Rc::new(VecModel::from(options)).into(),
    }
}

fn row_changed(a: &SheetRow, b: &SheetRow) -> bool {
    a.kind != b.kind
        || a.title != b.title
        || a.detail != b.detail
        || a.glyph != b.glyph
        || a.tint != b.tint
        || a.action != b.action
        || a.alternate != b.alternate
        || a.value != b.value
        || a.minimum != b.minimum
        || a.maximum != b.maximum
        || a.first != b.first
        || a.last != b.last
        || a.formatted_range != b.formatted_range
        || !a.options.iter().eq(b.options.iter())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::scene::Panel;

    fn open(width: u32, height: u32, model: &str) -> (Sheet, Rc<MinimalSoftwareWindow>) {
        platform(RepaintBufferType::NewBuffer).unwrap();
        let sheet = new_sheet().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        window.set_size(PhysicalSize::new(width, height));
        sheet.update(model, false, 1.);
        (sheet, window)
    }

    fn click(window: &MinimalSoftwareWindow, x: f32, y: f32) {
        let position = LogicalPosition::new(x, y);
        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed { position, button });
        window.dispatch_event(WindowEvent::PointerReleased { position, button });
    }

    #[test]
    fn route_filters_keep_done_and_back_on_the_same_page() {
        let model = r#"{"page":true,"title":"Параметры пути","backAction":1,
            "headerTitle":"Готово","headerAction":2,"rows":[
            {"kind":3,"title":"Без пересадок","alternate":3,"value":1}]}"#;
        for width in [320u32,408] {
            let (sheet, window) = open(width, 600, model);
            let mut pixels = vec![Pixel::default(); width as usize * 600];
            assert!(window.draw_if_needed(|renderer| {
                renderer.render(&mut pixels, width as usize);
            }));
            click(&window, width as f32 - 60., 32.);
            assert_eq!(sheet.action(), 2 << 16);
            click(&window, 38., 32.);
            assert_eq!(sheet.action(), 1 << 16);
            sheet.hide();
        }
    }

    #[test]
    fn settings_layout_clicks_follow_slint_rows_and_segment_indices() {
        let model = r#"{"title":"Настройки","page":true,"backAction":1,"rows":[
            {"kind":1,"title":"Офлайн-карты","glyph":"DOWNLOAD","action":2,"first":true,"last":true},
            {"kind":0,"title":"Вид карты"},
            {"kind":4,"action":3,"value":0,"options":["2D","3D"]},
            {"kind":3,"title":"Режим экономии","alternate":4,"value":0}
        ]}"#;
        let (sheet, window) = open(380, 650, model);
        let mut pixels = vec![Pixel::default(); 380 * 650];
        assert!(window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 380);
        }));
        assert_eq!(pixels[0].alpha, 255, "full page should be opaque");
        click(&window, 40., 110.);
        assert_eq!(sheet.action(), 2 << 16);
        click(&window, 280., 205.);
        assert_eq!(sheet.action(), (3 << 16) | 1);
        click(&window, 340., 270.);
        assert_eq!(sheet.action(), (4 << 16) | 1);
        click(&window, 38., 30.);
        assert_eq!(sheet.action(), 1 << 16);
        sheet.hide();
    }

    #[test]
    fn restored_scroll_keeps_layer_context_for_a_reopened_sheet() {
        let model = serde_json::json!({
            "title":"Слои карты","layers":true,"scroll":106,
            "rows":std::iter::once(serde_json::json!({"kind":0,"title":"Расширения","first":true}))
                .chain((0..12).map(|i|serde_json::json!({"kind":2,"title":"Маршрут","glyph":"BUS",
                       "action":i+1,"value":0}))).collect::<Vec<_>>()
        });
        let (sheet, window) = open(380, 330, &model.to_string());
        let mut pixels = vec![Pixel::default(); 380 * 330];
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 380);
        });
        assert_eq!(sheet.component.get_scroll_y(), -106.);
        assert_eq!(sheet.action(), (32767 << 16) | 106);
        click(&window, 115., 110.);
        assert_eq!(sheet.action(), (3 << 16) | 106);
        sheet.hide();
    }

    #[test]
    fn layer_title_and_switch_dispatch_different_actions() {
        let model = r#"{"title":"Слои карты","layers":true,"backAction":1,"headerAction":2,"headerTitle":"Настройки","rows":[
            {"kind":0,"title":"Расширения","first":true},
            {"kind":2,"title":"Маршруты Петербурга","glyph":"ROUTE","action":3,"alternate":4,"value":0},
            {"kind":2,"title":"Транспорт сейчас","glyph":"CITYBUS","action":5,"alternate":6,"value":0},
            {"kind":2,"title":"Метро Петербурга","glyph":"METRO","action":7,"alternate":8,"value":0}
        ]}"#;
        let (sheet, window) = open(380, 400, model);
        let mut pixels = vec![Pixel::default(); 380 * 400];
        assert!(window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 380);
        }));
        assert_eq!(
            pixels[0].alpha, 0,
            "rounded sheet needs a transparent corner"
        );
        click(&window, 115., 110.);
        assert_eq!(sheet.action(), 3 << 16);
        click(&window, 340., 110.);
        assert_eq!(sheet.action(), (4 << 16) | 1);
        click(&window, 300., 39.);
        assert_eq!(sheet.action(), 2 << 16);
        click(&window, 344., 39.);
        assert_eq!(sheet.action(), 1 << 16);
        let next = model.replace(r#""value":0"#, r#""value":1"#);
        sheet.update(&next, false, 1.);
        assert_eq!(sheet.rows.row_data(1).unwrap().value, 1);
        click(&window, 340., 110.);
        assert_eq!(sheet.action(), 4 << 16);
        sheet.hide();
    }

    #[test]
    fn selected_distance_and_value_rows_are_actionable_across_their_width() {
        let model = r#"{"title":"Дальность показа","page":true,"backAction":1,"rows":[
            {"kind":10,"title":"Метро","detail":"750 м","action":2,"first":true,"last":true},
            {"kind":9,"title":"Авто","action":3,"value":1,"first":true},
            {"kind":9,"title":"250 м","action":4,"last":true}
        ]}"#;
        let (sheet, window) = open(320, 500, model);
        let mut pixels = vec![Pixel::default(); 320 * 500];
        window.draw_if_needed(|renderer| { renderer.render(&mut pixels, 320); });
        // Both a trailing value and a selected row's trailing check invoke
        // the row itself. No small sub-target is required.
        click(&window, 280., 105.);
        assert_eq!(sheet.action(), 2 << 16);
        click(&window, 280., 160.);
        assert_eq!(sheet.action(), 3 << 16);
        click(&window, 50., 218.);
        assert_eq!(sheet.action(), 4 << 16);
        sheet.hide();
    }

    #[test]
    fn long_layer_copy_reflows_on_narrow_screen() {
        let compact = r#"{"title":"Слои карты","layers":true,"scroll":900,"rows":[
            {"kind":2,"title":"Транспорт","detail":"Трамваи","glyph":"CITYBUS","action":1,"alternate":2},
            {"kind":2,"title":"Метро","glyph":"METRO","action":3,"alternate":4}
        ]}"#;
        let expanded = compact.replace(
            "Трамваи",
            "Трамваи и автобусы по выбранным линиям, движение которых доступно через городской портал",
        );
        let final_scroll = |model: &str| {
            let (sheet, window) = open(264, 185, model);
            sheet.update(model, false, 1.22);
            let mut pixels = vec![Pixel::default(); 264 * 185];
            window.draw_if_needed(|renderer| { renderer.render(&mut pixels, 264); });
            let offset = -sheet.component.get_scroll_y();
            sheet.hide();
            offset
        };
        let short = final_scroll(compact);
        let long = final_scroll(&expanded);
        assert!(long > short + 20., "short={short} long={long}");
    }

    #[test]
    fn slider_tap_and_horizontal_drag_dispatch_but_cancel_does_not() {
        let model = r#"{"title":"Здания","page":true,"rows":[
            {"kind":8,"action":2,"value":65,"minimum":10,"maximum":100}
        ]}"#;
        let (sheet, window) = open(380, 650, model);
        let mut pixels = vec![Pixel::default(); 380 * 650];
        window.draw_if_needed(|renderer| { renderer.render(&mut pixels, 380); });

        click(&window, 164., 105.);
        let middle = sheet.action();
        assert_eq!(middle >> 16, 2);
        assert!((53..=57).contains(&(middle & 0xffff)), "middle={middle}");

        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed { position: LogicalPosition::new(120.,105.), button });
        window.dispatch_event(WindowEvent::PointerMoved { position: LogicalPosition::new(240.,105.) });
        let drag = sheet.action();
        assert_eq!(drag >> 16, 2);
        assert!((78..=82).contains(&(drag & 0xffff)), "drag={drag}");
        window.dispatch_event(WindowEvent::PointerReleased { position: LogicalPosition::new(240.,105.), button });
        let _ = sheet.action();

        window.dispatch_event(WindowEvent::PointerPressed { position: LogicalPosition::new(180.,105.), button });
        window.dispatch_event(WindowEvent::PointerReleased { position: LogicalPosition::new(-10.,-10.), button });
        window.dispatch_event(WindowEvent::PointerExited);
        assert_eq!(sheet.action(),0);
        sheet.hide();
    }

    #[test]
    fn formatted_slider_keeps_integer_commands_and_stationary_rail() {
        let mut model = serde_json::json!({
            "title":"Ветер","page":true,"rows":[
                {"kind":8,"action":2,"value":270,"minimum":0,"maximum":360,
                 "formattedRange":true,"detail":"270°"}
            ]
        });
        let (sheet, window) = open(320, 490, &model.to_string());
        sheet.update(&model.to_string(), false, 1.23);
        let mut pixels = vec![Pixel::default(); 320 * 490];
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 320);
        });

        let old = pixels.clone();
        model["rows"][0]["detail"] = "12,5 м/с".into();
        sheet.update(&model.to_string(), false, 1.23);
        window.request_redraw();
        window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 320);
        });
        let changed_right = (85..130)
            .flat_map(|y| (200..310).map(move |x| y * 320 + x))
            .any(|i| {
                let a = pixels[i];
                let b = old[i];
                (a.red, a.green, a.blue, a.alpha) != (b.red, b.green, b.blue, b.alpha)
            });
        assert!(
            changed_right,
            "Formatted value must reach the visible label"
        );

        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed {
            position: LogicalPosition::new(60., 105.),
            button,
        });
        window.dispatch_event(WindowEvent::PointerMoved {
            position: LogicalPosition::new(145., 105.),
        });
        let first = sheet.action();
        assert_eq!(first >> 16, 2);
        let degrees = first & 0xffff;
        assert!((150..360).contains(&degrees));
        model["rows"][0]["value"] = degrees.into();
        model["rows"][0]["detail"] = "337°".into();
        sheet.update(&model.to_string(), false, 1.23);
        window.dispatch_event(WindowEvent::PointerMoved {
            position: LogicalPosition::new(145., 105.),
        });
        let after_label = sheet.action();
        assert!(after_label == 0 || after_label == first);
        window.dispatch_event(WindowEvent::PointerReleased {
            position: LogicalPosition::new(145., 105.),
            button,
        });
        let release = sheet.action();
        assert!(release == 0 || release == first);

        window.dispatch_event(WindowEvent::PointerPressed {
            position: LogicalPosition::new(100., 105.),
            button,
        });
        window.dispatch_event(WindowEvent::PointerReleased {
            position: LogicalPosition::new(-10., -10.),
            button,
        });
        window.dispatch_event(WindowEvent::PointerExited);
        assert_eq!(sheet.action(), 0);
        sheet.hide();
    }

    #[test]
    fn a_vertical_scroll_starting_in_slider_does_not_change_its_value() {
        let model = serde_json::json!({
            "title":"Здания","page":true,
            "rows":std::iter::once(serde_json::json!({"kind":8,"action":1,"value":65,"minimum":10,"maximum":100}))
                .chain((0..9).map(|i| serde_json::json!({"kind":3,"title":"Показывать слой","alternate":i+2})))
                .collect::<Vec<_>>()
        });
        let (sheet, window) = open(380, 230, &model.to_string());
        let mut pixels = vec![Pixel::default(); 380 * 230];
        window.draw_if_needed(|renderer| { renderer.render(&mut pixels, 380); });
        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed { position: LogicalPosition::new(180.,105.), button });
        window.dispatch_event(WindowEvent::PointerMoved { position: LogicalPosition::new(181.,83.) });
        assert_ne!(sheet.action() >> 16, 1);
        window.dispatch_event(WindowEvent::PointerReleased { position: LogicalPosition::new(181.,71.), button });
        assert_ne!(sheet.action() >> 16, 1);
        sheet.hide();
    }


    #[test]
    fn inline_action_and_empty_status_row_do_not_open_another_page() {
        let model = r#"{"title":"Солнце и тени","page":true,"rows":[
            {"kind":5,"title":""},
            {"kind":11,"title":"Обновить расчёт","glyph":"REFRESH","action":2}
        ]}"#;
        let (sheet, window)=open(360,400,model);
        let mut pixels=vec![Pixel::default();360*400];
        window.draw_if_needed(|renderer| { renderer.render(&mut pixels,360); });
        click(&window,180.,105.);
        assert_eq!(sheet.action(),2<<16);
        let next=model.replace("\"title\":\"\"","\"title\":\"Рассчитываю тени…\"");
        sheet.update(&next,false,1.);
        window.draw_if_needed(|renderer| {renderer.render(&mut pixels,360);});
        click(&window,180.,144.);
        assert_eq!(sheet.action(),2<<16);
        sheet.hide();
    }

}
