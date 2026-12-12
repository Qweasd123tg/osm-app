(function (root) {
  "use strict";

  // The installed city has its own local MVT endpoint. Draw only its base
  // geography while the detailed source is loading. No network fallback,
  // symbols, extra building requests or camera changes are needed here.
  const SOURCE = "city-street-preview";
  const MAIN = "openmaptiles";
  const lines = { "line-cap": "round", "line-join": "round" };
  const roadWidth = (major, minor) => ["match", ["get", "class"],
    ["motorway", "trunk", "primary", "secondary", "tertiary"], major, minor];
  const land = { type: "fill", paint: { "fill-antialias": false } };
  const layers = [
    { ...land, from: "landcover", color: "park" },
    { ...land, from: "landuse", color: "park" },
    { ...land, from: "water", color: "water" },
    { type: "line", from: "waterway", color: "water", layout: lines, paint: {
      "line-width": ["interpolate", ["linear"], ["zoom"], 9, 1, 16, 4] } },
    { type: "line", from: "transportation", color: "road", layout: lines, paint: {
      "line-width": ["interpolate", ["exponential", 1.3], ["zoom"],
        8, .65, 11, 1.6, 12, roadWidth(2.6, .55), 14, roadWidth(4.1, 1.1),
        16, roadWidth(7.6, 3.1), 19, roadWidth(18, 10)] } },
  ].map(layer => ({ ...layer, id: SOURCE + ":" + layer.from }));

  function palette(theme) {
    const dark = theme === "dark";
    return { water: dark ? "#143850" : "#b4d8ed", park: dark ? "#20362e" : "#d8ead7",
      road: ["match", ["get", "class"], ["minor", "service", "track", "path"],
        dark ? "#363e4d" : "#fafbfd", dark ? "#454a60" : "#fbfaf7"] };
  }

  // Once there is first coverage, keep one low-detail level ready for a
  // fast pan across several z13 boundaries. One z10 tile covers about 20km
  // at 60°N. The native overview endpoint returns just the arterial network.
  const OVERVIEW = "city-street-overview";
  function install(map, initialTheme) {
    let theme = initialTheme, revision = null, detailed = false, disposed = false;
    let visible = false, coarse = false, warming = false;
    function missing(id) {
      // isSourceLoaded alone is also true when some tiles failed.
      const cache = map.style?.sourceCaches?.[id];
      const tiles = Object.values(cache?._tiles || {});
      return !tiles.length || tiles.some(tile => !tile.aborted && !tile.hasData()
        && !cache.hasRenderableParent(tile.tileID));
    }
    function update(event) {
      if (!revision || (event?.sourceId && event.sourceId !== MAIN && event.sourceId !== SOURCE)) return;
      const gaps = missing(MAIN);
      const showDetail = detailed && gaps;
      if (showDetail !== visible) {
        visible = showDetail;
        // Constant opacity keeps ready buckets. Toggling layout visibility
        // while moving would evict them just before they are needed.
        for (const { id, type } of layers) map.setPaintProperty(id, type + "-opacity", visible ? 1 : 0);
      }
      const showCoarse = gaps && (!detailed || missing(SOURCE));
      if (showCoarse !== coarse) {
        coarse = showCoarse;
        map.setPaintProperty(OVERVIEW, "line-opacity", coarse ? 1 : 0);
      }
      if (!warming && (!showCoarse || event?.tile?.hasData() || event?.type === "idle")) {
        // Give the initial detailed tiles priority over the much wider view.
        warming = true;
        map.setLayoutProperty(OVERVIEW, "visibility", "visible");
      }
    }
    function clearDetail() {
      detailed = false;
      for (const { id } of layers) if (map.getLayer(id)) map.removeLayer(id);
      if (map.getSource(SOURCE)) map.removeSource(SOURCE);
      visible = false;
    }
    function clear() {
      if (!revision) return;
      revision = null;
      clearDetail();
      map.removeLayer(OVERVIEW);
      map.removeSource(OVERVIEW);
      warming = coarse = false;
    }
    function setRecord(record, online = true) {
      if (disposed) return;
      const next = record?.tileJsonUrl || null;
      if (next === revision && (!next || online === detailed)) return;
      if (revision !== next) clear();
      if (!record) return;
      const anchor = map.getLayersOrder().find(id => id.startsWith("base-") && map.getLayer(id).type !== "background");
      const colors = palette(theme);
      function source(id, path, minzoom, maxzoom) {
        const url = next.replace(/tilejson\.json$/, path + "/{z}/{x}/{y}.pbf");
        map.addSource(id, { type: "vector", tiles: [url], minzoom, maxzoom,
          bounds: record.bounds.flat(), attribution: "© OpenStreetMap contributors · BBBike" });
        // No labels to reflow. Keep the same geometry when overscaling.
        map.getSource(id).reparseOverscaled = false;
      }
      if (!revision) {
        source(OVERVIEW, "overview", 10, 10);
        map.addLayer({ id: OVERVIEW, type: "line", source: OVERVIEW, "source-layer": "transportation",
          layout: { ...lines, visibility: "none" }, minzoom: 10, paint: {
            "line-color": colors.road, "line-opacity": 0, "line-opacity-transition": { duration: 0, delay: 0 },
            "line-width": ["interpolate", ["exponential", 1.3], ["zoom"], 10, .9, 14, 3.6, 17, 8],
          } }, anchor);
      }
      if (online) {
        // Residential roads are present by z13, paths and labels aren't needed.
        source(SOURCE, "tiles", 8, 13);
        for (const { id, from, type, color, layout, paint } of layers) {
          map.addLayer({ id, type, source: SOURCE, "source-layer": from, minzoom: 8,
            layout: { ...layout }, paint: { ...paint, [type + "-color"]: colors[color], [type + "-opacity"]: 1,
              [type + "-opacity-transition"]: { duration: 0, delay: 0 } } }, anchor);
        }
        detailed = visible = true;
      } else if (detailed) clearDetail();
      revision = next;
      update();
    }
    function setTheme(next) {
      if (theme === next || disposed) return;
      theme = next;
      if (!revision) return;
      const colors = palette(theme);
      map.setPaintProperty(OVERVIEW, "line-color", colors.road);
      if (detailed) for (const { id, color, type } of layers) map.setPaintProperty(id, type + "-color", colors[color]);
    }
    const events = ["sourcedataloading", "sourcedata", "error", "moveend", "idle"];
    for (const event of events) map.on(event, update);
    map.once("remove", () => {
      disposed = true;
      for (const event of events) map.off(event, update);
    });
    return { setRecord, setTheme };
  }
  root.SloiStreetPreview = Object.freeze({ install });
})(window);
