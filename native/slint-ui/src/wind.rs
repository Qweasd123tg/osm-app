use super::ui::{WindHour, WindLevel, WindPanel};
use super::*;
use serde_json::Value;
use slint::{ModelRc, VecModel};

// Arrow tip is north in the reference orientation; positive bearing rotates
// clockwise on the screen. Using a vector path avoids transforming a bitmap.
fn bearing_arrow(degrees: Option<f64>) -> String {
    let Some(degrees) = degrees.filter(|v| v.is_finite() && *v >= 0.0) else {
        return String::new();
    };
    let (sin, cos) = degrees.rem_euclid(360.0).to_radians().sin_cos();
    let xy = |x: f64, y: f64| {
        format!(
            "{:.2} {:.2}",
            50. + x * cos - y * sin,
            50. + x * sin + y * cos
        )
    };
    format!(
        "M {} L {} L {} L {} L {} L {} L {} Z",
        xy(0., -43.),
        xy(25., -9.),
        xy(8., -9.),
        xy(8., 37.),
        xy(-8., 37.),
        xy(-8., -9.),
        xy(-25., -9.)
    )
}

struct Wind {
    view: WindPanel,
    chosen: Rc<Cell<i32>>,
    hours: RefCell<Value>,
    levels: RefCell<Value>,
}

pub(super) fn create() -> Option<Box<dyn scene::Panel>> {
    let view = WindPanel::new().ok()?;
    let chosen = Rc::new(Cell::new(0));
    let signal = chosen.clone();
    view.on_chosen(move |command| signal.set(command));
    view.show().ok()?;
    Some(Box::new(Wind {
        view,
        chosen,
        hours: RefCell::new(Value::Null),
        levels: RefCell::new(Value::Null),
    }))
}

