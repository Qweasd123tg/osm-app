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
    let transientTiles = new WeakSet();
    let sourceUrl = "", metadataFailed = false, warningTimer = null, status = "";
    let moving = map.isMoving?.() === true, disposed = false, retrying = false;
    const isOnline = () => window.navigator?.onLine !== false;
    let wasOnline = isOnline();
    const viewportKey = () => JSON.stringify(map.getBounds().toArray());
    let viewport;

    function cancel() {
      if (timer !== null) window.clearTimeout(timer);
      timer = null;
    }

    function reset() {
      cancel();
      attempts = 0;
      failed = false;
      transientTiles = new WeakSet();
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
      // VectorTileSource.setUrl updates both url and the serialized options.
      // Avoid cloning those options for each healthy tile and camera event.
      if (current && current === source && current.url === sourceUrl) return source;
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

    // MapLibre 4.7.1 skips errored tiles on reload(). Removing only those
    // failed objects lets SourceCache issue fresh requests for visible gaps.
    // Never discard loaded neighbours or a parent backing the current zoom.
    function missingTiles(cache) {
      if (!failed || !cache?.transform || cache._paused || typeof cache._removeTile !== "function"
          || typeof cache.update !== "function" || source?.loaded?.() === false) return [];
      return Object.entries(cache._tiles || {}).filter(([, tile]) => transientTiles.has(tile)
        && tile.state === "errored" && !tile.aborted && !tile.holdingForFade?.());
    }

    function visibleTilesFailed() {
      // Tiles returning HTTP 404 need not emit an error in MapLibre 4.7.1.
      if (metadataFailed) return true;
      const tiles = sourceCache()?._tiles;
      let any = false;
      for (const key in tiles) {
        if (!Object.hasOwn(tiles, key)) continue;
        if (tiles[key].state !== "errored") return false;
        any = true;
      }
      return any;
    }

    function updateWarning() {
      // An unrelated overlay can trigger idle for every animation frame.
      // With no warning to clear, the first healthy or still-loading tile
      // rules out an outage. Avoid asking MapLibre to sort renderable IDs.
      const offline = sourceUrl === ONLINE_URL && !isOnline();
      const outage = !moving && !document.hidden && visibleTilesFailed();
      if (!status && !offline && !outage) { cancelWarning(); return; }
      if (!hasNoUsableBasemap()) {
        cancelWarning();
        setStatus("");
        return;
      }
      if (offline) {
        cancelWarning();
        setStatus("Нет сети");
        return;
      }
      if (status === "Нет сети") setStatus("");
      if (!outage) { cancelWarning(); return; }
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
        || moving || document.hidden || !isOnline() || (!hasNoUsableBasemap() && !missingTiles(sourceCache()).length)) return;
      timer = window.setTimeout(() => {
        timer = null;
        if (disposed || syncSource() !== current || sourceUrl !== ONLINE_URL || moving || document.hidden || !isOnline()) return;
        if (recovered()) { reset(); return; }
        // A viewport only needs an identity once it consumes a retry.
        if (!attempts) viewport = viewportKey();
        if (!hasNoUsableBasemap()) {
          const cache = sourceCache(), missing = missingTiles(cache);
          if (!missing.length) return;
          attempts++;
          for (const [key, tile] of missing) {
            if (cache._tiles[key] === tile && tile.state === "errored") cache._removeTile(key);
          }
          cache.update(cache.transform, cache.terrain);
          return;
        }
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
        if (event.tile && typeof event.tile === "object") transientTiles.add(event.tile);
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
      if (timer !== null && !hasNoUsableBasemap() && !missingTiles(sourceCache()).length) cancel();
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
      if (attempts && viewportKey() !== viewport) attempts = 0;
      if (syncSource() && recovered()) reset();
      updateWarning();
      if (failed) schedule();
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
