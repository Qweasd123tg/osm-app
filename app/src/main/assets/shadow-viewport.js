(function (root) {
  "use strict";
  const zoomMessage = "Приблизьте карту для расчёта теней";
  const metersPerDegree = Math.PI * 6378137 / 180;
  function valid(bounds) {
    if (!Array.isArray(bounds) || bounds.length !== 2 || !bounds.every(p => Array.isArray(p) && p.length === 2 && p.every(Number.isFinite))) return false;
    const [[west, south], [east, north]] = bounds;
    if (west < -180 || east > 180 || south < -85 || north > 85 || west >= east || south >= north) return false;
    const nearestEquator = south <= 0 && north >= 0 ? 0 : Math.min(Math.abs(south), Math.abs(north));
    const height = (north - south) * metersPerDegree;
    const width = (east - west) * metersPerDegree * Math.cos(nearestEquator * Math.PI / 180);
    // Keep these in sync with SceneRequest.validate in the native engine.
    return width <= 6000 && height <= 6000 && width * height <= 12_000_000;
  }
  function plan(bounds, { padding = true } = {}) {
    if (!valid(bounds)) throw new Error(zoomMessage);
    if (!padding) return bounds.map(point => [...point]);
    const [[west, south], [east, north]] = bounds;
    // Try a smaller margin near the work limit so a short pan can still reuse the scene.
    for (const margin of [100, 50, 25]) {
      const dy = margin / metersPerDegree;
      const dx = dy / Math.cos((north + south) * Math.PI / 360);
      const padded = [[Math.floor(west / dx) * dx - dx, Math.floor(south / dy) * dy - dy],
        [Math.ceil(east / dx) * dx + dx, Math.ceil(north / dy) * dy + dy]];
      if (valid(padded)) return padded;
    }
    return bounds.map(point => [...point]);
  }
  function contains(outer, inner) {
    return outer && inner && outer[0][0] <= inner[0][0] && outer[0][1] <= inner[0][1]
      && outer[1][0] >= inner[1][0] && outer[1][1] >= inner[1][1];
  }
  root.SloiShadowViewport = Object.freeze({ plan, contains });
})(typeof window !== "undefined" ? window : globalThis);
