import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const assets = path.join(root, "app", "src", "main", "assets");
const extensions = path.join(root, "extensions");
const htmlPath = path.join(assets, "index.html");
const dataPath = path.join(root, "tools", "fixtures", "map-data.js");
const activityPath = path.join(root, "app", "src", "main", "java", "app", "sloi", "map", "MainActivity.java");
const cityPackStorePath = path.join(root, "app", "src", "main", "java", "app", "sloi", "map", "CityPackStore.java");
const manifestPath = path.join(root, "app", "src", "main", "AndroidManifest.xml");
const html = fs.readFileSync(htmlPath, "utf8");
const appSource = fs.readFileSync(path.join(assets, "app.js"), "utf8");
const webSource = html + "\n" + appSource;
if (fs.existsSync(path.join(assets, "map-data.js")) || /loadDemoScene|SLOI_MAP_DATA|load-demo|map-data\.js/.test(webSource)) {
  throw new Error("The test district must stay out of the app");
}
const dataSource = fs.readFileSync(dataPath, "utf8");
const activitySource = fs.readFileSync(activityPath, "utf8");
const cityPackStoreSource = fs.readFileSync(cityPackStorePath, "utf8");
const manifestSource = fs.readFileSync(manifestPath, "utf8");

const context = { window: {} };
vm.createContext(context);
new vm.Script(dataSource, { filename: "map-data.js" }).runInContext(context);

const data = context.window.SLOI_MAP_DATA;
if (!data || data.buildings?.type !== "FeatureCollection") {
  throw new Error("Map data does not contain a building FeatureCollection");
}
if (data.buildings.features.length < 100) {
  throw new Error("Map data contains too few buildings");
}
if (!Array.isArray(data.shadeFrames) || data.shadeFrames.length < 24) {
  throw new Error("Map data does not contain a full-day timeline");
}
if (!data.shadeFrames.some((frame) => frame.geometry)) {
  throw new Error("All shadow frames are empty");
}

for (const source of html.matchAll(/<script(?![^>]*\bsrc=)[^>]*>([\s\S]*?)<\/script>/gi)) {
  if (source[1].trim()) {
    new vm.Script(source[1], { filename: "index.html:inline" });
  }
}

const ids = [...html.matchAll(/\bid="([^"]+)"/g)].map((match) => match[1]);
const duplicates = ids.filter((id, index) => ids.indexOf(id) !== index);
if (duplicates.length) {
  throw new Error(`Duplicate HTML ids: ${[...new Set(duplicates)].join(", ")}`);
}

for (const relative of [
  "vendor/maplibre-gl.css",
  "vendor/maplibre-gl.js",
  "map-camera.js",
  "map-resolution.js",
  "map-gestures.js",
  "map-selection.js",
  "sheet-motion.js",
  "world-overview.js",
  "vendor/world-land.geojson",
  "vendor/neva.gpb",
  "route-cache.js",
  "saved-places.js",
  "route-symbols.js",
  "ui-icons.js",
  "places-ui.js",
  "journey-bookmarks.js",
  "bookmark-layer.js",
  "bookmark-layer.css",
  "bookmark-style.js",
  "bookmark-style.css",
  "places.css",
  "search-history.js",
  "transit-search.js",
  "data-extension.js",
  "catalog/spb-drinking-water.sloi.json",
  "shadow-viewport.js",
  "building-info.js",
  "basemap.js",
  "basemap-recovery.js",
  "street-preview.js",
  "offline-basemap.js",
  "search-controller.js",
  "place-names.js",
  "geojson-motion.js",
  "module-host.js",
  "extension-loader.js",
  "extension-storage.js",
  "transport-symbols.js",
  "vehicle-markers.js",
  "stop-spurs.js",
  "transit-catalog.js",
  "transit-pack-ui.js",
  "modules/bundled.js",
  "modules/live-transport.js",
  "modules/metro.js",
  "modules/metro-spb.json",
  "stop-names.js",
  "stop-index.wasm",
  "modules/bus-stops-spb.json",
  "transport-presets.js",
  "transport-ui.js",
  "vehicle-watch.js",
  "transport.css",
  "modules/native-shadows.js",
  "local-routing.js",
  "offline-transit.js",
  "offline-metro.js",
  "road-cues.js",
  "route-progress.js",
  "transit-groups.js",
  "journey-store.js",
  "journey-cache.js",
  "modules/routing.js",
  "route-navigator.js",
  "routing-ui.js",
  "animated-disclosure.js",
  "layer-settings.js",
  "layer-distances.js",
  "layer-runtime.js",
  "layer-library.js",
  "app.js",
  "app.css",
]) {
  if (!fs.existsSync(path.join(assets, relative))) {
    throw new Error(`Missing asset: ${relative}`);
  }
  if (relative.endsWith(".js")) {
    new vm.Script(fs.readFileSync(path.join(assets, relative), "utf8"), { filename: relative });
    if (relative !== "route-cache.js" && !html.includes(`src="${relative}"`)) {
      throw new Error(`Required runtime script is not loaded by index.html: ${relative}`);
    }
  }
}

