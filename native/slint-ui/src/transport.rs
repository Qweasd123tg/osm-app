use super::*;
use serde_json::Value;
use slint::{Color, ModelRc, VecModel};

use super::ui::{TransitChip, TransitEntry, TransitPanel};

struct Transit {
    panel: TransitPanel,
    action: Rc<Cell<i32>>,
}

fn rows(data: &Value, chip_width: Option<f32>, font_scale: f32) -> (ModelRc<TransitEntry>, f32) {
    let chip_height = (24. * font_scale).max(28.);
    let chip_start = 12. + 22. * font_scale;
    let mut start = 0.;
    let values = data
        .as_array()
        .into_iter()
        .flatten()
        .map(|row| {
            let label = row["label"].as_str().unwrap_or_default();
            let mut extent = 46. + label.chars().count() as f32 * 9. * font_scale;
            let mut chips = Vec::new();
            if let Some(width) = chip_width {
                let mut x = 0.;
                let mut y = 0.;
                for raw in row["chips"].as_array().into_iter().flatten() {
                    let label = raw["label"].as_str().unwrap_or_default();
                    let size = (37. + label.chars().count() as f32 * 9. * font_scale).min(width);
                    if x > 0. && x + size > width {
                        x = 0.;
                        y += chip_height + 6.;
                    }
                    chips.push(TransitChip {
                        label: label.into(),
                        mark: raw["mark"].as_str().unwrap_or_default().into(),
                        tint: Color::from_argb_encoded(raw["tint"].as_i64().unwrap_or(0) as u32),
                        x,
                        y,
                        width: size,
                    });
                    x += size + 6.;
                }
                extent = if chips.is_empty() {
                    (chip_start + 10.).max(48.)
                } else {
                    chip_start + chip_height + 10. + y
                };
            }
            let item = TransitEntry {
                label: label.into(),
                detail: row["detail"].as_str().unwrap_or_default().into(),
                number: row["number"].as_str().unwrap_or_default().into(),
                mark: row["mark"].as_str().unwrap_or_default().into(),
                number_ink: Color::from_argb_encoded(row["numberInk"].as_i64().unwrap_or(-1) as u32),
                command: row["command"].as_i64().unwrap_or(0) as i32,
                tint: Color::from_argb_encoded(row["tint"].as_i64().unwrap_or_default() as u32),
                selected: row["selected"].as_bool().unwrap_or(false),
                start,
                extent,
                chips: ModelRc::new(VecModel::from(chips)),
            };
            start += extent + if chip_width.is_some() { 4. } else { 6. };
            item
        })
        .collect::<Vec<_>>();
    (ModelRc::new(VecModel::from(values)), start)
}

impl scene::Panel for Transit {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let panel = &self.panel;
        panel.set_dark(dark);
        panel.set_font_scale(font_scale);
        panel.set_live(data["live"] == true);
        panel.set_all(data["all"] == true);
        panel.set_watching(data["watching"] == true);
        panel.set_loading(data["loading"] == true);
        panel.set_route_name(data["route"].as_str().unwrap_or_default().into());
        let (recent, width) = rows(&data["recent"], None, font_scale);
        panel.set_recent_length(width);
        panel.set_recent(recent);
        panel.set_lines(rows(&data["lines"], None, font_scale).0);
        let width = data["width"].as_f64().unwrap_or(380.) as f32;
        let padding = if width < 340. { 20. } else { 28. };
        let chip_width = if data["metro"] == true {
            None
        } else {
            Some((width - padding - 20.).max(60.))
        };
        let (items, height) = rows(&data["items"], chip_width, font_scale);
        panel.set_entries(items);
        panel.set_preset_length(height);
        panel.set_metro(data["metro"] == true);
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
pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let panel = TransitPanel::new().ok()?;
    let action = Rc::new(Cell::new(0));
    let signal = action.clone();
    panel.on_chosen(move |v| signal.set(v));
    panel.show().ok()?;
    Some(Box::new(Transit { panel, action }))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use slint::Model;

    #[test]
    fn enlarged_preset_chips_wrap_without_overlap_and_rows_keep_touch_height() {
        let data = json!([
            {"label": "Набор", "selected": true, "chips": [
                {"label": "123А", "mark": "CITYBUS", "tint": -16777216_i64},
                {"label": "123Б", "mark": "TRAM", "tint": -1_i64},
                {"label": "123В", "mark": "TROLLEY", "tint": -16777216_i64}
            ]},
            {"label": "Пустой набор"}
        ]);
        let scale = 1.2;
        let (rows, length) = rows(&data, Some(148.), scale);
        let preset = rows.row_data(0).unwrap();
        let next = rows.row_data(1).unwrap();
        assert_eq!(preset.chips.row_count(), 3);
        let chip_height = (24_f32 * scale).max(28.);
        for i in 0..preset.chips.row_count() {
            let chip = preset.chips.row_data(i).unwrap();
            assert!(chip.x + chip.width <= 148. + f32::EPSILON);
            assert!(preset.extent >= 12. + 22. * scale + chip.y + chip_height + 9.);
            if i > 0 {
                let before = preset.chips.row_data(i - 1).unwrap();
                assert!(chip.y >= before.y + chip_height);
            }
        }
        assert!(next.start >= preset.extent + 4.);
        assert!(next.extent >= 48.);
        assert!(length >= next.start + next.extent);
    }
}
