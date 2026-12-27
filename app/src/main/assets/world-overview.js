(function (root) {
  "use strict";
  // A local land outline keeps a first launch legible while the vector source
  // is still connecting. Never show these simplified coastlines at street scale.
  function install(map, getTheme, locationButton) {
    let ready = false, visible = false, theme;
    const water = "overview-water", land = "overview-land";
    const source = "world-outline";
    function setTheme() {
      const dark = getTheme() === "dark";
      if (theme === dark || !ready) return;
      theme = dark;
      map.setPaintProperty(water, "background-color", dark ? "#143850" : "#b9d7e8");
      map.setPaintProperty(land, "fill-color", dark ? "#242f38" : "#eef0ed");
      map.setPaintProperty(land, "fill-outline-color", dark ? "#394b57" : "#d6dfdf");
    }
    function update(event) {
      if (event?.sourceId && event.sourceId !== "openmaptiles") return;
      const far = map.getZoom() < 8;
      locationButton.classList.toggle("is-overview", far);
      // MapLibre 4.7 counts visible parent tiles as renderable. One such tile
      // is enough to give the real map priority over the temporary outline.
      const show = far && !root.SloiBasemap.hasRenderableTile(map.style?.sourceCaches?.openmaptiles);
      if (show === visible) { if (show) setTheme(); return; }
      visible = show;
      if (!ready) {
        if (!visible) return;
        map.addSource(source, { type: "geojson", maxzoom: 5, tolerance: .65,
          data: new URL("vendor/world-land.geojson", root.location.href).href });
        map.addLayer({ id: water, type: "background", maxzoom: 8 }, "ground-shadows");
        map.addLayer({ id: land, type: "fill", source, maxzoom: 8 }, "ground-shadows");
        ready = true;
        setTheme();
      } else {
        for (const id of [water, land]) map.setLayoutProperty(id, "visibility", show ? "visible" : "none");
        if (show) setTheme();
      }
    }
    map.on("sourcedata", update);
    map.on("moveend", update);
    map.on("idle", update);
    map.once("remove", () => {
      map.off("sourcedata", update);
      map.off("moveend", update);
      map.off("idle", update);
    });
    update();
    return setTheme;
  }
  root.SloiWorldOverview = Object.freeze({ install });
})(window);
