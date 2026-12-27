use serde_json::Value;
use std::cell::RefCell;
use std::collections::{HashMap, HashSet};

const MAX_BYTES: usize = 512 * 1024;
pub(crate) const MAX_STOPS: usize = 8_000;
const MAX_VISIBLE: usize = 512;
const MIN_ZOOM: f64 = 15.5;
const CELL_SCALE: f64 = 100.0;

const EMPTY: &[u8] = br#"{"type":"FeatureCollection","features":[]}"#;
const COLLECTION_START: &[u8] = br#"{"type":"FeatureCollection","features":["#;
const INVALID_CATALOG: &str = "Данные остановок повреждены";
const OVERSIZE_CATALOG: &str = "Данные остановок слишком большие";

const GRID_WIDTH: usize = 301;
const GRID_HEIGHT: usize = 201;
const GRID_SIZE: usize = GRID_WIDTH * GRID_HEIGHT;

#[derive(Clone, Copy)]
struct Point {
    lon: f64,
    lat: f64,
    caption_group: usize,
}

/// Immutable city catalogue. Stop order, name formatting and platform grouping
/// match the JavaScript stop-names layer.
pub struct StopIndex {
    spatial: SpatialIndex,
    features: Vec<Vec<u8>>,
}

thread_local! {
    static NATIVE_SCRATCH: RefCell<Selection> = RefCell::new(Selection::new(0));
}

/// Both the GeoJSON and WASM adapters select indices with this spatial index.
/// A dense grid of cell offsets avoids hash lookups and per-cell allocations.
pub(crate) struct SpatialIndex {
    points: Vec<Point>,
    offsets: Vec<u32>,
    indices: Vec<u32>,
    occupied_cells: usize,
}

pub(crate) struct Selection {
    candidates: Vec<u32>,
    output: Selected,
}

/// The grouping lists link only the currently selected features. Clear the
/// touched heads after each query instead of clearing the entire catalogue.
struct Selected {
    indices: Vec<u32>,
    heads: Vec<u16>,
    links: [u16; MAX_VISIBLE],
}

impl StopIndex {
    pub fn from_bytes(bytes: &[u8]) -> Result<Self, &'static str> {
        if bytes.len() > MAX_BYTES {
            return Err(OVERSIZE_CATALOG);
        }
        // TextDecoder in the browser consumes the optional UTF-8 BOM.
        let bytes = bytes.strip_prefix(&[0xef, 0xbb, 0xbf]).unwrap_or(bytes);
        let catalogue: Value = serde_json::from_slice(bytes).map_err(|_| INVALID_CATALOG)?;
        if catalogue["version"].as_f64() != Some(1.0)
            || catalogue["license"].as_str() != Some("ODbL-1.0")
        {
            return Err(INVALID_CATALOG);
        }
        let rows = catalogue["stops"].as_array().ok_or(INVALID_CATALOG)?;
        if rows.len() > MAX_STOPS {
            return Err(INVALID_CATALOG);
        }

