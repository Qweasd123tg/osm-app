use super::places::bookmark_ink;
use super::scene::Panel;
use serde_json::Value;
use slint::{Color, ComponentHandle, ModelRc, SharedString, VecModel};
use std::{cell::Cell, rc::Rc};

use super::ui::{BookmarkEditor, ColorSwatch};

fn text(value: &Value, key: &str) -> SharedString {
    value[key].as_str().unwrap_or_default().into()
}
fn number(value: &Value, key: &str) -> i32 {
    value[key]
        .as_i64()
        .and_then(|n| i32::try_from(n).ok())
        .unwrap_or_default()
}
fn flag(value: &Value, key: &str) -> bool {
    value[key].as_bool().unwrap_or_default()
}
fn argb(value: &Value, key: &str) -> Color {
    Color::from_argb_encoded(number(value, key) as u32)
}
fn metric(value: &Value, key: &str, fallback: i32) -> i32 {
    value[key].as_i64().map(|n| n.clamp(16, 480) as i32).unwrap_or(fallback)
}

struct EditorPanel {
    view: BookmarkEditor,
    action: Rc<Cell<i32>>,
}
impl Panel for EditorPanel {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(model) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let v = &self.view;
        v.set_dark(dark);
        v.set_font_scale(font_scale);
        v.set_category_mode(flag(&model, "categoryMode"));
        v.set_footer_only(flag(&model, "footerOnly"));
        v.set_hide_footer(flag(&model, "hideFooter"));
        v.set_journey(flag(&model, "journey"));
        v.set_name_visible(flag(&model, "nameVisible"));
        v.set_name_focused(flag(&model, "nameFocused"));
        v.set_custom_focused(flag(&model, "customFocused"));
        v.set_group_focused(flag(&model, "groupFocused"));
        v.set_existing(flag(&model, "existing"));
        v.set_deleting(flag(&model, "deleting"));
        v.set_expanded(flag(&model, "expanded"));
        v.set_new_category(flag(&model, "newCategory"));
        v.set_category_editable(flag(&model, "categoryEditable"));
        v.set_pinned(flag(&model, "pinned"));
        v.set_role(number(&model, "role").clamp(0, 2));
        v.set_icon_index(number(&model, "icon"));
        v.set_color_index(number(&model, "color"));
        v.set_columns(number(&model, "columns").clamp(1, 12));
        v.set_text_count(number(&model, "textCount").clamp(0, 4));
        v.set_label_height(metric(&model, "labelHeight", 20));
        v.set_field_height(metric(&model, "fieldHeight", 46));
        v.set_control_height(metric(&model, "controlHeight", 44));
        v.set_pin_height(metric(&model, "pinHeight", 44));
        v.set_style_height(metric(&model, "styleHeight", 54));
        v.set_note_height(metric(&model, "noteHeight", 38));
        v.set_error_height(metric(&model, "errorHeight", 38));
        v.set_footer_height(metric(&model, "footerHeight", 44));
        v.set_category_label(text(&model, "categoryLabel"));
        v.set_preview_icon(text(&model, "previewIcon"));
        v.set_preview_text(text(&model, "previewText"));
        let preview_color = argb(&model, "previewColor");
        v.set_preview_color(preview_color);
        v.set_preview_ink(bookmark_ink(preview_color));
        v.set_category_color(argb(&model, "categoryColor"));
        v.set_note(text(&model, "note"));
        v.set_error(text(&model, "error"));
        v.set_error_field(number(&model, "errorField").clamp(0, 2));
        v.set_save_title(text(&model, "saveTitle"));
        let icons = model["icons"]
            .as_array()
            .map(|rows| {
                rows.iter()
                    .take(18)
                    .map(|v| SharedString::from(v.as_str().unwrap_or_default()))
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        let colors = model["palette"]
            .as_array()
            .map(|rows| {
                rows.iter()
                    .take(8)
                    .map(|v| {
                        let fill=Color::from_argb_encoded(v.as_i64().unwrap_or_default() as u32);
                        ColorSwatch { fill, ink: bookmark_ink(fill) }
                    })
                    .collect::<Vec<_>>()
            })
            .unwrap_or_default();
        v.set_icons(ModelRc::new(VecModel::from(icons)));
        v.set_palette(ModelRc::new(VecModel::from(colors)));
    }
    fn action(&self) -> i32 {
        self.action.take()
    }
    fn reduce_motion(&self, reduced: bool) {
        self.view.global::<super::ui::Material>().set_reduced(reduced);
    }

    fn hide(&self) {
        let _ = self.view.hide();
    }
}
pub(super) fn create() -> Option<Box<dyn Panel>> {
    let view = BookmarkEditor::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    view.on_chosen(move |value| signal.set(value));
    view.show().ok()?;
    Some(Box::new(EditorPanel { view, action }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        LogicalPosition, MinimalSoftwareWindow, PhysicalSize, Pixel, PointerEventButton,
        RepaintBufferType, WindowEvent, ALLOCATED,
    };

    fn click(window: &MinimalSoftwareWindow, x: f32, y: f32) {
        let position = LogicalPosition::new(x, y);
        let button = PointerEventButton::Left;
        window.dispatch_event(WindowEvent::PointerPressed { position, button });
        window.dispatch_event(WindowEvent::PointerReleased { position, button });
    }

    #[test]
    fn expanded_editor_uses_native_scene_actions_for_icons_colors_and_form() {
        crate::platform(RepaintBufferType::NewBuffer).unwrap();
        let panel = create().unwrap();
        let window = ALLOCATED.take().unwrap();
        window.set_size(PhysicalSize::new(360, 800));
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        let model = serde_json::json!({
            "categoryMode":false,"journey":false,"nameVisible":true,"expanded":true,
            "role":0,"columns":7,"existing":false,"color":0,"icon":0,"previewColor":-16776961,
            "categoryColor":-16776961,"previewText":"Дом","previewIcon":"HOME","textCount":3,
            "icons":["","HOME","WORK","BOOKMARK","STAR","PIN","RESTAURANT","CAFE","CART",
                "SCHOOL","PARK","HOSPITAL","SOCCER","TRAIN","BUS","BIKE","HOTEL","GAS"],
            "palette":[-65536,-16776961,-256,-65536,-16776961,-256,-65536,-16776961],
            "categoryLabel":"Без категории","saveTitle":"Сохранить",
        });
        panel.update(&model.to_string(), false, 1.);
        let mut pixels = vec![Pixel::default(); 360 * 800];
        assert!(window.draw_if_needed(|renderer| {
            renderer.render(&mut pixels, 360);
        }));
        click(&window, 180., 24.);
        assert_eq!(panel.action(), 11);
        click(&window, 100., 179.);
        assert_eq!(panel.action(), 5);
        click(&window, 338., 179.);
        assert_eq!(panel.action(), 6);
        click(&window, 25., 228.);
        assert_eq!(panel.action(), 3);
        click(&window, 120., 283.);
        assert_eq!(panel.action(), 4);
        click(&window, 82., 335.);
        assert_eq!(panel.action(), 101);
        click(&window, 100., 578.);
        assert_eq!(panel.action(), 200);
        click(&window, 138., 624.);
        assert_eq!(panel.action(), 202);
        click(&window, 180., 740.);
        assert_eq!(panel.action(), 1);
        panel.hide();
    }

    #[test]
    fn inline_category_and_destructive_footer_are_reachable_with_larger_text() {
        crate::platform(RepaintBufferType::NewBuffer).unwrap();
        let panel=create().unwrap();
        let window=ALLOCATED.take().unwrap();
        window.set_size(PhysicalSize::new(360, 800));
        window.dispatch_event(WindowEvent::ScaleFactorChanged { scale_factor: 1. });
        let mut model=serde_json::json!({
            "categoryMode":false,"journey":false,"nameVisible":true,"newCategory":true,
            "role":0,"existing":true,
            "labelHeight":28,"fieldHeight":56,"controlHeight":48,"pinHeight":60,
            "styleHeight":64,"footerHeight":50
        });
        panel.update(&model.to_string(),false,1.5);
        let mut pixels=vec![Pixel::default(); 360*800];
        assert!(window.draw_if_needed(|renderer| { renderer.render(&mut pixels,360); }));
        click(&window, 288., 210.);
        assert_eq!(panel.action(),13);
        click(&window,338.,210.);
        assert_eq!(panel.action(),7);
        click(&window,28.,270.);
        assert_eq!(panel.action(),3);
        model["errorField"]=serde_json::json!(2);
        model["errorHeight"]=serde_json::json!(40);
        model["error"]=serde_json::json!("Это название уже занято");
        panel.update(&model.to_string(),false,1.5);
        assert!(window.draw_if_needed(|renderer| { renderer.render(&mut pixels,360); }));
        click(&window,288.,210.);
        assert_eq!(panel.action(),13);
        click(&window,28.,310.);
        assert_eq!(panel.action(),3);
        panel.update(&serde_json::json!({
            "footerOnly":true,"footerHeight":50,"existing":true,"deleting":true
        }).to_string(),false,1.5);
        window.set_size(PhysicalSize::new(360,58));
        let mut pixels=vec![Pixel::default(); 360*58];
        assert!(window.draw_if_needed(|renderer| { renderer.render(&mut pixels,360); }));
        click(&window,75.,30.);
        assert_eq!(panel.action(),9);
        click(&window,270.,30.);
        assert_eq!(panel.action(),2);
        panel.hide();
    }
}
