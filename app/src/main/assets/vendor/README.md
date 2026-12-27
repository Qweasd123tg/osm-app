# Vendored MapLibre and OpenFreeMap assets

This directory contains the browser build of MapLibre GL JS 4.7.1:

- `maplibre-gl.js`
- `maplibre-gl.css`
- `maplibre-gl.LICENSE.txt`

The files are vendored so the Android WebView can start without downloading its
map engine from a CDN. They were downloaded from the published
`maplibre-gl@4.7.1` npm package via unpkg.

The engine bundle carries version-locked patches.

When a moving vehicle badge bucket reloads, a symbol layer marked with metadata
`sloi:place-on-reload: true` requests the engine's normal full collision
placement in that frame. This lets the engine apply its reload `skipFade`
before drawing the new bucket. Street labels retain their ordinary 180 ms
placement fade; moving badges retain collision handling and do not disappear
between geometry updates. Other layers use the upstream scheduling unchanged.

The motion browser regression measures body and badge pixels over many source
updates. Dense physical-device performance remains a separate check.

For `openmaptiles` and `city-street-preview`, `SourceCache._updateRetainedTiles` can reuse a loaded
parent from the inactive tile cache while a child is loading. Upstream checks
active parents at that stage but skips cached ones. The extra branch requires
a cache hit, so `_addTile` takes the cached tile without a network request.
Normal retention releases the parent when detailed tiles cover the view.
`tools/test_basemap_parent_browser.py` checks the rendered features before and
after the child arrives, the exact XYZ request counts and an unmodified control
source. Areas never loaded at any zoom still require data.

Vector sources accept TileJSON metadata and completion events only from the
current request. Earlier cancellations cannot clear a newer controller or
overwrite the active tile URLs. Bounds from the previous TileJSON are cleared
when the replacement has no bounds. Explicit source options still take
precedence through the upstream metadata merge.

For `openmaptiles`, a missing tile (HTTP 404) retains its errored state so the
cache can search for a parent and the city preview can cover the gap. A source
data event after that search lets the map reach idle and report an unavailable
viewport. An empty but successful vector tile still counts as valid coverage.
`tools/test_tile_metadata_browser.py` exercises delayed and canceled requests,
bounds, removal, and the distinction between a missing tile and an empty tile.

Run `node tools/patch_maplibre_placement.mjs` on the original 4.7.1 npm bundle
or a complete prefix of the existing patches. Run
`node tools/patch_maplibre_placement.mjs --check` to verify all changes
without writing. The script reverses the changes in memory, checks the upstream
SHA-256, and requires exactly one match for each replacement. The original
license is unchanged. The patched bundle has SHA-256
`6836d7505d3aa6a87043f23edc8fb277e43119ec5f12be3dd09af4eca4a09268`.

The application gesture adapter in
`../map-gestures.js` uses the exported `TwoFingersTouchRotateHandler` for
incremental rotation and its screen direction. A small subclass changes only
the activation distance from 25 to 4 CSS pixels along the touch circle; 4.7.1
has no public rotation-threshold option. Axis selection and the restrictions
on two-finger panning and three-finger input remain application policy. See the
[versioned handler source](https://github.com/maplibre/maplibre-gl-js/blob/v4.7.1/src/ui/handler/two_fingers_touch.ts#L168-L221).

The current basemap uses OpenFreeMap vector tiles. Positron and Dark styles are
embedded in `../basemap.js`, sharing one `openmaptiles` source with TileJSON at
`https://tiles.openfreemap.org/planet`. Style layers are namespaced by theme;
switching themes does not replace the map or custom overlays. Labels prefer
Russian names and business POI layers are omitted.

Sprite files `ofm-sprite.json`, `ofm-sprite.png` and their `@2x` variants are
vendored locally. Remote vector tiles and glyphs outside the bundled subsets
use OpenFreeMap over HTTPS. No registration or API key is required. See the
[Quick Start](https://openfreemap.org/quick_start/) and
[Terms of Service](https://openfreemap.org/tos/).

The APK includes 18 MapLibre glyph blocks from **Noto Sans 2.008** (Regular,
Bold and Italic), covering selected Latin, Cyrillic, punctuation and symbols such as №.
Keep [the source notice](map-fonts/NOTICE.txt) and [SIL OFL 1.1](map-fonts/OFL.txt)
with the files. Run `node tools/prepare_map_fonts.mjs --check` from the
repository root to verify the bundled files offline. Omit `--check` to rebuild.

`world-land.geojson` is derived from [Natural Earth Land, 1:110m](https://www.naturalearthdata.com/downloads/110m-physical-vectors/110m-land/)
([public domain](https://www.naturalearthdata.com/about/terms-of-use/)).
Rebuild with `uv run tools/prepare_world_land.py`. The simplified outline
appears below zoom 8 when no basemap tiles are available.

`neva.gpb` contains the [Neva water polygon](https://www.openstreetmap.org/relation/2599821)
clipped to the Petersburg extract, © OpenStreetMap contributors, [ODbL 1.0](https://www.openstreetmap.org/copyright).
The river extends outside the extract and some exports omit its entire
multipolygon. We check for water at three points in the main channel before
adding this geometry to the street index. See [the script](../../../../../tools/prepare_neva.py)
for the Overpass query and reproducible conversion.

The app downloads one visible area per request and stores up to 32 named
areas independently. Each download includes zoom levels 0–14 and metadata.
The app limits each download to 3,000 tiles and 50,000,000 bytes and sends
requests sequentially with its own User-Agent.

When online, the app prefers a saved area whose tiles cover the viewport
at the current zoom. Offline, it can display the available portion of one
area at its edge. Adjacent downloads are not stitched together. Saved z14
building tiles also support local shadow calculations. The separate BBBike
GeoPackage provides addresses, places, building geometry, a fallback street
map and a local walking and cycling graph within the city extract. See
[`docs/OFFLINE-CITIES.md`](../../../../../docs/OFFLINE-CITIES.md).

The previous CARTO endpoint returned HTTP 200 with an `API KEY REQUIRED` image;
the intermediate OSM Standard raster implementation has also been replaced.
A successful HTTP status alone does not prove that a response is a usable map
tile. The OSM Standard tile policy is not the policy of the current provider.

Source URLs and retrieval date are recorded in `ofm-sprite.NOTICE.md`. Retain
`ofm-styles.LICENSE.txt`, `ofm-positron.LICENSE.txt` and
`ofm-dark-matter.LICENSE.txt` with these adapted assets. Runtime attribution
identifies OpenFreeMap, OpenMapTiles and OpenStreetMap contributors.