        let mut points = Vec::with_capacity(rows.len());
        let mut features = Vec::with_capacity(rows.len());
        let mut seen_ids = HashSet::with_capacity(rows.len());
        let mut caption_groups = HashMap::new();
        for row in rows {
            let row = row.as_array().ok_or(INVALID_CATALOG)?;
            let [id, name, lon, lat] = row.as_slice() else {
                return Err(INVALID_CATALOG);
            };
            let id = id.as_str().ok_or(INVALID_CATALOG)?;
            let name = name.as_str().ok_or(INVALID_CATALOG)?;
            let lon = lon.as_f64().ok_or(INVALID_CATALOG)?;
            let lat = lat.as_f64().ok_or(INVALID_CATALOG)?;
            if id.is_empty()
                || id.len() > 20
                || !id.bytes().all(|b| b.is_ascii_digit())
                || !seen_ids.insert(id)
                || name.trim_matches(js_whitespace).is_empty()
                || name.encode_utf16().count() > 240
                || name.chars().any(|c| c <= '\u{1f}')
                || !(29.0..=32.0).contains(&lon)
                || !(59.0..=61.0).contains(&lat)
            {
                return Err(INVALID_CATALOG);
            }
            let label = caption(name);
            let next_group = caption_groups.len();
            let caption_group = *caption_groups
                .entry(label.to_lowercase())
                .or_insert(next_group);

            // Escape strings once. Every viewport can reuse these exact features
            // without allocating new coordinate arrays and property objects.
            let name_json = serde_json::to_string(name).map_err(|_| INVALID_CATALOG)?;
            let label_json = serde_json::to_string(&label).map_err(|_| INVALID_CATALOG)?;
            let feature = format!(
                r#"{{"type":"Feature","id":"osm-{id}","properties":{{"kind":"bus_stop","name":{name_json},"label":{label_json}}},"geometry":{{"type":"Point","coordinates":[{lon},{lat}]}}}}"#
            ).into_bytes();
            points.push(Point {
                lon,
                lat,
                caption_group,
            });
            features.push(feature);
        }
        Ok(Self {
            spatial: SpatialIndex::new(points),
            features,
        })
    }

    /// Return compact UTF-8 GeoJSON for [west, south, east, north].
    pub fn query(&self, zoom: f64, bounds: [f64; 4]) -> Vec<u8> {
        NATIVE_SCRATCH.with(|scratch| {
            let mut scratch = scratch.borrow_mut();
            self.collection(self.spatial.select(zoom, bounds, &mut scratch))
        })
    }

    fn collection(&self, indices: &[u32]) -> Vec<u8> {
        if indices.is_empty() {
            return EMPTY.to_vec();
        }
        let mut output = COLLECTION_START.to_vec();
        for (position, &index) in indices.iter().enumerate() {
            if position > 0 {
                output.push(b',');
            }
            output.extend_from_slice(&self.features[index as usize]);
        }
        output.extend_from_slice(b"]}");
        output
    }
}

impl Selection {
    pub(crate) fn new(count: usize) -> Self {
        Self {
            candidates: Vec::with_capacity(count),
            output: Selected {
                indices: Vec::with_capacity(MAX_VISIBLE),
                heads: vec![0; count],
                links: [0; MAX_VISIBLE],
            },
        }
    }

    pub(crate) fn indices(&self) -> &[u32] {
        &self.output.indices
    }
}

impl SpatialIndex {
    #[cfg(any(target_arch = "wasm32", test))]
    pub(crate) fn from_numbers(values: &[f64]) -> Option<Self> {
        if values.len() % 3 != 0 || values.is_empty() || values.len() / 3 > MAX_STOPS {
            return None;
        }
        let count = values.len() / 3;
        let mut points = Vec::with_capacity(count);
        for row in values.chunks_exact(3) {
            let (lon, lat, group) = (row[0], row[1], row[2]);
            if !(29.0..=32.0).contains(&lon)
                || !(59.0..=61.0).contains(&lat)
                || !(0.0..count as f64).contains(&group)
                || group.fract() != 0.0
            {
                return None;
            }
            points.push(Point {
                lon,
                lat,
                caption_group: group as usize,
            });
        }
        Some(Self::new(points))
    }

    fn new(points: Vec<Point>) -> Self {
        let mut offsets = vec![0u32; GRID_SIZE + 1];
        for point in &points {
            offsets[grid_index(cell_coord(point.lon), cell_coord(point.lat)) + 1] += 1;
        }
        let mut occupied_cells = 0;
        for i in 1..offsets.len() {
            occupied_cells += usize::from(offsets[i] > 0);
            offsets[i] += offsets[i - 1];
        }
        let mut cursors = offsets[..GRID_SIZE].to_vec();
        let mut indices = vec![0; points.len()];
        for (i, point) in points.iter().enumerate() {
            let cursor = &mut cursors[grid_index(cell_coord(point.lon), cell_coord(point.lat))];
            indices[*cursor as usize] = i as u32;
            *cursor += 1;
        }
        Self {
            points,
            offsets,
            indices,
            occupied_cells,
        }
    }

