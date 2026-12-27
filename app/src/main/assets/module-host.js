(function (root) {
  "use strict";

  const STORAGE_KEY = "sloi-modules-state";
  const limits = Object.freeze({ maxSettingsBytes: 16384, maxSources: 4, maxGeoJsonBytes: 2 * 1024 * 1024, maxPointLabels: 128, maxVehicleImages: 64, moveDebounceMs: 120 });
  const idPattern = /^[a-z][a-z0-9-]{0,47}$/;
  const forbidden = new Set(["__proto__", "constructor", "prototype"]);
  const pointIconTypes = new Set(["bus", "tram", "trolley", "metro", "metro-plain"]);

  function checkSize(serialized, label, maxBytes) {
    // One UTF-16 code unit costs at most three UTF-8 bytes. Only allocate an
    // encoded buffer when the cheap length bounds aren't decisive.
    if (typeof serialized !== "string" || serialized.length > maxBytes
      || (serialized.length * 3 > maxBytes && new TextEncoder().encode(serialized).length > maxBytes)) {
      throw new Error(`${label}: превышен лимит данных`);
    }
  }

  function json(value, label, maxBytes) {
    const serialized = JSON.stringify(value, (key, item) => {
      if (forbidden.has(key)) throw new Error(`${label}: запрещённое поле ${key}`);
      if (typeof item === "number" && !Number.isFinite(item)) throw new Error(`${label}: число должно быть конечным`);
      if (typeof item === "function" || typeof item === "undefined" || typeof item === "symbol" || typeof item === "bigint") throw new Error(`${label}: требуются JSON-данные`);
      return item;
    });
    checkSize(serialized, label, maxBytes);
    return JSON.parse(serialized);
  }

  // The host owns a deep copy from json(). Decorate that copy in place.
  // Preserve object spread semantics for missing or non-object properties.
  function styleProperties(feature) {
    const props = feature.properties;
    if (props && typeof props === "object" && !Array.isArray(props)) return props;
    return feature.properties = { ...props };
  }

  function settingsObject(value) {
    if (!value || typeof value !== "object" || Array.isArray(value)) throw new Error("Настройки должны быть объектом");
    const copy = json(value, "Настройки", limits.maxSettingsBytes);
    for (const item of Object.values(copy)) {
      if (item !== null && !["string", "number", "boolean"].includes(typeof item)) throw new Error("Настройки поддерживают строки, числа, флаги и null");
    }
    return copy;
  }

  function normalizeManifest(input) {
    if (!input || typeof input !== "object" || !idPattern.test(input.id) || input.apiVersion !== 1) throw new Error("Несовместимый манифест модуля");
    for (const key of ["title", "version"]) if (typeof input[key] !== "string" || !input[key].trim() || input[key].length > 120) throw new Error(`Манифест: некорректное ${key}`);
    if (!Array.isArray(input.capabilities) || input.capabilities.some((item) => item !== "geojson" && item !== "shadows")) throw new Error("Манифест: неподдерживаемые возможности");
    const defaults = Object.freeze(settingsObject(input.defaults || {}));
    const transientSettings = input.transientSettings ?? [];
    if (!Array.isArray(transientSettings) || transientSettings.some(key => typeof key !== "string" || !Object.hasOwn(defaults, key))) {
      throw new Error("Манифест: неизвестная временная настройка");
    }
    return Object.freeze({ id: input.id, apiVersion: 1, version: input.version, title: input.title, description: typeof input.description === "string" ? input.description.slice(0, 1000) : "", example: input.example === true, capabilities: Object.freeze([...new Set(input.capabilities)]), defaults,
      transientSettings: Object.freeze([...new Set(transientSettings)]) });
  }

  function mergeSettings(defaults, current, patch) {
    const safe = settingsObject(patch);
    for (const [key, value] of Object.entries(safe)) {
      if (!Object.prototype.hasOwnProperty.call(defaults, key) || typeof value !== typeof defaults[key] || (value === null) !== (defaults[key] === null)) throw new Error(`Неизвестная настройка или неверный тип: ${key}`);
    }
    return Object.freeze(settingsObject({ ...current, ...safe }));
  }

  function persistentSettings(manifest, settings) {
    return Object.fromEntries(Object.entries(settings).filter(([key]) => !manifest.transientSettings.includes(key)));
  }

  const effectiveEnabled = entry => entry.preview?.enabled ?? entry.enabled;

  // setData is asynchronous. A worker can still request a previous tile's
  // images until the map is idle, even when the newest collection is empty.
  function imagePool(map, prefix, limit, scheduleRelease) {
    const active = new Map(), retired = new Map(), sourceKeys = new Map();
    let nextId = 0, full = false;
    const owns = item => map.hasImage(item.id) && (!map.getImage || map.getImage(item.id) === item.image);
    function release(items) {
      for (const item of items.values()) {
        try { if (owns(item)) map.removeImage(item.id); } catch (_) { /* Style was removed. */ }
      }
      items.clear();
    }
    function updateKeys(source, keys) {
      sourceKeys.set(source, keys);
      const used = new Set([...sourceKeys.values()].flatMap(set => [...set]));
      for (const [key, item] of active) if (!used.has(key)) {
        retired.set(key, item);
        active.delete(key);
      }
      if (retired.size) scheduleRelease();
    }
    function image(key, draw) {
      if (active.has(key)) return active.get(key).id;
      if (active.size >= limit) return "";
      const previous = retired.get(key);
      if (previous) {
        retired.delete(key);
        if (owns(previous)) {
          active.set(key, previous);
          return previous.id;
        }
      }
      // Reserve one additional generation. Under continuous motion defer
      // missing sprites instead of evicting a texture a worker may still need.
      if (active.size + retired.size >= 2 * limit) { full = true; return ""; }
      for (let attempt = 0; attempt < 128; attempt++) {
        const id = prefix + nextId++;
        if (map.hasImage(id)) continue;
        const pixels = draw();
        if (!pixels) return "";
        map.addImage(id, pixels, { pixelRatio: root.SloiVehicleMarkers?.pixelRatio || 2 });
        active.set(key, { id, image: map.getImage?.(id) });
        return id;
      }
      return "";
    }
    return {
      active, updateKeys, image,
      takeOverflow() { const result = full; full = false; return result; },
      releaseRetired() { release(retired); },
      dispose() { release(retired); release(active); sourceKeys.clear(); },
    };
  }

  class Host {
    constructor(options) {
      if (!options || !options.map) throw new Error("Карта не задана");
      this.map = options.map;
      this.storage = options.storage;
      this.distances = options.distances;
      this.onChange = typeof options.onChange === "function" ? options.onChange : () => {};
      this.anchor = options.anchor || "selected-location";
      this.pointAnchor = options.pointAnchor || this.anchor;
      this.vehicleAnchor = options.vehicleAnchor || this.anchor;
      this.getWatchedVehicle = typeof options.getWatchedVehicle === "function" ? options.getWatchedVehicle : null;
      this.onVehicleFrame = typeof options.onVehicleFrame === "function" ? options.onVehicleFrame : null;
      const services = options.services || {};
      if (!services || typeof services !== "object" || Array.isArray(services)
        || Object.keys(services).some((key) => key !== "shadows" || typeof services[key] !== "function")) {
        throw new Error("Неподдерживаемый сервис модуля");
      }
      this.shadowService = Object.prototype.hasOwnProperty.call(services, "shadows") ? services.shadows : undefined;
      this.shadowOwner = null;
      this.entries = new Map();
      // Optional packages may finish loading after another module persists.
      this.deferred = new Set(options.deferred || []);
      this.waiting = new Map();
      this.suspended = false;
      this.mapOccluded = false;
      this.disposed = false;
      this.storageWarning = null;
    }

    register(input, factory) {
      if (this.disposed) throw new Error("Host закрыт");
      const manifest = normalizeManifest(input);
      if (this.entries.has(manifest.id) || typeof factory !== "function") throw new Error("Модуль уже зарегистрирован или не имеет фабрики");
      this.entries.set(manifest.id, { manifest, factory, settings: manifest.defaults, enabled: false, preview: null, status: "disabled", error: null, warning: null, session: null });
      this.notify();
      return this;
    }

    entry(id) {
      const entry = this.entries.get(id);
      if (!entry) throw new Error(`Модуль ${id} не зарегистрирован`);
      return entry;
    }

    unregister(id, replacing = false) {
      const entry = this.entries.get(id);
      if (!this.deferred.has(id)) return;
      if (entry) {
        this.stop(entry);
        this.entries.delete(id);
        // A package can fail during mount before receiving its saved state.
        if (!this.waiting.has(id)) this.waiting.set(id, {
          enabled: entry.enabled, settings: persistentSettings(entry.manifest, entry.settings),
        });
      }
      const previous = this.waiting.get(id);
      if (!replacing && previous?.enabled) {
        this.waiting.set(id, { ...previous, enabled: false });
        this.persist();
      }
      if (entry) this.notify();
    }

    get(id) {
      const entry = this.entry(id);
      const boxes = [...(entry.session?.sources.values() || [])].map((source) => source.bounds).filter(Boolean);
      const bounds = boxes.length ? [[Math.min(...boxes.map((box) => box[0][0])), Math.min(...boxes.map((box) => box[0][1]))], [Math.max(...boxes.map((box) => box[1][0])), Math.max(...boxes.map((box) => box[1][1]))]] : null;
      return Object.freeze({ ...entry.manifest, manifest: entry.manifest, settings: Object.freeze({ ...entry.settings }), enabled: entry.enabled, status: entry.status, error: entry.error, warning: entry.warning, bounds, storageWarning: this.storageWarning });
    }

    list() { return [...this.entries.keys()].map((id) => this.get(id)); }

    notify(change) {
      try { this.onChange(this.list(), change); } catch (error) { if (root.console) root.console.warn("Module observer failed", error); }
    }

    persist() {
      if (!this.storage) return;
      try {
        const modules = Object.fromEntries([...this.entries].map(([id, entry]) => [id, {
          enabled: entry.enabled, settings: persistentSettings(entry.manifest, entry.settings),
        }]));
        for (const [id, snapshot] of this.waiting) modules[id] = snapshot;
        this.storage.setItem(STORAGE_KEY, JSON.stringify({ version: 1, modules }));
        this.storageWarning = null;
      } catch (_) { this.storageWarning = "Настройки модулей не сохраняются"; }
    }

    async restore(only) {
      if (this.disposed) return;
      let records = {};
      try {
        const value = this.storage && this.storage.getItem(STORAGE_KEY);
        if (value) {
          if (value.length > 512 * 1024) throw new Error("Слишком большая запись");
          const parsed = JSON.parse(value);
          if (parsed.version !== 1 || !parsed.modules || typeof parsed.modules !== "object" || Array.isArray(parsed.modules)) throw new Error("Несовместимая запись");
          records = parsed.modules;
        }
      } catch (_) { this.storageWarning = "Не удалось прочитать настройки модулей"; }
      if (!only) {
        for (const id of this.deferred) {
          if (!this.entries.has(id) && Object.hasOwn(records, id)) this.waiting.set(id, records[id]);
        }
      }
      const work = [];
      for (const [id, entry] of this.entries) {
        if (only && id !== only) continue;
        if (this.waiting.has(id)) {
          records[id] = this.waiting.get(id);
          this.waiting.delete(id);
        }
        if (!Object.prototype.hasOwnProperty.call(records, id)) continue;
        const record = records[id];
        try {
          if (!record || typeof record.enabled !== "boolean") throw new Error("Повреждённая запись");
          const settings = mergeSettings(entry.manifest.defaults, entry.manifest.defaults, persistentSettings(entry.manifest, settingsObject(record.settings)));
          this.stop(entry);
          entry.settings = settings;
          entry.enabled = record.enabled;
          entry.error = null;
          entry.status = effectiveEnabled(entry) ? "paused" : "disabled";
          if (effectiveEnabled(entry) && !this.suspended) work.push(this.start(entry));
        } catch (_) { entry.error = "Сохранённые настройки модуля повреждены"; }
      }
      this.notify();
      await Promise.all(work);
    }

    async enable(id) {
      if (this.disposed) throw new Error("Host закрыт");
      const entry = this.entry(id);
      if (entry.enabled && entry.session) return entry.session.promise;
      entry.enabled = true;
      this.persist();
      if (entry.preview) { this.notify(); return entry.session?.promise || this.get(id); }
      return this.applyState(entry);
    }

    disable(id) {
      const entry = this.entry(id);
      entry.enabled = false;
      this.persist();
      if (entry.preview) this.notify();
      else this.applyState(entry);
      return this.get(id);
    }

    async configure(id, patch) {
      if (this.disposed) throw new Error("Host закрыт");
      const entry = this.entry(id);
      const settings = mergeSettings(entry.manifest.defaults, entry.settings, patch);
      if (JSON.stringify(settings) === JSON.stringify(entry.settings)) return this.get(id);
      entry.settings = settings;
      this.persist();
      return this.applyState(entry);
    }

    // Map previews temporarily replace the effective settings and visibility.
    // Saved settings and the user's enabled flag remain editable and durable.
    async setPreview(id, preview) {
      if (this.disposed) throw new Error("Host закрыт");
      const entry = this.entry(id);
      let next = null;
      if (preview !== null) {
        if (typeof preview?.enabled !== "boolean") throw new Error("Укажите видимость предпросмотра");
        const settings = Object.freeze(settingsObject(preview.settings ?? {}));
        mergeSettings(entry.manifest.defaults, entry.settings, settings);
        next = Object.freeze({ enabled: preview.enabled, settings });
      }
      if (JSON.stringify(entry.preview) === JSON.stringify(next) && (!next || entry.status !== "error")) {
        return entry.session?.promise || this.get(id);
      }
      entry.preview = next;
      return this.applyState(entry);
    }

    applyState(entry) {
      const enabled = effectiveEnabled(entry);
      if (enabled && !this.suspended) return this.start(entry);
      this.stop(entry);
      entry.error = null;
      entry.status = enabled ? "paused" : "disabled";
      this.notify();
      return this.get(entry.manifest.id);
    }

    async refresh(id) {
      if (this.disposed) throw new Error("Host закрыт");
      const entry = this.entry(id);
      if (effectiveEnabled(entry) && !this.suspended) return this.start(entry);
      return this.get(id);
    }

    cleanupCallback(callback) {
      try { const result = callback(); if (result && typeof result.catch === "function") result.catch(() => {}); } catch (_) { /* Cleanup cannot retain other owned resources. */ }
    }

    stop(entry) {
      entry.warning = null;
      const session = entry.session;
      if (!session) return;
      entry.session = null;
      session.controller.abort();
      for (const callback of session.cleanups.splice(0).reverse()) this.cleanupCallback(callback);
    }

    fail(entry, session, error) {
      if (entry.session !== session || session.controller.signal.aborted) return;
      this.stop(entry);
      entry.status = "error";
      entry.error = String(error && error.message || error || "Ошибка модуля").slice(0, 400);
      this.notify();
    }

    start(entry) {
      this.stop(entry);
      const session = { controller: new AbortController(), cleanups: [], sources: new Map(), promise: null, shadowsRequested: false };
      entry.session = session;
      entry.status = "loading";
      entry.error = null;
      const assertCurrent = () => {
        if (entry.session !== session || session.controller.signal.aborted) {
          const error = new Error("Работа модуля отменена"); error.name = "AbortError"; throw error;
        }
      };
      const getView = () => {
        assertCurrent();
        const center = this.map.getCenter();
        const bounds = this.map.getBounds();
        const distanceVisible = this.distances?.visible(entry.manifest.id);
        return Object.freeze({ center: Object.freeze([center.lng, center.lat]), zoom: this.map.getZoom(),
          ...(distanceVisible !== undefined ? { distanceVisible } : {}),
          bounds: Object.freeze([[bounds.getWest(), bounds.getSouth()], [bounds.getEast(), bounds.getNorth()]].map(Object.freeze)) });
      };
      const labelText = value => typeof value === "string" || typeof value === "number" ? String(value).trim().slice(0, 48) : "";
      let waitingForIdle = false;
      const retry = new Map();
      const releaseImages = () => {
        waitingForIdle = false;
        if (session.controller.signal.aborted) return;
        labels.releaseRetired();
        vehicles.releaseRetired();
        const pending = [...retry.values()];
        retry.clear();
        try { for (const args of pending) context.setGeoJson(...args); }
        catch (error) { this.fail(entry, session, error); }
      };
      const scheduleRelease = () => {
        if (waitingForIdle) return;
        if (typeof this.map.once !== "function") { releaseImages(); return; }
        waitingForIdle = true;
        this.map.once("idle", releaseImages);
      };
      const labels = imagePool(this.map, `module-${entry.manifest.id}:label-`, limits.maxPointLabels, scheduleRelease);
      const vehicles = imagePool(this.map, `module-${entry.manifest.id}:vehicle-`, limits.maxVehicleImages, scheduleRelease);
      session.labelImages = labels.active;
      session.vehicleImages = vehicles.active;
      // Cleanups run in reverse order, after removing the layers and sources.
      session.cleanups.push(() => {
        if (waitingForIdle) this.map.off("idle", releaseImages);
        retry.clear();
        labels.dispose();
        vehicles.dispose();
      });
      const labelKey = (text, color, style) => (style === "text" ? `text-${root.document?.documentElement?.dataset?.theme || "light"}|` : `${style}|`) + color + "|" + text;
      const drawLabel = (text, color, style) => {
        const canvas = root.document.createElement("canvas"), context = canvas.getContext("2d");
        if (!context) return "";
        const font = style === "vehicle" ? "700 12px sans-serif" : "600 12px sans-serif";
        context.font = font;
        const width = Math.min(250, Math.max(style === "vehicle" ? 16 : 20, Math.ceil(context.measureText(text).width) + (style === "badge" ? 10 : 8)));
        const height = style === "vehicle" ? 15 : style === "text" ? 17 : 21;
        const pixelRatio = root.SloiVehicleMarkers?.pixelRatio || 2;
        canvas.width = width * pixelRatio; canvas.height = height * pixelRatio;
        context.scale(pixelRatio, pixelRatio); context.font = font;
        if (style !== "text") {
          context.fillStyle = style === "vehicle" ? "#ffffff" : "rgba(255,255,255,.94)";
          context.beginPath();
          const radius = style === "vehicle" ? 3 : 4;
          context.moveTo(radius, 0); context.lineTo(width - radius, 0); context.quadraticCurveTo(width, 0, width, radius);
          context.lineTo(width, height - radius); context.quadraticCurveTo(width, height, width - radius, height);
          context.lineTo(radius, height); context.quadraticCurveTo(0, height, 0, height - radius);
          context.lineTo(0, radius); context.quadraticCurveTo(0, 0, radius, 0); context.fill();
        }
        context.fillStyle = color; context.textBaseline = "middle"; context.textAlign = "center";
        if (style === "text") {
          context.strokeStyle = root.document?.documentElement?.dataset?.theme === "dark" ? "#24272d" : "#ffffff";
          context.lineWidth = 3; context.lineJoin = "round";
          context.strokeText(text, width / 2, height / 2 + .5, width - 8);
        }
        context.fillText(text, width / 2, height / 2 + .5, width - 8);
        return context.getImageData(0, 0, canvas.width, canvas.height);
      };
      const vehicleImage = vehicles.image;
      const iconKey = (type, tint, background = "none") => {
        if (type === "metro") return "icon|metro";
        return background === "none" ? `icon|${type}|${tint}` : `icon|${type}|${background}|${tint}`;
      };
      const iconImage = (type, tint, background = "none") => vehicleImage(iconKey(type, tint, background), () => root.SloiVehicleMarkers.icon(type, tint, background));
      const context = Object.freeze({
        signal: session.controller.signal,
        settings: entry.preview ? mergeSettings(entry.manifest.defaults, entry.settings, entry.preview.settings) : entry.settings,
        preview: entry.preview !== null,
        map: Object.freeze({ getView }),
        getView,
        useShadows: async (options) => {
          assertCurrent();
          if (!entry.manifest.capabilities.includes("shadows")) throw new Error("У модуля нет возможности shadows");
          if (typeof this.shadowService !== "function") throw new Error("Расчёт теней недоступен на этом устройстве");
          const safe = settingsObject(options);
          if (Object.keys(safe).length !== 1 || typeof safe.opacity !== "number"
            || !Number.isFinite(safe.opacity) || safe.opacity < .1 || safe.opacity > .75) {
            throw new Error("Некорректные настройки расчёта теней");
          }
          if (session.shadowsRequested) throw new Error("Сервис теней уже запрошен модулем");
          if (this.shadowOwner) throw new Error("Сервис теней уже используется другим модулем");
          session.shadowsRequested = true;
          this.shadowOwner = session;
          let released = false;
          let cleanup = null;
          const release = () => {
            if (released) return;
            released = true;
            if (this.shadowOwner === session) this.shadowOwner = null;
            if (cleanup) this.cleanupCallback(cleanup);
          };
          session.cleanups.push(release);
          try {
            const result = await this.shadowService(Object.freeze(safe), session.controller.signal);
            if (typeof result !== "function") throw new Error("Сервис теней должен вернуть функцию очистки");
            cleanup = result;
            if (released) this.cleanupCallback(cleanup);
            assertCurrent();
          } catch (error) {
            release();
            throw error;
          }
        },
        setGeoJson: (localId, data, options = {}) => {
          assertCurrent();
          if (!entry.manifest.capabilities.includes("geojson")) throw new Error("У модуля нет возможности geojson");
          if (!idPattern.test(localId)) throw new Error("Некорректный id источника");
          let safe = json(data, "GeoJSON", limits.maxGeoJsonBytes);
          const runtime = root.SloiLayerRuntime;
          if (!runtime) throw new Error("GeoJSON runtime недоступен");
          const color = options.color === undefined ? "#286b52" : options.color;
          const opacity = options.opacity === undefined ? 0.8 : options.opacity;
          const geometryTolerance = options.geometryTolerance === undefined ? .375 : options.geometryTolerance;
          if (!Number.isFinite(geometryTolerance) || geometryTolerance < 0 || geometryTolerance > 2) throw new Error("Некорректная точность геометрии слоя");
          const pointMinZoom = options.pointMinZoom === undefined ? 0 : options.pointMinZoom;
          const pointMaxZoom = options.pointMaxZoom === undefined ? 24 : options.pointMaxZoom;
          const pointLabelMinZoom = options.pointLabelMinZoom === undefined ? pointMinZoom : options.pointLabelMinZoom;
          const pointLabelMaxZoom = options.pointLabelMaxZoom;
          const pointRadius = options.pointRadius === undefined ? 5 : options.pointRadius;
          const pointLabel = options.pointLabel === undefined ? null : options.pointLabel;
          const pointLabelColorProperty = options.pointLabelColorProperty === undefined ? null : options.pointLabelColorProperty;
          const pointOpacity = options.pointOpacity === undefined ? null : options.pointOpacity;
          const colorProperty = options.colorProperty === undefined ? null : options.colorProperty;
          const pointLabelStyle = options.pointLabelStyle === undefined ? "badge" : options.pointLabelStyle;
          const pointLabelPlacement = options.pointLabelPlacement ?? "below";
          const pointMarker = options.pointMarker === undefined ? "circle" : options.pointMarker;
          const pointIcon = options.pointIcon === undefined ? null : options.pointIcon;
          const pointIconBackground = options.pointIconBackground === undefined ? "none" : options.pointIconBackground;
          const pointIconMinZoom = options.pointIconMinZoom === undefined ? pointMinZoom : options.pointIconMinZoom;
          const pointIconSize = options.pointIconSize === undefined ? .65 : options.pointIconSize;
          const pointHeading = options.pointHeading === undefined ? "heading" : options.pointHeading;
          const pointType = options.pointType === undefined ? "vehicleType" : options.pointType;
          const pointTransitionMs = options.pointTransitionMs === undefined ? 0 : options.pointTransitionMs;
          if (!Number.isFinite(pointTransitionMs) || pointTransitionMs < 0 || pointTransitionMs > 16000
            || (pointTransitionMs > 0 && pointMarker !== "vehicle")) throw new Error("Некорректная длительность движения транспорта");
          if (!["circle", "vehicle"].includes(pointMarker)) throw new Error("Некорректный вид маркера точек");
          if (!["badge", "text", "vehicle"].includes(pointLabelStyle)) throw new Error("Некорректный стиль подписи точек");
          if (!["below", "right"].includes(pointLabelPlacement)) throw new Error("Некорректная позиция подписи точек");
          if (!Number.isFinite(pointMinZoom) || pointMinZoom < 0 || pointMinZoom > 24) throw new Error("Некорректный масштаб точек слоя");
          if (!Number.isFinite(pointMaxZoom) || pointMaxZoom < pointMinZoom || pointMaxZoom > 24) throw new Error("Некорректный верхний масштаб точек слоя");
          // Plain names can be useful on the overview before the individual
          // signs appear. Badges still need a visible marker underneath.
          const labelFloor = pointLabelStyle === "text" && pointLabel ? 0 : pointMinZoom;
          if (!Number.isFinite(pointLabelMinZoom) || pointLabelMinZoom < labelFloor || pointLabelMinZoom > 24) throw new Error("Некорректный масштаб подписей слоя");
          if (pointLabelMaxZoom !== undefined && (!Number.isFinite(pointLabelMaxZoom) || pointLabelMaxZoom < pointLabelMinZoom || pointLabelMaxZoom > 24)) {
            throw new Error("Некорректный верхний масштаб подписей слоя");
          }
          if (!Number.isFinite(pointRadius) || pointRadius < 2 || pointRadius > 16) throw new Error("Некорректный размер точек слоя");
          if (pointIconBackground !== "none" && (pointIconBackground !== "rounded" || !["bus", "tram", "trolley"].includes(pointIcon))) {
            throw new Error("Некорректный фон пиктограммы точек");
          }
          if (pointIcon !== null) {
            if (pointMarker !== "circle" || !pointIconTypes.has(pointIcon)) throw new Error("Некорректная пиктограмма точек слоя");
            if (!Number.isFinite(pointIconMinZoom) || pointIconMinZoom < pointMinZoom || pointIconMinZoom > 24) throw new Error("Некорректный масштаб пиктограмм точек");
            if (!Number.isFinite(pointIconSize) || pointIconSize < .3 || pointIconSize > 1) throw new Error("Некорректный размер пиктограмм точек");
          }
          for (const property of [pointLabel, pointLabelColorProperty, pointOpacity, colorProperty, ...(pointMarker === "vehicle" ? [pointHeading, pointType] : [])]) if (property !== null && (typeof property !== "string" || !/^[a-zA-Z_][a-zA-Z0-9_]{0,31}$/.test(property))) throw new Error("Некорректное поле оформления точек");
          if (pointMarker === "vehicle" && (pointHeading === null || pointType === null)) throw new Error("Требуются поля вида и направления транспорта");
          if (typeof color !== "string" || !/^#[0-9a-fA-F]{6}$/.test(color) || typeof opacity !== "number" || !Number.isFinite(opacity) || opacity < 0 || opacity > 1) throw new Error("Некорректное оформление GeoJSON");
          const previousMotion = session.sources.get(localId)?.motion;
          if (previousMotion) safe = previousMotion.prepare(safe);
          // Normalize before creating paint expressions or canvas images. A
          // malformed feature value falls back to the module's literal color.
          const featureColor = feature => colorProperty !== null && typeof feature?.properties?.[colorProperty] === "string" && /^#[0-9a-fA-F]{6}$/.test(feature.properties[colorProperty]) ? feature.properties[colorProperty].toLowerCase() : color;
          if (colorProperty !== null && safe?.type === "FeatureCollection" && Array.isArray(safe.features)) {
            for (const feature of safe.features) if (feature?.type === "Feature") styleProperties(feature).__moduleColor = featureColor(feature);
          }
          const paintColor = colorProperty === null ? color : ["coalesce", ["get", "__moduleColor"], color];
          // Lighten the night map's line paint only. Selection, interchange
          // colors and route details keep the original metro palette.
          const lineColor = entry.manifest.id === "spb-metro" && localId === "lines" && root.document?.documentElement?.dataset?.theme === "dark"
            ? ["interpolate", ["linear"], .32, 0, ["to-color", paintColor], 1, "#ffffff"] : paintColor;
          const featureLabelColor = feature => pointLabelColorProperty !== null && typeof feature?.properties?.[pointLabelColorProperty] === "string"
            && /^#[0-9a-fA-F]{6}$/.test(feature.properties[pointLabelColorProperty]) ? feature.properties[pointLabelColorProperty].toLowerCase() : featureColor(feature);
          if (pointLabelColorProperty !== null) for (const feature of safe.features || []) {
            if (feature?.type === "Feature") styleProperties(feature).__moduleLabelColor = featureLabelColor(feature);
          }
          const paintLabelColor = pointLabelColorProperty === null ? paintColor : ["coalesce", ["get", "__moduleLabelColor"], paintColor];
          const markerSprites = root.SloiVehicleMarkers;
          const supportsImages = typeof root.document?.createElement === "function" && typeof this.map.addImage === "function"
            && typeof this.map.hasImage === "function" && typeof this.map.removeImage === "function";
          const supportsMarkerSprites = Boolean(markerSprites) && Boolean(root.SloiTransportSymbols)
            && supportsImages && typeof root.Path2D === "function";
          const vehicleMarkers = pointMarker === "vehicle" && supportsMarkerSprites;
          const pointIcons = pointIcon !== null && supportsMarkerSprites;
          const rasterLabels = pointLabel !== null && supportsImages;
          const points = (vehicleMarkers || rasterLabels) && safe?.type === "FeatureCollection" && Array.isArray(safe.features)
            ? safe.features.filter(feature => feature?.geometry?.type === "Point") : null;
          if (vehicleMarkers && points) {
            const heading = feature => typeof feature.properties?.[pointHeading] === "number" && Number.isFinite(feature.properties[pointHeading])
              && feature.properties[pointHeading] >= 0 && feature.properties[pointHeading] < 360 ? feature.properties[pointHeading] : null;
            const bodyKey = (color, directed) => `body|${color}|${directed ? "directional" : "neutral"}`;
            const neutralColor = "#59616d";
            const commonKeys = [bodyKey(neutralColor, true), bodyKey(neutralColor, false), ...markerSprites.types.flatMap(type => [iconKey(type, "#ffffff"), iconKey(type, "#1f2937")])];
            const fallbackKeys = [bodyKey(color, true), bodyKey(color, false)];
            const wanted = new Set(points.length ? [...commonKeys, ...fallbackKeys] : []);
            // Both glyph contrasts for every transport type are already
            // reserved. Only bodies depend on the incoming palette.
            const bodies = new Map();
            const styles = points.map(feature => {
              const tint = featureColor(feature), directed = heading(feature) !== null;
              const key = bodyKey(tint, directed);
              let style = bodies.get(key);
              if (!style) {
                style = { tint, directed };
                bodies.set(key, style);
                wanted.add(key);
              }
              return style;
            });
            vehicles.updateKeys(localId, wanted);
            // Reserve each source's default bodies before optional custom colors.
            // An exhausted texture budget must not hide a vehicle entirely.
            const common = points.length ? Object.fromEntries([true, false].map(directed => [String(directed), vehicleImage(bodyKey(neutralColor, directed), () => root.SloiVehicleMarkers.body(neutralColor, directed))])) : {};
            if (points.length) for (const type of markerSprites.types) for (const foreground of ["#ffffff", "#1f2937"]) iconImage(type, foreground);
            const defaults = points.length ? Object.fromEntries([true, false].map(directed => [String(directed), vehicleImage(bodyKey(color, directed), () => root.SloiVehicleMarkers.body(color, directed)) || common[String(directed)]])) : {};
            for (const [key, style] of bodies) {
              const { tint, directed } = style;
              const customBody = vehicleImage(key, () => root.SloiVehicleMarkers.body(tint, directed));
              const fallback = defaults[String(directed)];
              style.body = customBody || fallback || "";
              const actualTint = customBody ? tint : fallback === common[String(directed)] ? neutralColor : color;
              style.foreground = markerSprites.foreground(actualTint);
            }
            for (let i = 0; i < points.length; i++) {
              const feature = points[i], type = feature.properties?.[pointType], course = heading(feature);
              const { body, foreground } = styles[i];
              const props = styleProperties(feature);
              props.__moduleVehicleBodyImage = body;
              props.__moduleVehicleIconImage = markerSprites.types.includes(type) ? iconImage(type, foreground) : "";
              props.__moduleVehicleHeading = course ?? 0;
              props.__moduleVehicleHeadingKnown = course !== null;
            }
          }
          // Locally rasterized badges avoid a dependency on the basemap's font
          // server: a failed glyph request must not hide the entire live source.
          if (rasterLabels && points) {
            const badges = new Map();
            const styles = points.map(feature => {
              const text = labelText(feature.properties?.[pointLabel]);
              if (!text) return null;
              const tint = featureLabelColor(feature), key = labelKey(text, tint, pointLabelStyle);
              let badge = badges.get(key);
              if (!badge) badges.set(key, badge = { text, tint });
              return badge;
            });
            labels.updateKeys(localId, new Set(badges.keys()));
            for (const [key, badge] of badges) {
              badge.image = labels.image(key, () => drawLabel(badge.text, badge.tint, pointLabelStyle));
            }
            for (let i = 0; i < points.length; i++) {
              styleProperties(points[i]).__moduleLabelImage = styles[i]?.image || "";
            }
          }
          // A viewport can legitimately contain no features. Imports still use
          // their stricter validator, while modules can clear an owned source.
          const checked = safe && safe.type === "FeatureCollection" && Array.isArray(safe.features) && safe.features.length === 0
            ? { data: safe, bounds: null, featureCount: 0 }
            : runtime.validateOwnedGeoJson(safe, rasterLabels && points !== null);
          if (pointIcons) {
            const points = checked.data.features.filter(feature => ["Point", "MultiPoint"].includes(feature.geometry.type));
            const colors = points.map(featureColor);
            const useFeatureTint = pointIconBackground === "rounded" || pointIcon === "metro-plain";
            const tints = colors.map(color => useFeatureTint ? color.toLowerCase() : markerSprites.foreground(color));
            vehicles.updateKeys(localId, new Set(tints.map(tint => iconKey(pointIcon, tint, pointIconBackground))));
            for (const [index, feature] of points.entries()) {
              if (colorProperty !== null) feature.properties.__moduleColor = colors[index];
              feature.properties.__modulePointIconImage = iconImage(pointIcon, tints[index], pointIconBackground);
            }
            checkSize(JSON.stringify(checked.data), "GeoJSON", limits.maxGeoJsonBytes);
          }
          const pointAlpha = pointOpacity === null ? opacity : ["*", opacity, ["min", 1, ["max", 0, ["to-number", ["get", pointOpacity], 1]]]];
          const pointIconImage = ["get", "__modulePointIconImage"];
          // A plate or metro emblem replaces the point. Exclude it from both
          // drawing and hit testing, keeping the fallback if its sprite failed.
          const replacesPoint = pointIcons && (pointIcon === "metro-plain" || pointIconBackground === "rounded");
          const pointFilter = ["==", ["geometry-type"], "Point"];
          const circleFilter = replacesPoint && pointIconMinZoom === pointMinZoom
            ? ["all", pointFilter, ["==", pointIconImage, ""]] : pointFilter;
          const circleAlpha = replacesPoint && pointIconMinZoom > pointMinZoom
            ? ["step", ["zoom"], pointAlpha, pointIconMinZoom, ["case", ["==", pointIconImage, ""], pointAlpha, 0]]
            : pointAlpha;
          const id = `module-${entry.manifest.id}:${localId}`;
          const paintKey = JSON.stringify([paintColor, lineColor, opacity, pointAlpha, circleAlpha, pointRadius, paintLabelColor]);
          let record = session.sources.get(localId);
          const existingSource = Boolean(record);
          if (!record) {
            if (session.sources.size >= limits.maxSources) throw new Error("Достигнут лимит источников модуля");
            const source = `${id}-source`;
            const iconLayer = vehicleMarkers ? `${id}-vehicle-icon` : pointIcons ? `${id}-point-icon` : null;
            record = {
              source, layers: [`${id}-fill`, `${id}-line`, `${id}-point`], paintKey, pointLabel, pointMarker, vehicleMarkers, geometryTolerance, pointMaxZoom, pointLabelMaxZoom,
              pointIcon, pointIcons, pointIconBackground, pointIconMinZoom, pointIconSize, iconLayer, ownedSource: null, ownedLayers: [], motion: null, pointLabelColorProperty, pointLabelStyle, pointLabelPlacement,
            };
            if (pointLabel !== null) record.layers.push(`${id}-label`);
            if (iconLayer) record.layers.push(iconLayer);
            session.sources.set(localId, record);
            session.cleanups.push(() => {
              for (const owned of [...record.ownedLayers].reverse()) { try { if (this.map.getLayer(owned.id) === owned.layer) this.map.removeLayer(owned.id); } catch (_) {} }
              try { if (record.ownedSource && this.map.getSource(source) === record.ownedSource) this.map.removeSource(source); } catch (_) {}
            });
            try {
              if (this.map.getSource(source) || record.layers.some((layerId) => this.map.getLayer(layerId))) throw new Error("Ресурсы модуля уже существуют на карте");
              // Only precise transport lines need a native tile at the
              // highest street zoom. Keep the usual budget for other layers.
              this.map.addSource(source, { type: "geojson", data: checked.data, tolerance: geometryTolerance,
                ...(geometryTolerance === 0 ? { maxzoom: 19 } : {}) });
              record.ownedSource = this.map.getSource(source);
              const specs = [
                { id: record.layers[0], type: "fill", source, filter: ["==", ["geometry-type"], "Polygon"], paint: { "fill-color": paintColor, "fill-opacity": opacity * 0.4 } },
                { id: record.layers[1], type: "line", source, filter: ["match", ["geometry-type"], ["LineString", "Polygon"], true, false], layout: { "line-cap": "round", "line-join": "round" }, paint: { "line-color": lineColor, "line-opacity": opacity, "line-width": 3 } },
                vehicleMarkers ? { id: record.layers[2], type: "symbol", source, minzoom: pointMinZoom, maxzoom: pointMaxZoom,
                  filter: ["all", ["==", ["geometry-type"], "Point"], ["!=", ["get", "__moduleVehicleBodyImage"], ""]],
                  layout: { "icon-image": ["get", "__moduleVehicleBodyImage"], "icon-size": .95, "icon-anchor": "center", "icon-rotate": ["get", "__moduleVehicleHeading"],
                    "icon-rotation-alignment": "map", "icon-pitch-alignment": "viewport", "icon-keep-upright": false, "icon-allow-overlap": true, "icon-ignore-placement": true },
                  paint: { "icon-opacity": pointAlpha } }
                  : { id: record.layers[2], type: "circle", source, minzoom: pointMinZoom, maxzoom: pointMaxZoom, filter: circleFilter,
                    paint: { "circle-color": paintColor, "circle-opacity": circleAlpha, "circle-radius": pointRadius, "circle-stroke-color": "#ffffff",
                      "circle-stroke-width": 1.5, "circle-stroke-opacity": circleAlpha, "circle-pitch-alignment": "viewport", "circle-pitch-scale": "viewport" } },
              ];
              if (pointLabel !== null) {
                const labelRight = pointLabelPlacement === "right";
                const vehicleBadge = pointLabelStyle === "vehicle";
                const zoomRange = { minzoom: pointLabelMinZoom, ...(pointLabelMaxZoom === undefined ? {} : { maxzoom: pointLabelMaxZoom }) };
                const placement = pointMarker === "vehicle" ? { metadata: { "sloi:place-on-reload": true } } : {};
                specs.push(rasterLabels ? { id: record.layers[3], type: "symbol", source, ...zoomRange, ...placement,
                  filter: ["all", ["==", ["geometry-type"], "Point"], ["!=", ["get", "__moduleLabelImage"], ""]],
                  layout: { "icon-image": ["get", "__moduleLabelImage"],
                    "icon-offset": vehicleBadge ? [-10, -10] : labelRight ? [8, 0] : [0, vehicleMarkers ? 20 : pointIconBackground === "rounded" ? 16 : 10],
                    "icon-anchor": vehicleBadge ? "bottom-right" : labelRight ? "left" : "top",
                    "icon-padding": pointLabelStyle === "text" ? 0 : 2,
                    "icon-rotation-alignment": "viewport", "icon-pitch-alignment": "viewport", "icon-allow-overlap": false },
                  paint: { "icon-opacity": pointAlpha } } : { id: record.layers[3], type: "symbol", source, ...zoomRange, ...placement,
                  filter: ["==", ["geometry-type"], "Point"],
                  layout: { "text-field": ["to-string", ["get", pointLabel]], "text-font": ["Noto Sans Regular"], "text-size": 12,
                    "text-offset": labelRight ? [.8, 0] : [0, vehicleMarkers ? 1.8 : 1.1], "text-anchor": labelRight ? "left" : "top",
                    "text-rotation-alignment": "viewport", "text-pitch-alignment": "viewport", "text-allow-overlap": false, "text-optional": true },
                  paint: { "text-color": paintLabelColor, "text-opacity": pointAlpha, "text-halo-color": "#ffffff", "text-halo-width": 1.5 } });
              }
              if (record.iconLayer) {
                const image = vehicleMarkers ? ["get", "__moduleVehicleIconImage"] : pointIconImage;
                specs.push({
                  id: record.iconLayer, type: "symbol", source, minzoom: vehicleMarkers ? pointMinZoom : pointIconMinZoom, maxzoom: pointMaxZoom,
                  filter: ["all", ["==", ["geometry-type"], "Point"], ["!=", image, ""]],
                  layout: { "icon-image": image, "icon-size": vehicleMarkers ? .95 : pointIconSize, "icon-anchor": "center", "icon-rotate": 0,
                    "icon-rotation-alignment": "viewport", "icon-pitch-alignment": "viewport", "icon-allow-overlap": true,
                    "icon-ignore-placement": vehicleMarkers || pointIconBackground !== "rounded", "icon-padding": 0 },
                  paint: { "icon-opacity": pointAlpha },
                });
              }
              record.rasterLabels = rasterLabels;
              const before = this.map.getLayer(this.anchor) ? this.anchor : undefined;
              const pointAnchor = vehicleMarkers ? this.vehicleAnchor : this.pointAnchor;
              const beforePoint = this.map.getLayer(pointAnchor) ? pointAnchor : before;
              for (const spec of specs) {
                this.map.addLayer(spec, spec.type === "symbol" || spec.type === "circle" ? beforePoint : before);
                record.ownedLayers.push({ id: spec.id, layer: this.map.getLayer(spec.id) });
              }
              if (this.distances) session.cleanups.push(this.distances.bindSource(this.map, entry.manifest.id, localId, specs));
            } catch (error) { this.fail(entry, session, error); throw error; }
          } else {
            try {
              if (record.geometryTolerance !== geometryTolerance) throw new Error("Точность геометрии источника нельзя менять без перезапуска модуля");
              if (record.pointMaxZoom !== pointMaxZoom) throw new Error("Верхний масштаб точек источника нельзя менять без перезапуска модуля");
              if (record.pointLabelMaxZoom !== pointLabelMaxZoom) throw new Error("Верхний масштаб подписей источника нельзя менять без перезапуска модуля");
              if (record.pointLabelColorProperty !== pointLabelColorProperty || record.pointLabelStyle !== pointLabelStyle || record.pointLabelPlacement !== pointLabelPlacement) throw new Error("Стиль подписи источника нельзя менять без перезапуска модуля");
              if (record.pointLabel !== pointLabel) throw new Error("Поле подписи источника нельзя менять без перезапуска модуля");
              if (record.pointMarker !== pointMarker || record.vehicleMarkers !== vehicleMarkers) throw new Error("Вид маркера источника нельзя менять без перезапуска модуля");
              if (record.pointIcon !== pointIcon || record.pointIcons !== pointIcons || record.pointIconBackground !== pointIconBackground
                || (pointIcon !== null && (record.pointIconMinZoom !== pointIconMinZoom || record.pointIconSize !== pointIconSize))) {
                throw new Error("Пиктограмму источника нельзя менять без перезапуска модуля");
              }

              // Data updates are frequent. MapLibre only needs paint writes
              // when the module's styling or the theme has changed.
              if (record.paintKey !== paintKey) {
                for (const [index, property] of ["fill", "line"].entries()) {
                  this.map.setPaintProperty(record.layers[index], `${property}-color`, property === "line" ? lineColor : paintColor);
                  this.map.setPaintProperty(record.layers[index], `${property}-opacity`, index === 0 ? opacity * 0.4 : opacity);
                }
                if (vehicleMarkers) {
                  this.map.setPaintProperty(record.layers[2], "icon-opacity", pointAlpha);
                } else {
                  this.map.setPaintProperty(record.layers[2], "circle-color", paintColor);
                  this.map.setPaintProperty(record.layers[2], "circle-opacity", circleAlpha);
                  this.map.setPaintProperty(record.layers[2], "circle-stroke-opacity", circleAlpha);
                  this.map.setPaintProperty(record.layers[2], "circle-radius", pointRadius);
                }
                if (record.iconLayer) this.map.setPaintProperty(record.iconLayer, "icon-opacity", pointAlpha);
                if (pointLabel !== null) {
                  if (record.rasterLabels) this.map.setPaintProperty(record.layers[3], "icon-opacity", pointAlpha);
                  else {
                    this.map.setPaintProperty(record.layers[3], "text-color", paintLabelColor);
                    this.map.setPaintProperty(record.layers[3], "text-opacity", pointAlpha);
                  }
                }
                record.paintKey = paintKey;
              }
            } catch (error) { this.fail(entry, session, error); throw error; }
          }
          // Only the bundled live transport is eligible for a watched-vehicle
          // marker. Keep its feature index between animation frames: the
          // feature ordering changes only with the next published snapshot.
          const trackVehicle = entry.manifest.id === "spb-live" && pointMarker === "vehicle" && this.onVehicleFrame;
          if (trackVehicle) {
            record.watchedFrameKey = null;
            if (!record.publishWatchedFrame) {
              const owned = record;
              owned.publishWatchedFrame = (frame, featureAt) => {
                const watch = this.getWatchedVehicle?.();
                if (!watch || watch.type !== localId) { owned.watchedFrameKey = null; return; }
                // The watch is an immutable native state snapshot. Use its
                // identity instead of serializing a key on every animation frame.
                if (watch !== owned.watchedFrameKey) {
                  owned.watchedFrameKey = watch;
                  owned.watchedFrameIndex = frame.features.findIndex(({ properties }) => properties?.vehicleType === watch.type
                    && String(properties.vehicleId) === watch.vehicleId
                    && (!watch.routeId || String(properties.routeId) === watch.routeId)
                    && String(properties.route).toLowerCase() === watch.number.toLowerCase());
                } else if (owned.watchedFrameIndex < 0) {
                  return;
                }
                const index = owned.watchedFrameIndex;
                this.onVehicleFrame(owned.source, featureAt ? featureAt(index) : frame.features[index] || null);
              };
              session.cleanups.push(() => this.onVehicleFrame(owned.source, null));
            }
          }
          if (!record.motion && pointTransitionMs > 0 && typeof root.SloiGeoJsonMotion?.create === "function") {
            const owned = record;
            let queued = null;
            const source = owned.ownedSource;
            let allowDiff = vehicleMarkers && typeof source.updateData === "function";
            let baseline = null, submitted = existingSource ? null : checked.data;
            const ownsSource = () => entry.session === session && !session.controller.signal.aborted
              && this.map.getSource(owned.source) === source;
            const publish = (frame, transition = null) => {
              if (!ownsSource()) {
                owned.motion?.dispose(); queued = null;
                return;
              }
              const empty = frame.features.length === 0;
              if (frame === submitted || (empty && submitted?.features.length === 0)) {
                queued = null; owned.publishWatchedFrame?.(frame); return;
              }
              // A slow worker needs only the most recent animation frame.
              // Send clears once immediately so stale vehicles cannot linger.
              if (!empty && source.loaded?.() === false) { queued = { frame, transition }; return; }
              queued = null;
              // addSource supplied the initial frame. Each new GPS snapshot
              // and the exact end of a transition use setData. If the
              // worker missed the first frame, its first queued one is full.
              baseline = allowDiff && frame.features.length >= 8 ? transition : null;
              submitted = frame;
              try {
                source.setData(frame);
                owned.publishWatchedFrame?.(frame);
              }
              catch (error) { this.fail(entry, session, error); }
            };
            const patch = update => {
              try {
                if (update.length) source.updateData({ update });
              } catch (_) {
                allowDiff = false; baseline = null;
                return false; // Publish the current state in full.
              }
              // The feed and ordering are fixed for this transition. Use
              // the baseline to find the watch, then read its current fix.
              try { owned.publishWatchedFrame?.(submitted, owned.motion.featureAt); }
              catch (error) { this.fail(entry, session, error); }
              return true;
            };
            const flush = event => {
              if (event.sourceId !== owned.source) return;
              // A pan may abort a single tile without invalidating the
              // worker's source data. Only recover a failed source update.
              if (baseline && !event.tile && !event.coord && (event.type === "error" || event.type === "dataabort")) {
                // Restore the complete latest frame exactly once. Never
                // continue applying diffs against an uncertain worker state.
                if (event.type === "error") allowDiff = false;
                queued ??= { frame: owned.motion.snapshot(), transition: null };
                baseline = submitted = null;
              }
              if (source.loaded?.() === false) return;
              if (owned.motion?.resumeDeferred()) return;
              if (queued) publish(queued.frame, queued.transition);
            };
            record.motion = root.SloiGeoJsonMotion.create({
              document: root.document, headingProperty: pointHeading, typeProperty: pointType,
              matchMedia: root.matchMedia?.bind(root), onFrame: publish, ready: () => source.loaded?.() !== false,
              canPatch: transition => baseline === transition && ownsSource(), onPatch: patch,
              occluded: entry.manifest.id === "spb-live" && this.mapOccluded,
            });
            this.map.on("sourcedata", flush);
            this.map.on("dataabort", flush);
            this.map.on("error", flush);
            session.cleanups.push(() => {
              queued = null; owned.motion?.dispose();
              this.map.off("sourcedata", flush); this.map.off("dataabort", flush); this.map.off("error", flush);
            });
          }
          if (record.motion) record.motion.update(checked.data, pointTransitionMs);
          else {
            if (existingSource) this.map.getSource(record.source).setData(checked.data);
            record.publishWatchedFrame?.(checked.data);
          }
          // Keep only the newest snapshot per source when uploads outrun idle.
          const labelsFull = labels.takeOverflow(), vehiclesFull = vehicles.takeOverflow();
          if (labelsFull || vehiclesFull) retry.set(localId, [localId, json(data, "GeoJSON", limits.maxGeoJsonBytes), { ...options }]);
          else retry.delete(localId);
          record.bounds = checked.bounds;
          return Object.freeze({ sourceId: record.source, layerIds: Object.freeze([...record.layers]) });
        },
        reportWarning: (message) => {
          assertCurrent();
          const warning = message == null ? null : String(message).trim().slice(0, 400) || null;
          if (entry.warning === warning) return;
          entry.warning = warning;
          this.notify("warning");
        },
        reportError: (message) => {
          assertCurrent();
          this.fail(entry, session, new Error(String(message || "Ошибка источника модуля").slice(0, 400)));
        },
        onMove: (callback) => {
          assertCurrent();
          if (typeof callback !== "function") throw new Error("onMove требует функцию");
          let timer = null;
          const listener = () => {
            clearTimeout(timer);
            timer = setTimeout(() => {
              if (entry.session !== session || session.controller.signal.aborted) return;
              Promise.resolve().then(() => { assertCurrent(); return callback(getView()); }).catch((error) => this.fail(entry, session, error));
            }, limits.moveDebounceMs);
          };
          this.map.on("moveend", listener);
          const range = this.distances?.subscribe(entry.manifest.id, listener);
          const unsubscribe = () => {
            clearTimeout(timer); this.map.off("moveend", listener);
            range?.();
          };
          session.cleanups.push(unsubscribe);
          return unsubscribe;
        },
      });
      session.promise = Promise.resolve().then(() => { assertCurrent(); return entry.factory(context); }).then((cleanup) => {
        if (cleanup !== undefined && typeof cleanup !== "function") throw new Error("Фабрика модуля должна вернуть функцию очистки");
        if (typeof cleanup === "function") {
          if (entry.session !== session || session.controller.signal.aborted) this.cleanupCallback(cleanup);
          else session.cleanups.push(cleanup);
        }
        if (entry.session === session && !session.controller.signal.aborted) { entry.status = "ready"; this.notify(); }
        return this.get(entry.manifest.id);
      }).catch((error) => { this.fail(entry, session, error); return this.get(entry.manifest.id); });
      this.notify();
      return session.promise;
    }

    setMapOccluded(value) {
      const occluded = Boolean(value);
      if (this.disposed || this.mapOccluded === occluded) return;
      this.mapOccluded = occluded;
      const entry = this.entries.get("spb-live");
      for (const source of entry?.session?.sources.values() || []) source.motion?.setOccluded(occluded);
    }

    async setSuspended(value) {
      const suspended = Boolean(value);
      if (this.disposed || this.suspended === suspended) return;
      this.suspended = suspended;
      const work = [];
      for (const entry of this.entries.values()) {
        if (!effectiveEnabled(entry)) continue;
        if (suspended) { this.stop(entry); entry.status = "paused"; }
        else work.push(this.start(entry));
      }
      this.notify();
      await Promise.all(work);
    }

    dispose() {
      if (this.disposed) return;
      this.disposed = true;
      for (const entry of this.entries.values()) { this.stop(entry); entry.status = "disabled"; }
      this.notify();
    }
  }

  root.SloiModules = Object.freeze({ Host, limits });
})(typeof window !== "undefined" ? window : globalThis);
