// Build the prototype's offline style assets from the shipping WebView style.
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const assets = new URL("../app/src/main/assets/", import.meta.url);
const themes = ["light", "dark"];

const context = vm.createContext({
  window: { location: { href: "https://appassets.androidplatform.net/assets/index.html" } },
  URL,
});
for (const filename of ["building-info.js", "basemap.js", "layer-settings.js"]) {
  vm.runInContext(readFileSync(new URL(filename, assets), "utf8"), context, { filename });
}
const { SloiBasemap, SloiLayerSettings } = context.window;

export function nativeMapStyle(theme) {
  if (!themes.includes(theme)) throw new Error("Unknown theme: " + theme);

  const style = SloiBasemap.createStyle(theme);
  style.sprite = "asset://vendor/ofm-sprite";
  const { buildings, buildingOpacity: opacity } = SloiLayerSettings.normalizeState({ basemap: theme });

  // Native loads a theme-specific style. Retain the same paint, layout,
  // layer IDs, min/max zooms, filters and source as the corresponding web theme.
  const layers = style.layers.filter(layer => layer.metadata["sloi:basemap-theme"] === theme);
  const footprint = layers.find(layer => layer.id === `base-${theme}:building`);
  footprint.paint["fill-opacity"] = ["interpolate", ["linear"], ["zoom"], 13, opacity * .24, 15, opacity];

  // Mirror the layer ordering applied by initializeMapLayers() in app.js.
  // Numbers are above the extrusions but below the relocated place, street
  // and water labels. Other base symbols remain in their original ordering.
  const numberLayer = layers.find(layer => layer.id === `base-${theme}:housenumber`);
  const aboveVolumes = layer => /^base-(light|dark):(highway[-_]name|label_|water_name)/.test(layer.id);
  const relocated = layers.filter(aboveVolumes);
  const belowVolumes = layers.filter(layer => layer !== numberLayer && !aboveVolumes(layer));
  const meters = field => ["max", 0, ["min", 850, ["to-number", ["get", field], 0]]];
  const volumes = {
    id: "basemap-volumes",
    type: "fill-extrusion",
    source: "openmaptiles",
    "source-layer": "building",
    minzoom: 11,
    filter: ["all", [">", ["to-number", ["get", "render_height"], 0], 0], ["!=", ["get", "hide_3d"], true]],
    layout: { visibility: buildings ? "visible" : "none" },
    paint: {
      "fill-extrusion-color": SloiBasemap.buildingPalette(theme, opacity).roof,
      "fill-extrusion-height": meters("render_height"),
      "fill-extrusion-base": meters("render_min_height"),
      // The prototype starts in 2D. Its camera controller sets opacity
      // using the same 200–250 m scale band and default .65 opacity as app.js.
      "fill-extrusion-opacity": 0,
      "fill-extrusion-opacity-transition": { duration: 0, delay: 0 },
      "fill-extrusion-vertical-gradient": false,
    },
  };

  style.layers = [...belowVolumes, volumes, numberLayer, ...relocated];
  // Objects from vm have different prototypes. Return ordinary JSON data.
  return JSON.parse(JSON.stringify(style));
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  if (process.argv.length !== 3) throw new Error("Usage: node tools/prepare_native_map_style.mjs OUTPUT_DIRECTORY");
  const output = resolve(process.argv[2]);
  mkdirSync(output, { recursive: true });
  for (const theme of themes) {
    const style = nativeMapStyle(theme);
    const destination = resolve(output, theme + ".json");
    writeFileSync(destination, JSON.stringify(style) + "\n");
    console.log(`${theme}: ${style.layers.length} layers → ${destination}`);
  }
}