    pub(crate) fn select<'a>(
        &self,
        zoom: f64,
        bounds: [f64; 4],
        scratch: &'a mut Selection,
    ) -> &'a [u32] {
        scratch.output.indices.clear();
        let [west, south, east, north] = bounds;
        if !zoom.is_finite()
            || zoom < MIN_ZOOM
            || !bounds.iter().all(|x| x.is_finite())
            || west > east
            || south > north
            || east < 29.0
            || west > 32.0
            || north < 59.0
            || south > 61.0
        {
            return scratch.indices();
        }

        let contains = |i: u32| {
            let point = &self.points[i as usize];
            west <= point.lon && point.lon <= east && south <= point.lat && point.lat <= north
        };
        let left = cell_coord(west.max(29.0));
        let right = cell_coord(east.min(32.0));
        let bottom = cell_coord(south.max(59.0));
        let top = cell_coord(north.min(61.0));
        let cell_count = ((right - left + 1) * (top - bottom + 1)) as usize;
        let grouped = zoom < 17.0;
        let mut scan_all = cell_count >= self.occupied_cells / 4;
        if !scan_all {
            scratch.candidates.clear();
            for col in left..=right {
                for row in bottom..=top {
                    let key = grid_index(col, row);
                    let start = self.offsets[key] as usize;
                    let end = self.offsets[key + 1] as usize;
                    scratch.candidates.extend(
                        self.indices[start..end]
                            .iter()
                            .copied()
                            .filter(|&i| contains(i)),
                    );
                }
            }
            scan_all = scratch.candidates.len() > self.points.len() / 4;
        }

        // A wide rectangle is cheaper to scan in catalogue order. The
        // feature budget lets the scan stop as soon as 512 captions survive.
        if scan_all {
            self.collect(
                (0..self.points.len() as u32).filter(|&i| contains(i)),
                grouped,
                &mut scratch.output,
            );
        } else {
            // Only sort the small viewport subset to preserve catalogue order.
            scratch.candidates.sort_unstable();
            self.collect(
                scratch.candidates.iter().copied(),
                grouped,
                &mut scratch.output,
            );
        }
        scratch.indices()
    }

    fn collect(&self, candidates: impl Iterator<Item = u32>, grouped: bool, output: &mut Selected) {
        if grouped && output.heads.len() < self.points.len() {
            output.heads.resize(self.points.len(), 0);
        }
        for index in candidates {
            if grouped {
                let point = &self.points[index as usize];
                let head = &mut output.heads[point.caption_group];
                let mut previous = *head;
                let mut covered = false;
                while previous != 0 {
                    let slot = previous as usize - 1;
                    let existing = &self.points[output.indices[slot] as usize];
                    if ((existing.lon - point.lon) * 0.5).hypot(existing.lat - point.lat) < 0.0012 {
                        covered = true;
                        break;
                    }
                    previous = output.links[slot];
                }
                if covered {
                    continue;
                }
                output.links[output.indices.len()] = *head;
                *head = output.indices.len() as u16 + 1;
            }

            output.indices.push(index);
            if output.indices.len() == MAX_VISIBLE {
                break;
            }
        }

        if grouped {
            for &index in &output.indices {
                output.heads[self.points[index as usize].caption_group] = 0;
            }
        }
    }
}

fn cell_coord(value: f64) -> u32 {
    (value * CELL_SCALE).floor() as u32
}

fn grid_index(col: u32, row: u32) -> usize {
    ((col - 2900) as usize) * GRID_HEIGHT + (row - 5900) as usize
}

fn js_whitespace(c: char) -> bool {
    // ECMAScript WhiteSpace and LineTerminator (used by trim and /\s/).
    matches!(c, '\u{9}'..='\u{d}' | ' ' | '\u{a0}' | '\u{1680}' | '\u{2000}'..='\u{200a}'
        | '\u{2028}' | '\u{2029}' | '\u{202f}' | '\u{205f}' | '\u{3000}' | '\u{feff}')
}