const optionalAssets = {
  wind: ["wind.js", "wind.css", "wind-field.js", "wind-forecast.js", "wind-render.js", "wind-overlay.js"],
  skate: ["skate.js", "skate.css"],
};
const coreEntries = new Set(fs.readdirSync(assets, { recursive: true }).map((entry) => path.basename(entry)));
for (const [extension, requiredFiles] of Object.entries(optionalAssets)) {
  const directory = path.join(extensions, extension, "src", "main", "assets");
  for (const file of requiredFiles) {
    const source = fs.readFileSync(path.join(directory, file), "utf8");
    if (!source.trim()) {
      throw new Error(`Empty ${extension} extension asset: ${file}`);
    }
    if (file.endsWith(".js")) {
      new vm.Script(source, { filename: `extensions/${extension}/${file}` });
    }
    if (coreEntries.has(file)) {
      throw new Error(`Optional ${extension} asset present in the main app: ${file}`);
    }
  }
}

for (const marker of [
  'id="place-form"',
  'id="my-location"',
  "AndroidHost",
  "на устройстве",
  'androidHost("requestScene")',
  "window.AndroidHost.searchPlaces(JSON.stringify(",
  "window.SloiSearch.create(",
  "function loadViewportScene(",
  "displayBounds,",
  'id="offline-basemap"',
  'id="city-pack-list"',
  'androidHost("listCityPacks")',
  'androidHost("downloadCityPack")',
  'androidHost("cancelCityPack")',
  'androidHost("deleteCityPack")',
  "onCityPackProgress",
  "onCityPackChanged",
]) {
  if (!webSource.includes(marker)) {
    throw new Error(`Missing on-device map contract marker: ${marker}`);
  }
}

for (const marker of [
  'androidHost("requestViewportBuildings").requestViewportBuildings',
  'androidHost("cancelViewportBuildings").cancelViewportBuildings',
  "onViewportTileReady(requestId, tileId, url)",
  "onViewportTileError(requestId, tileId, code, message)",
  "onViewportBatchComplete(requestId)",
  "onViewportInvalidated()",
  "function desiredViewportTiles(bounds, packBounds, z)",
  "function parseViewportTileId(tileId)",
  "function viewportTileCenterDistance(tile, center)",
  "const viewportMaxTiles = 96",
  "function viewportInsertBeforeLayer()",
  "const after = viewportLayers().at(-1)?.extrusion || sceneLayers.extrusion",
  "const source = map.getSource(ids.source);",
  "restrictBuildingTiles(source, bounds)",
  "function hasViewportBuildings(bounds)",
  "if (!viewport.loaded.has(viewportTileId(z, canonicalTileX(x, z), y))) return false;",
  "if (!entry.layers || !boundsIntersect(entry.bounds, bounds)) continue;",
  "if (!entry.settled) return false;",
  "if (entry.ready) found = true;",
  "finishViewportTile(expectedTile.id)",
  "filter((tile) => !viewport.loaded.has(tile.id))",
  "const priority = (left, right) => Number(boundsIntersect(right.bounds, bounds)) - Number(boundsIntersect(left.bounds, bounds))",
  ".sort(priority)",
  "viewportTileCenterDistance(left, center) - viewportTileCenterDistance(right, center)",
  "const before = viewportInsertBeforeLayer();",
  "}, before);",
  "revision: typeof record.revision === \"string\" && record.revision ? record.revision : null",
  "Приблизьте карту для 3D-зданий",
  "function readViewportJson(url, controller)",
  "viewport.reads.get(expectedTile.id) !== controller",
  'readLocalJson(url, "/viewport/", "viewport-тайлу",',
  'map.on("moveend", () => { if (!mapTouchActive) finishCameraChange(); })',
  "elements.dataStatus.textContent = sceneDataStatus",
]) {
  if (!webSource.includes(marker)) {
    throw new Error(`Missing viewport streaming contract marker: ${marker}`);
  }
}

