(function (root) {
  "use strict";

  const SOURCE_ID = "openmaptiles";
  const ONLINE_URL = "https://tiles.openfreemap.org/planet";
  const OFFLINE_TILEJSON = /^https:\/\/appassets\.androidplatform\.net\/(?:basemap\/p-|city-map\/v1-)[a-f0-9]{32}\/tilejson\.json$/;
  const RETRY_DELAYS = [2000, 6000, 15000];
  const WARNING_DELAY = 1200;
  const UNAVAILABLE = "Подложка недоступна";

  function isBasemapUrl(value) {
    if (typeof value !== "string") return false;
    try {
      const url = new URL(value);
      return url.origin === "https://tiles.openfreemap.org"
        && /^\/planet(?:\/[^/]+\/\d+\/\d+\/\d+\.pbf)?\/?$/.test(url.pathname);
    } catch (_) { return false; }
  }

  function isTransient(error) {
    if (!error || error.name === "AbortError") return false;
    if (Number.isFinite(error.status)) {
      return [0, 408, 425, 429].includes(error.status) || (error.status >= 500 && error.status < 600);
    }
    // Fetch failures from a tile worker may arrive as a generic Error.
    return /failed to fetch|fetch failed|network\s*error|network request failed|load failed|net::ERR_|request (?:failed|timed out)|timeout/i.test(error.message || "");
  }

  function install({ map, document = root.document, window = root, onStatusChange = () => {}, onMetadataFailure = () => false }) {
    let source = null, timer = null, attempts = 0, failed = false;
    let sourceUrl = "", metadataFailed = false, warningTimer = null, status = "";
    let moving = map.isMoving?.() === true, disposed = false, retrying = false;
    const isOnline = () => window.navigator?.onLine !== false;
    let wasOnline = isOnline();
    const viewportKey = () => JSON.stringify(map.getBounds().toArray());
    let viewport = viewportKey();

    function cancel() {
      if (timer !== null) window.clearTimeout(timer);
      timer = null;
    }

    function reset() {
      cancel();
      attempts = 0;
      failed = false;
    }

    function cancelWarning() {
      if (warningTimer !== null) window.clearTimeout(warningTimer);
      warningTimer = null;
    }

    function setStatus(next) {
      if (status === next) return;
      status = next;
      onStatusChange(status);
    }

    function syncSource() {
      if (disposed) return null;
      const current = map.getSource(SOURCE_ID);
      const url = current?.serialize()?.url || "";
      const known = typeof current?.setUrl === "function" && (url === ONLINE_URL || OFFLINE_TILEJSON.test(url));
      if ((known ? current : null) !== source || (known ? url : "") !== sourceUrl) {
        reset();
        cancelWarning();
        source = known ? current : null;
        sourceUrl = known ? url : "";
        metadataFailed = false;
        setStatus("");
      }
      return source;
    }

    const sourceCache = () => map.style?.sourceCaches?.[SOURCE_ID];
    const activeTiles = () => Object.values(sourceCache()?._tiles || {});

    function recovered() {
      if (!failed || !source || source.loaded?.() === false || !map.isSourceLoaded(SOURCE_ID)) return false;
      // 4.7.1 treats errored tiles as finished. Read the active cache to
      // distinguish a fully loaded viewport from one with missing tiles.
      const tiles = activeTiles();
      return tiles.length > 0 && tiles.every(tile => tile.state === "loaded");
    }

    function hasNoUsableBasemap() {
      // Renderable IDs include loaded parent tiles used as fallback, and exclude
      // tiles held only for fading. One failed request need not blank the map.
      return Boolean(source) && !sourceCache()?.getRenderableIds()?.length;
    }

    function visibleTilesFailed() {
      const tiles = activeTiles();
      // Tiles returning HTTP 404 need not emit an error in MapLibre 4.7.1.
      return metadataFailed || (tiles.length > 0 && tiles.every(tile => tile.state === "errored"));
    }

    function updateWarning() {
      if (!hasNoUsableBasemap()) {
        cancelWarning();
        setStatus("");
        return;
      }
      if (sourceUrl === ONLINE_URL && !isOnline()) {
        cancelWarning();
        setStatus("Нет сети");
        return;
      }
      if (status === "Нет сети") setStatus("");
      if (document.hidden || moving || !visibleTilesFailed()) { cancelWarning(); return; }
      if (status === UNAVAILABLE || warningTimer !== null) return;
      warningTimer = window.setTimeout(() => {
        warningTimer = null;
        if (syncSource() && !moving && !document.hidden && hasNoUsableBasemap() && visibleTilesFailed()) {
          setStatus(sourceUrl === ONLINE_URL && !isOnline() ? "Нет сети" : UNAVAILABLE);
        }
      }, WARNING_DELAY);
    }

    function schedule() {
      const current = syncSource();
      if (!current || sourceUrl !== ONLINE_URL || !failed || timer !== null || attempts >= RETRY_DELAYS.length
        || moving || document.hidden || !isOnline() || !hasNoUsableBasemap()) return;
      timer = window.setTimeout(() => {
        timer = null;
        if (disposed || syncSource() !== current || sourceUrl !== ONLINE_URL || moving || document.hidden || !isOnline() || !hasNoUsableBasemap()) return;
        if (recovered()) { reset(); return; }
        attempts++;
        // setUrl reloads metadata, then resets failed tiles in the source cache.
        // The map style, overlays, and camera stay in place.
        retrying = true;
        try { current.setUrl(ONLINE_URL); }
        finally { retrying = false; }
      }, RETRY_DELAYS[attempts]);
    }

    function onError(event) {
      if (!syncSource() || !event.error || event.error.name === "AbortError" || event.tile?.aborted
        || (event.sourceId && event.sourceId !== SOURCE_ID)) return;
      const url = event.error?.url;
      if (url) {
        if (sourceUrl === ONLINE_URL ? !isBasemapUrl(url)
          : typeof url !== "string" || !url.startsWith(sourceUrl.slice(0, -"tilejson.json".length))) return;
      } else if (event.sourceId !== SOURCE_ID) return;
      if (!event.tile) {
        metadataFailed = true;
        // During setUrl MapLibre can retain the last offline tile even after
        // the new TileJSON fails. It cannot supply future online viewports.
        if (sourceUrl === ONLINE_URL && onMetadataFailure()) return;
      }
      updateWarning();
      if (sourceUrl === ONLINE_URL && isTransient(event.error)) {
        failed = true;
        schedule();
      }
    }

    function onSourceLoading(event) {
      if (event.sourceId !== SOURCE_ID || !syncSource()) return;
      // An external source reload supersedes the pending attempt. The event
      // raised synchronously by this helper must preserve its retry budget.
      if (!event.tile) {
        metadataFailed = false;
        if (!retrying) reset();
      }
      updateWarning();
    }

    function onSourceData(event) {
      if (event.sourceId !== SOURCE_ID || !syncSource()) return;
      // A full metadata reload discards good tile data too. Keep a usable
      // partial map rather than replacing it while retrying missing tiles.
      if (!hasNoUsableBasemap()) cancel();
      if (recovered()) reset();
      updateWarning();
    }

    function onIdle() {
      if (syncSource() && recovered()) reset();
      updateWarning();
    }

    function onMoveStart() { moving = true; cancel(); cancelWarning(); }
    function onMoveEnd() {
      moving = false;
      const next = viewportKey();
      if (next !== viewport) { viewport = next; attempts = 0; }
      if (syncSource() && recovered()) reset();
      updateWarning();
      schedule();
    }

    function onConnectivity() {
      const online = isOnline();
      if (online && !wasOnline) attempts = 0;
      wasOnline = online;
      if (!online || document.hidden) cancel();
      else if (syncSource() && recovered()) reset();
      else schedule();
      updateWarning();
    }

    function dispose() {
      if (disposed) return;
      disposed = true;
      cancel();
      cancelWarning();
      for (const [event, callback] of Object.entries(listeners)) map.off(event, callback);
      document.removeEventListener("visibilitychange", onConnectivity);
      window.removeEventListener("offline", onConnectivity);
      window.removeEventListener("online", onConnectivity);
    }

    const listeners = { error: onError, sourcedataloading: onSourceLoading, sourcedata: onSourceData,
      idle: onIdle, movestart: onMoveStart, moveend: onMoveEnd, remove: dispose };
    for (const [event, callback] of Object.entries(listeners)) map.on(event, callback);
    document.addEventListener("visibilitychange", onConnectivity);
    window.addEventListener("offline", onConnectivity);
    window.addEventListener("online", onConnectivity);
    syncSource();
    updateWarning();
    return dispose;
  }

  root.SloiBasemapRecovery = Object.freeze({ install });
})(typeof window !== "undefined" ? window : globalThis);