fn cyrillic_fold(c: char) -> char {
    // The Cyrillic historical lowercase variants in Unicode simple case folding.
    match c {
        '\u{1c82}' => 'о',
        '\u{1c83}' => 'с',
        '\u{1c84}' | '\u{1c85}' => 'т',
        _ => c.to_lowercase().next().unwrap_or(c),
    }
}

fn caption(name: &str) -> String {
    // Match /^станция метро\s+[«"]?(.+?)[»"]?$/iu. The whitespace
    // is greedy, while the captured station name consumes a closing
    // quotation mark only if it has to satisfy the nonempty capture.
    let mut chars = name.char_indices();
    for expected in "станция метро".chars() {
        match chars.next() {
            Some((_, c)) if cyrillic_fold(c) == expected => {}
            _ => return name.to_owned(),
        }
    }
    let remainder = chars.as_str();
    let trimmed = remainder.trim_start_matches(js_whitespace);
    if remainder.len() == trimmed.len() {
        return name.to_owned();
    }
    let body = if trimmed.is_empty() {
        // If the name ends with whitespace, \s+ must leave one character
        // for .+? (provided the whitespace itself can match a dot).
        let index = remainder.char_indices().last().map(|(i, _)| i).unwrap_or(0);
        if index == 0 {
            return name.to_owned();
        }
        &remainder[index..]
    } else {
        trimmed
    };
    let opened = body
        .strip_prefix(['«', '"'])
        .filter(|s| !s.is_empty())
        .unwrap_or(body);
    if opened
        .chars()
        .any(|c| matches!(c, '\n' | '\r' | '\u{2028}' | '\u{2029}'))
    {
        return name.to_owned();
    }
    let text = opened
        .strip_suffix(['»', '"'])
        .filter(|s| !s.is_empty())
        .unwrap_or(opened);
    format!("м. {text}")
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const CITY: [f64; 4] = [29.0, 59.0, 32.0, 61.0];
    const REAL_CATALOGUE: &[u8] =
        include_bytes!("../../../app/src/main/assets/modules/bus-stops-spb.json");

    fn catalogue(rows: Value) -> Vec<u8> {
        json!({"version": 1, "license": "ODbL-1.0", "stops": rows})
            .to_string()
            .into_bytes()
    }

    fn result(index: &StopIndex, zoom: f64, bounds: [f64; 4]) -> Value {
        serde_json::from_slice(&index.query(zoom, bounds)).unwrap()
    }

    #[test]
    fn index_from_numbers_reuses_buffers_and_matches_platform_selection() {
        let numbers = [
            30.3200, 59.9400, 0.0, 30.3220, 59.9400, 0.0, 30.3240, 59.9400, 0.0, 30.3205, 59.9400,
            1.0,
        ];
        let index = SpatialIndex::from_numbers(&numbers).unwrap();
        let mut scratch = Selection::new(numbers.len() / 3);
        let pointer = scratch.indices().as_ptr();
        for _ in 0..4 {
            assert_eq!(index.select(16.0, CITY, &mut scratch), &[0, 2, 3]);
            assert_eq!(index.select(17.0, CITY, &mut scratch), &[0, 1, 2, 3]);
            assert_eq!(
                index.select(16.0, [30.321, 59.939, 30.325, 59.941], &mut scratch),
                &[1]
            );
            assert!(index.select(15.0, CITY, &mut scratch).is_empty());
            assert_eq!(scratch.indices().as_ptr(), pointer);
        }
        for values in [
            vec![],
            vec![30.0, 60.0],
            vec![30.0, 60.0, 0.5],
            vec![30.0, 60.0, 1.0],
            vec![30.0, 60.0, -1.0],
            vec![30.0, 60.0, f64::NAN],
            vec![30.0, f64::INFINITY, 0.0],
            vec![28.9, 60.0, 0.0],
            vec![0.0; 3 * (MAX_STOPS + 1)],
        ] {
            assert!(SpatialIndex::from_numbers(&values).is_none());
        }
    }

    #[test]
    fn validates_catalogue_and_enforces_size_limits() {
        let bytes = catalogue(json!([["001", "Точка", 29, 61], ["002", "😀", 32, 59]]));
        assert!(StopIndex::from_bytes(&bytes).is_ok());
        let mut bom_bytes = vec![0xef, 0xbb, 0xbf];
        bom_bytes.extend_from_slice(&bytes);
        assert!(StopIndex::from_bytes(&bom_bytes).is_ok());
        for row in [
            json!(["", "Точка", 30, 60]),
            json!(["1x", "Точка", 30, 60]),
            json!(["٢", "Точка", 30, 60]),
            json!([1, "Точка", 30, 60]),
            json!(["1", "\u{feff}\u{a0}", 30, 60]),
            json!(["1", "A\tB", 30, 60]),
            json!(["1", "😀".repeat(121), 30, 60]),
            json!(["1", "Точка", "30", 60]),
            json!(["1", "Точка", 30, 61.0001]),
            json!(["1", "Точка", 28.9999, 60]),
            json!(["1", "Точка", 30, 60, "лишнее"]),
        ] {
            assert!(StopIndex::from_bytes(&catalogue(json!([row]))).is_err());
        }
        assert!(
            StopIndex::from_bytes(&catalogue(json!([["1", "A", 30, 60], ["1", "B", 30, 60]])))
                .is_err()
        );
        let mut many_rows = Vec::new();
        for id in 0..MAX_STOPS + 1 {
            many_rows.push(json!([id.to_string(), "A", 30, 60]));
        }
        assert!(StopIndex::from_bytes(&catalogue(json!(many_rows))).is_err());
        assert!(matches!(
            StopIndex::from_bytes(&vec![b' '; MAX_BYTES + 1]),
            Err(OVERSIZE_CATALOG)
        ));
        assert!(
            StopIndex::from_bytes(b"{\"version\":1,\"license\":\"unknown\",\"stops\":[]}").is_err()
        );
        assert!(StopIndex::from_bytes(b"{").is_err());
    }

    #[test]
    fn caption_normalizes_metro_names_and_preserves_other_text() {
        for (name, expected) in [
            ("Станция метро «Площадь»", "м. Площадь"),
            ("СТАНЦИЯ МЕТРО\u{a0}\"Ладожская\"", "м. Ладожская"),
            (
                "станция метро «Приморская» / Наличная улица",
                "м. Приморская» / Наличная улица",
            ),
            ("станция метро «»", "м. »"),
            ("станция метро   ", "м.  "),
            ("станция метро A\u{2028}", "станция метро A\u{2028}"),
            ("станция метрополии", "станция метрополии"),
            ("остановка \"№ 1\"", "остановка \"№ 1\""),
            ("станция метр\u{1c82} A", "м. A"),
        ] {
            assert_eq!(caption(name), expected, "{name:?}");
        }
    }

    #[test]
    fn retains_geojson_schema_and_groups_only_accepted_platforms() {
        let rows = json!([
            ["1", "Станция метро «Площадь»", 30.3200, 59.9400],
            ["2", "М. ПЛОЩАДЬ", 30.3220, 59.9400],
            ["3", "м. Площадь", 30.3240, 59.9400],
            ["4", "Другая", 30.3205, 59.9400],
        ]);
        let index = StopIndex::from_bytes(&catalogue(rows)).unwrap();
        let grouped = result(&index, 16.0, CITY);
        let features = grouped["features"].as_array().unwrap();
        assert_eq!(grouped["type"], "FeatureCollection");
        assert_eq!(
            features
                .iter()
                .map(|f| f["id"].as_str().unwrap())
                .collect::<Vec<_>>(),
            ["osm-1", "osm-3", "osm-4"]
        );
        assert_eq!(
            features[0],
            json!({
                "type": "Feature", "id": "osm-1",
                "properties": {"kind": "bus_stop", "name": "Станция метро «Площадь»", "label": "м. Площадь"},
                "geometry": {"type": "Point", "coordinates": [30.32, 59.94]}
            })
        );
        assert_eq!(
            result(&index, 17.0, CITY)["features"]
                .as_array()
                .unwrap()
                .len(),
            4
        );
        let partial = result(&index, 16.0, [30.321, 59.939, 30.325, 59.941]);
        assert_eq!(partial["features"][0]["id"], "osm-2");
        assert_eq!(partial["features"].as_array().unwrap().len(), 1);
    }

    #[test]
    fn clips_inclusively_and_returns_empty_for_invalid_view() {
        let index = StopIndex::from_bytes(&catalogue(json!([
            ["1", "A", 29.0, 59.0],
            ["2", "B", 32.0, 61.0]
        ])))
        .unwrap();
        for (zoom, bounds) in [
            (14.999, CITY),
            (f64::NAN, CITY),
            (f64::INFINITY, CITY),
            (16.0, [29.0, 59.0, f64::NAN, 61.0]),
            (16.0, [32.0, 60.0, 29.0, 61.0]),
            (16.0, [100.0, 50.0, 120.0, 65.0]),
            (16.0, [29.0, 50.0, 32.0, 58.9999]),
        ] {
            assert_eq!(index.query(zoom, bounds), EMPTY);
        }
        for bounds in [[29.0, 59.0, 29.0, 59.0], [32.0, 61.0, 32.0, 61.0]] {
            assert_eq!(
                result(&index, 15.5, bounds)["features"]
                    .as_array()
                    .unwrap()
                    .len(),
                1
            );
        }
    }

    #[test]
    fn real_catalogue_preserves_snapshot_order_and_geometry_at_precise_edges() {
        let index = StopIndex::from_bytes(REAL_CATALOGUE).unwrap();
        let parsed: Value = serde_json::from_slice(REAL_CATALOGUE).unwrap();
        let rows = parsed["stops"].as_array().unwrap();
        assert_eq!(index.spatial.points.len(), 4518);
        for zoom in [15.5, 16.0, 17.0] {
            assert_eq!(
                result(&index, zoom, CITY)["features"]
                    .as_array()
                    .unwrap()
                    .len(),
                512
            );
            for row in rows.iter().step_by(271) {
                let lon = row[2].as_f64().unwrap();
                let lat = row[3].as_f64().unwrap();
                for bounds in [[lon, lat, lon, lat], [lon - 0.008, lat, lon, lat + 0.007]] {
                    let mut accepted: Vec<u32> = Vec::new();
                    for (i, point) in index.spatial.points.iter().enumerate() {
                        if !(bounds[0] <= point.lon
                            && point.lon <= bounds[2]
                            && bounds[1] <= point.lat
                            && point.lat <= bounds[3])
                        {
                            continue;
                        }
                        if zoom < 17.0
                            && accepted.iter().any(|&j| {
                                let prior = &index.spatial.points[j as usize];
                                prior.caption_group == point.caption_group
                                    && ((prior.lon - point.lon) * 0.5).hypot(prior.lat - point.lat)
                                        < 0.0012
                            })
                        {
                            continue;
                        }
                        accepted.push(i as u32);
                        if accepted.len() == MAX_VISIBLE {
                            break;
                        }
                    }
                    let expected = index.collection(&accepted);
                    assert_eq!(index.query(zoom, bounds), expected);
                    let hits = result(&index, zoom, bounds);
                    assert!(
                        hits["features"].as_array().unwrap().iter().any(|feature| {
                            feature["id"] == format!("osm-{}", row[0].as_str().unwrap())
                                && feature["geometry"]["coordinates"]
                                    .as_array()
                                    .unwrap()
                                    .iter()
                                    .zip([lon, lat])
                                    .all(|(number, coordinate)| number.as_f64() == Some(coordinate))
                        }) || zoom < 17.0
                    );
                }
            }
        }
        let broad = result(&index, 17.0, CITY);
        for (feature, row) in broad["features"].as_array().unwrap().iter().zip(rows) {
            assert_eq!(feature["id"], format!("osm-{}", row[0].as_str().unwrap()));
            assert_eq!(feature["properties"]["name"], row[1]);
        }
    }
}