if (!/zoom:\s*Math\.min\(map\.getMaxZoom\(\),\s*Math\.max\(14\.5,\s*camera\.zoom\)\)/.test(webSource)) {
  throw new Error("3D fitRegion no longer preserves the minimum building zoom");
}

if (!/if \(active\) return;\s*if \(touchMoved\) \{\s*touchMoved = false;\s*finishCameraChange\(\);\s*\}/.test(webSource)
  || !webSource.includes("stopNames?.settle();")) {
  throw new Error("A completed touch pair must settle the camera and stop names once");
}

if (!/responsePack\.revision !== viewport\.packRevision/.test(webSource)
  || !/viewport\.desired\.has\(expectedTile\.id\)/.test(webSource)) {
  throw new Error("Viewport tile responses are not guarded by revision and desired-set checks");
}

for (const obsolete of [
  'id="api-base"',
  "function apiBase(",
  "/v1/scenes",
  "/v1/jobs/",
  "/v1/places",
  "Адрес сервера движка",
]) {
  if (webSource.includes(obsolete)) {
    throw new Error(`Obsolete backend map contract marker: ${obsolete}`);
  }
}

if (!activitySource.includes("WebViewAssetLoader")
  || !activitySource.includes("https://appassets.androidplatform.net")
  || !activitySource.includes("OnDeviceSceneEngine")
  || !activitySource.includes('new AndroidBridge()')
  || activitySource.includes("setAllowUniversalAccessFromFileURLs(true)")) {
  throw new Error("Android runtime is missing the secure on-device scene bridge");
}

for (const marker of [
  "CityPackStore",
  "void listCityPacks()",
  "void downloadCityPack(String id)",
  "void cancelCityPack(String id)",
  "void deleteCityPack(String id)",
  "onCityPackProgress",
  "onCityPackChanged",
]) {
  if (!activitySource.includes(marker)) {
    throw new Error(`Android bridge is missing city-pack marker: ${marker}`);
  }
}

for (const marker of [
  "SanktPetersburg.osm.geopackage.zip",
  "KNOWN_DOWNLOAD_BYTES = 97_586_660L",
  "KNOWN_INSTALLED_BYTES = 439_130_016L",
  "sloi_city_rtree",
  "SQLiteDatabase",
]) {
  if (!cityPackStoreSource.includes(marker)) {
    throw new Error(`City-pack store is missing required marker: ${marker}`);
  }
}

if (!manifestSource.includes("android.permission.ACCESS_COARSE_LOCATION")
  || !manifestSource.includes("android.permission.ACCESS_FINE_LOCATION")) {
  throw new Error("Android manifest is missing the precise/approximate location choice");
}

console.log(
  `Assets OK: ${ids.length} unique ids. Separate test fixture: ` +
    `${data.buildings.features.length} buildings, ${data.shadeFrames.length} shadow frames`,
);