impl scene::Panel for Wind {
    fn update(&self, model: &str, dark: bool, font_scale: f32) {
        let Ok(data) = serde_json::from_str::<Value>(model) else {
            return;
        };
        let panel = &self.view;
        let value = |key: &str| data[key].as_str().unwrap_or_default().into();
        panel.set_dark(dark);
        panel.set_font_scale(font_scale);
        panel.set_chip_mode(data["chipMode"] == true);
        panel.set_expanded(data["expanded"] == true);
        panel.set_chip_text(value("chip"));
        panel.set_heading(value("title"));
        panel.set_detail(value("detail"));
        panel.set_reference(value("reference"));
        panel.set_source(value("source"));
        panel.set_band(data["band"].as_i64().unwrap_or(1).clamp(0, 2) as i32);
        panel.set_arrow(bearing_arrow(data["bearing"].as_f64()).into());
        panel.set_speed_scale(data["speedScale"] == true);
        panel.set_scale_low(value("scaleLow"));
        panel.set_scale_middle(value("scaleMiddle"));
        panel.set_scale_high(value("scaleHigh"));
        panel.set_header_size(data["header"].as_f64().unwrap_or(80.).max(72.) as f32);
        panel.set_reference_size(data["referenceHeight"].as_f64().unwrap_or(50.).max(36.) as f32);
        panel.set_profile_available(data["profileAvailable"] == true);
        panel.set_return_to_point(data["returnToPoint"] == true);
        let profile_showing = data["profileShowing"] == true
            && data["profileAvailable"] == true
            && data["returnToPoint"] != true;
        panel.set_profile_showing(profile_showing);
        panel.set_folded(profile_showing && data["folded"] == true);
        panel.set_folded_detail(value("foldedDetail"));
        let neighbor_command = |key: &str| {
            data[key]
                .as_i64()
                .filter(|command| (200..=207).contains(command))
                .unwrap_or(0) as i32
        };
        panel.set_lower_command(neighbor_command("lowerCommand"));
        panel.set_higher_command(neighbor_command("higherCommand"));
        panel.set_lower_label(data["lowerLabel"].as_str().unwrap_or("Ниже").into());
        panel.set_higher_label(data["higherLabel"].as_str().unwrap_or("Выше").into());
        panel.set_footer_height(
            data["footerHeight"]
                .as_f64()
                .unwrap_or(48.)
                .clamp(48., 112.) as f32,
        );
        panel.set_profile_title(
            data["profileTitle"]
                .as_str()
                .unwrap_or("Профиль ветра")
                .into(),
        );
        panel.set_active_level(data["activeLevel"].as_i64().unwrap_or(0).clamp(0, 7) as i32);
        panel.set_profile_prompt(value("profilePrompt"));
        panel.set_profile_prompt_height(
            data["profilePromptHeight"]
                .as_f64()
                .unwrap_or(0.)
                .clamp(0., 72.) as f32,
        );
        panel.set_profile_note(
            data["profileNote"]
                .as_str()
                .unwrap_or("Стрелки по ветру · север вверху")
                .into(),
        );
        panel.set_profile_note_height(
            data["profileNoteHeight"]
                .as_f64()
                .unwrap_or(24.)
                .clamp(18., 72.) as f32,
        );
        panel.set_profile_row_height(
            data["profileRowHeight"]
                .as_f64()
                .unwrap_or(28.)
                .clamp(24., 64.) as f32,
        );

        // Model replacement while scrolling could cancel a live touch.
        // Keep the two row models independent of one another and of updates
        // to the heading or theme.
        let mut previous_levels = self.levels.borrow_mut();
        if *previous_levels != data["levels"] {
            let levels = data["levels"]
                .as_array()
                .into_iter()
                .flatten()
                .take(8)
                .map(|level| {
                    let fraction = level["fraction"]
                        .as_f64()
                        .filter(|f| f.is_finite() && *f >= 0.)
                        .map_or(-1., |f| f.min(1.));
                    WindLevel {
                        height_label: level["height"].as_str().unwrap_or_default().into(),
                        speed: level["speed"].as_str().unwrap_or_default().into(),
                        arrow: if fraction < 0. {
                            String::new()
                        } else {
                            bearing_arrow(level["bearing"].as_f64())
                        }
                        .into(),
                        band: level["band"].as_i64().unwrap_or(1).clamp(0, 2) as i32,
                        fraction: fraction as f32,
                        reference_fraction: level["referenceFraction"]
                            .as_f64()
                            .filter(|f| f.is_finite() && *f >= 0.)
                            .map_or(-1., |f| f.min(1.))
                            as f32,
                    }
                })
                .collect::<Vec<_>>();
            panel.set_levels(ModelRc::new(VecModel::from(levels)));
            *previous_levels = data["levels"].clone();
        }

        // Only replace forecast rows when the forecast itself changes.
        let mut previous = self.hours.borrow_mut();
        if *previous == data["hours"] {
            return;
        }
        let hours = data["hours"]
            .as_array()
            .into_iter()
            .flatten()
            .take(25)
            .map(|row| WindHour {
                label: row["label"].as_str().unwrap_or_default().into(),
                speed: row["speed"].as_str().unwrap_or_default().into(),
                selected: row["selected"] == true,
            })
            .collect::<Vec<_>>();
        panel.set_hours(ModelRc::new(VecModel::from(hours)));
        *previous = data["hours"].clone();
    }

    fn action(&self) -> i32 {
        self.chosen.take()
    }

    fn reduce_motion(&self, reduced: bool) {
        self.view
            .global::<super::ui::Material>()
            .set_reduced(reduced);
    }

    fn hide(&self) {
        let _ = self.view.hide();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bearing_arrow_uses_clockwise_screen_heading_and_hides_calm() {
        assert!(bearing_arrow(None).is_empty());
        assert!(bearing_arrow(Some(-1.)).is_empty());
        assert!(bearing_arrow(Some(f64::NAN)).is_empty());
        assert!(bearing_arrow(Some(0.)).starts_with("M 50.00 7.00 "));
        assert!(bearing_arrow(Some(90.)).starts_with("M 93.00 50.00 "));
        assert!(bearing_arrow(Some(180.)).starts_with("M 50.00 93.00 "));
        assert!(bearing_arrow(Some(270.)).starts_with("M 7.00 50.00 "));
        assert_eq!(bearing_arrow(Some(360.)), bearing_arrow(Some(0.)));
    }
}
