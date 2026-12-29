"use strict";

const $ = (id) => document.getElementById(id);
const installedVersion = window.AndroidHost?.getAppVersion?.();
if (installedVersion) $("app-version").textContent = "Слои · " + installedVersion;
let data = null;
let selectedPlace = null;
let selectedPlaceNameRequest = null;
let placesUI = null;
let pendingSaveRole = null;
let pendingGeo = null;
let searchSelection = 0;
let visibleSearchCount = 0;
let pendingPlaceCenter = null;
const savedPlacesApi = window.SloiSavedPlaces;
let fallbackStorage;
try { fallbackStorage = localStorage; } catch (_) {}
const appStorage = window.SloiExtensionStorage.create({ native: window.AndroidHost, fallback: fallbackStorage });
const distances = window.SloiLayerDistances.create({ storage: appStorage });
let bookmarkLayer = null;
function bookmarksChanged() {
  if (!bookmarkLayer) return;
  bookmarkLayer.refresh();
  renderQuickBookmarks();
  updateActiveCount();
}
const savedPlaces = savedPlacesApi.create({ storage: appStorage, onChange: bookmarksChanged });
const savedJourneys = window.SloiJourneyBookmarks.create({ storage: appStorage, onChange: bookmarksChanged });
let journeyBookmarks = null;
const transitSearch = window.SloiTransitSearch.create({ getCenter: () => map?.getCenter(), getZoom: () => map?.getZoom() });
let navigationGeneration = 0;
let cameraInputGeneration = 0;
let locationGeneration = 0;
let sceneDataStatus = "OpenStreetMap";
let map = null;
let offlineBasemap = null;
let outsideSavedMap = false;
let basemapWarning = "";
let refreshWorldTheme;
let streetPreview;
let stopNames;
let offlinePlaceState = null;
let offlinePlaceRevision = "";
let searchNeedsRefresh = false;
let routingUI = null;
let transportUI = null;
let searchFromTransport = false;
let vehicleWatch = null;
let transportPresets = null;
let mapReady = false;
let mapTouchActive = false;
let shadowExtensionActive = false;
let shadowRefreshTimer = null;
let shadowFailedView = null;
let shadowRetryAt = 0;
let shadowFailureBounds = null;
let shadowDataRevision = 0;
let acceptedShadowRevision = -1;
let popup = null;
let playbackTimer = null;
let sceneRequestId = 0;
let searchRequestId = 0;
let frameRequestId = 0;
let frameDebounceTimer = null;
let frameWatchdog = null;
let activeSceneId = null;
let pendingScene = null;
let sceneWatchdog = null;
let layerRuntime = null;
let moduleHost = null;
let extensionLoader = null;
let skateUI = null;
let windUI = null;
let activePanel = null;
let sheetOpener = null;
let settingsOpener = null;
let activeSettingsPanel = "settings";
let activeExtensionDetail = null;
let settingsReturnToLayers = false;
const settingsTrail = [];
let sliderFrame = null;
const retainedFrames = new Map();
let styleFrame = null;
let renderedShadowGeometry;
let lastSavedState = null;
let economyMode = false;
try { economyMode = localStorage.getItem("sloi-economy-mode") === "true"; } catch (_) { /* Optional preference. */ }
const customLayers = new Map();
const cityPacks = new Map();
const cityPackControls = new Map();
const viewport = {
  epoch: 0,
  requestId: null,
  timer: null,
  signature: null,
  blockedSignature: null,
  desired: new Map(),
  vectorOnly: false,
  vectorBackup: false,
  pending: new Set(),
  reads: new Map(),
  retry: [],
  failures: new Map(),
  loaded: new Map(),
  pack: null,
  packRevision: null,
  error: null,
};

const elements = {
  loading: $("loading"),
  fatal: $("fatal"),
  fatalMessage: $("fatal-message"),
  regionName: $("region-name"),
  layersButton: $("layers-button"),
  searchButton: $("search-button"),
  activeCount: $("active-count"),
  mode2d: $("mode-2d"),
  mode3d: $("mode-3d"),
  connection: $("connection"),
  recenter: $("recenter"),
  locate: $("locate"),
  compass: $("compass"),
  play: $("play"),
  timeValue: $("time-value"),
  sunValue: $("sun-value"),
  daylightPill: $("daylight-pill"),
  timeRange: $("time-range"),
  scrim: $("scrim"),
  layersSheet: $("layers-sheet"),
  searchSheet: $("search-sheet"),
  closeLayers: $("close-sheet"),
  closeSearch: $("close-search"),
  baseLight: $("base-light"),
  baseDark: $("base-dark"),
  shadowToggle: $("shadow-toggle"),
  shadowOpacity: $("shadow-opacity"),
  shadowOpacityValue: $("shadow-opacity-value"),
  buildingToggle: $("building-toggle"),
  confidenceToggle: $("confidence-toggle"),
  dataStatus: $("data-status"),
  placeForm: $("place-form"),
  placeQuery: $("place-query"),
  placeSubmit: $("place-submit"),
  myLocation: $("my-location"),
  loadCenter: $("load-center"),
  placeStatus: $("place-status"),
  placeResults: $("place-results"),
  cityPackList: $("city-pack-list"),
  layerList: $("active-layer-list"),
  heightLegend: $("height-legend"),
  presetForm: $("preset-form"),
  presetName: $("preset-name"),
  presetList: $("preset-list"),
  presetStatus: $("preset-status"),
  importButton: $("import-layer"),
  importFile: $("layer-file"),
  importStatus: $("import-status"),
  sceneDateLabel: $("scene-date-label"),
  sceneDate: $("scene-date"),
  sceneTimezone: $("scene-timezone"),
  sceneDateForm: $("scene-date-form"),
  sceneRecalculate: $("scene-recalculate"),
  sceneToday: $("scene-today"),
  cancelScene: $("cancel-scene"),
  cancelShadowScene: $("cancel-shadow-scene"),
  shadowStatus: $("shadow-status"),
  economyMode: $("economy-mode"),
  retryFrame: $("retry-frame"),
  timeCard: $("time-card"),
};

$("transport-open").replaceChildren(window.SloiRouteSymbols.create("bus", "ui-icon"));
for (const [id, symbol] of Object.entries({
  "nav-settings": "filters", "settings-back": "back",
  "place-submit": "search", "close-search": "back", "clear-query": "close",
  "my-location": "target", locate: "target", recenter: "place", "close-sheet": "close",
  "skate-add": "skate",
})) $(id).replaceChildren(window.SloiIcons.create(symbol));
for (const [id, symbol] of Object.entries({
  "route-open": "route", "search-button": "search", "layers-button": "layers", "nav-map": "map",
})) $(id).prepend(window.SloiIcons.create(symbol));
for (const [id, symbol] of [["nav-offline", "download"], ["nav-module-settings", "layers"], ["nav-distances", "ruler"], ["nav-vulkan", "map"]]) {
  $(id).prepend(window.SloiIcons.create(symbol));
  $(id).lastElementChild.replaceWith(window.SloiIcons.create("next"));
}

$("retry-map").addEventListener("click", () => location.reload());

function showFatal(message) {
  elements.loading.classList.add("is-hidden");
  elements.fatalMessage.textContent = String(message || "Неизвестная ошибка");
  elements.fatal.classList.add("is-visible");
}

window.SloiApp = {
  refreshExtensions: () => extensionLoader?.refresh(),
  showFatal,
  openGeo(uri) {
    const request = savedPlacesApi.geoIntent(uri);
    if (!request) return false;
    if (mapReady) openGeoRequest(request); else pendingGeo = request;
    return true;
  },
  closeTransientUi() {
    if (!$("settings-page").hidden) { backSettingsPage(); return true; }
    if (activePanel === "layers") { closeSheet(); return true; }
    if (vehicleWatch?.back()) return true;
    if (skateUI?.back() || windUI?.back()) return true;
    if (journeyBookmarks?.back()) return true;
    if (backFromPlace()) return true;
    if (popup) { popup.remove(); popup = null; return true; }
    if (transportUI?.isOpen()) { transportUI.back(); return true; }
    if (routingUI?.isOpen?.()) {
      if (routingUI.back) routingUI.back(); else routingUI.close();
      return true;
    }
    if (activePanel) {
      closeSheet();
      return true;
    }
    return false;
  },
};

offlineBasemap = window.SloiOfflineBasemap.install({
  host: window.AndroidHost, getMap: () => map, document, callbacks: window.SloiApp,
  formatBytes,
  onPreview: (record, online) => streetPreview?.setRecord(record, online),
  onUseChange() {
    if (mapReady) {
      updateBuildingVisibility();
      const color = buildingColors();
      for (const ids of [sceneLayers, ...viewportLayers()]) setPaintIfChanged(ids.extrusion, "fill-extrusion-color", color.roof);
      scheduleViewportTiles();
    }
  },
  onCoverage(outside) {
    if (outsideSavedMap === outside) return;
    outsideSavedMap = outside; showBasemapStatus(basemapWarning);
  },
  onAreaChanged() {
    shadowDataRevision++;
    if (pendingScene?.background) cancelSceneLoad("");
    if (mapReady) wakeShadowViewport();
  },
  onLocate(bounds) {
    closeSheet(false); leavePlaceSurface(); cancelPendingLocation();
    window.SloiMapCamera.fitBounds(map, bounds, { padding: { left: 28, right: 28, top: 60, bottom: 95 }, maxZoom: 18 });
  },
});

if (typeof maplibregl === "undefined") {
  showFatal("В APK отсутствует MapLibre");
  throw new Error("MapLibre is missing");
}

let frames = [];
let defaultFrame = 0;
const layerSettings = window.SloiLayerSettings;
const layerLibrary = new window.SloiLayerLibrary.Library();
const layerControls = new Map();
for (const layer of layerSettings.registry) layerControls.set(layer.id, createLayerControls(layer));

function createExtensionSwitch(name, onChange) {
  const label = document.createElement("label"); label.className = "switch";
  const toggle = document.createElement("input"); toggle.type = "checkbox";
  toggle.setAttribute("aria-label", name);
  toggle.addEventListener("change", () => onChange(toggle.checked));
  label.append(toggle, document.createElement("span"));
  return { label, toggle };
}

function createExtensionDetail(id, title, onChange) {
  const detail = document.createElement("section");
  detail.dataset.extensionDetail = id;
  detail.dataset.title = title;
  detail.hidden = true;
  const heading = document.createElement("div"); heading.className = "extension-enable";
  const caption = document.createElement("span"); caption.textContent = "Показывать на карте";
  const { label, toggle } = createExtensionSwitch("Показывать на карте", onChange);
  heading.append(caption, label);
  detail.append(heading);
  if (distances.supports(id) && !id.startsWith("custom-")) {
    detail.append(distances.control(id, id === "buildings" ? "Скрывать объём при отдалении" : "Скрывать при отдалении"));
  }
  $("panel-extension-detail").append(detail);
  return { detail, detailToggle: toggle };
}

function extensionLink(title, detail, directory = false) {
  const button = document.createElement("button"); button.type = "button";
  button.className = directory ? "settings-link" : "extension-row-title";
  button.dataset.extensionOpen = detail.dataset.extensionDetail;
  button.setAttribute("aria-controls", "panel-extension-detail");
  const id = button.dataset.extensionOpen;
  const glyph = document.createElement("span"); glyph.className = "extension-glyph";
  const symbols = { "spb-bus": "route", buildings: "buildings", shadows: "shadows",
    bookmarks: "bookmark", wind: "wind", skate: "skate" };
  glyph.append(id === "spb-live" || id === "spb-metro" ? window.SloiTransportSymbols.create(id === "spb-live" ? "bus" : "metro")
    : window.SloiIcons.create(symbols[id] || (id.endsWith("spb-drinking-water") ? "water" : "layers")));
  const caption = document.createElement("span"); caption.textContent = title;
  button.append(glyph, caption);
  if (directory) button.append(window.SloiIcons.create("next"));
  button.addEventListener("click", () => openSettingsPage("extension-detail", {
    detail, opener: button, fromLayers: button.closest("#layers-sheet") !== null,
  }));
  return button;
}

function createLayerControls(layer) {
  const prefix = { shadows: "shadow", buildings: "building", sun: "sun" }[layer.id] || layer.id;
  let card = elements.layerList.querySelector(`[data-layer="${layer.id}"]`);
  if (!card) {
    card = document.createElement("div");
    card.className = "layer-card has-control";
    card.dataset.layer = layer.id;
    card.innerHTML = '<div class="layer-icon" aria-hidden="true"></div><div class="layer-copy"><strong></strong><span></span></div>'
      + '<label class="switch"><input type="checkbox"><span></span></label>'
      + '<div class="layer-options"><div class="range-row"><input class="opacity-range" type="range" step="1"><output></output></div><div class="layer-order"></div></div>';
    card.querySelector(".layer-icon").textContent = layer.id === "sun" ? "☀" : "◇";
    const source = card.querySelector(".layer-copy span");
    source.id = `${prefix}-source`;
    source.textContent = layer.source;
    const toggle = card.querySelector(".switch input");
    toggle.id = `${prefix}-toggle`;
    card.querySelector(".switch").setAttribute("aria-label", `Показывать ${layer.title}`);
    const opacity = card.querySelector(".opacity-range");
    opacity.id = `${prefix}-opacity`;
    opacity.setAttribute("aria-label", `Прозрачность слоя ${layer.title}`);
    card.querySelector("output").id = `${prefix}-opacity-value`;
    card.querySelector("output").htmlFor = opacity.id;
    elements.layerList.append(card);
  }
  const order = card.querySelector(".layer-order");
  card.querySelector(".layer-copy strong").textContent = layer.title;
  $(`${prefix}-opacity`).min = String(layer.min * 100);
  $(`${prefix}-opacity`).max = String(layer.max * 100);
  const up = document.createElement("button");
  const down = document.createElement("button");
  up.type = down.type = "button";
  up.textContent = "↑ Выше";
  down.textContent = "↓ Ниже";
  up.setAttribute("aria-label", `${layer.title}: выше`);
  down.setAttribute("aria-label", `${layer.title}: ниже`);
  up.addEventListener("click", () => moveLayerGroup(layer.id, 1));
  down.addEventListener("click", () => moveLayerGroup(layer.id, -1));
  order.append(up, down);
  const controls = {
    card, up, down, toggle: $(`${prefix}-toggle`),
    opacity: $(`${prefix}-opacity`), output: $(`${prefix}-opacity-value`),
  };
  const setEnabled = (enabled) => {
    if (layer.custom) {
      state.customLayers[layer.id] = { ...settingsForLayer(layer), enabled };
    } else state[layer.id] = enabled;
    haptic();
    applyMapState();
    if (layer.id === "buildings") scheduleViewportTiles();
  };
  controls.toggle.addEventListener("change", () => setEnabled(controls.toggle.checked));
  card.hidden = ["shadows", "sun"].includes(layer.id);
  if (!card.hidden) {
    const { detail, detailToggle } = createExtensionDetail(layer.id, layer.title, setEnabled);
    controls.detail = detail;
    controls.detailToggle = detailToggle;
    detail.dataset.layerSettings = layer.id;
    const description = document.createElement("p"); description.className = "extension-description";
    description.textContent = layer.source;
    const options = card.querySelector(".layer-options");
    const opacityCaption = document.createElement("label"); opacityCaption.className = "section-label";
    opacityCaption.htmlFor = controls.opacity.id; opacityCaption.textContent = "Прозрачность";
    options.prepend(opacityCaption);
    detail.append(description, options);
    const toggleLabel = controls.toggle.parentElement;
    controls.toggle.setAttribute("aria-label", toggleLabel.getAttribute("aria-label") || `Показывать ${layer.title}`);
    card.className = "layer-card extension-row";
    card.replaceChildren(extensionLink(layer.title, detail), toggleLabel);
  }
  controls.opacity.addEventListener("input", () => {
    const opacity = Number(controls.opacity.value) / 100;
    if (layer.custom) state.customLayers[layer.id] = { ...settingsForLayer(layer), opacity };
    else state[layer.opacityKey] = opacity;
    scheduleMapState();
  });
  return controls;
}

function customDescriptor(entry) {
  const meta = entry.extension;
  const source = meta ? [meta.description, meta.attribution, meta.license, meta.revision && `Ревизия ${meta.revision}`]
    .filter(Boolean).join(" · ")
    : `Локальный GeoJSON · ${entry.featureCount} объектов`;
  return { id: entry.id, title: entry.name, source, custom: true, min: .1, max: 1 };
}

function allLayers() {
  return [...layerSettings.registry, ...[...customLayers.values()].map(customDescriptor)];
}

function settingsForLayer(layer) {
  return layer.custom ? state.customLayers[layer.id] || { enabled: false, opacity: .7 }
    : { enabled: state[layer.id], opacity: state[layer.opacityKey] };
}

function currentLayerOrder() {
  const ids = allLayers().map((layer) => layer.id);
  return [...new Set([...state.layerOrder.filter((id) => ids.includes(id)), ...ids])];
}

function stateOptions() {
  return { defaultFrame, frameCount: frames.length, frameLabels: frames.map((frame) => frame.label) };
}

function loadState() {
  try {
    const saved = JSON.parse(localStorage.getItem("sloi-map-state") || "{}");
    const normalized = layerSettings.normalizeState({ mode: "2d", ...saved }, stateOptions());
    if (localStorage.getItem("sloi-building-transparency-v1") !== "done") {
      normalized.buildingOpacity = Math.min(normalized.buildingOpacity, .65);
      // Write the migrated value first so a completed marker cannot retain an
      // old opaque value. Later opacity changes remain the user's preference.
      try {
        localStorage.setItem("sloi-map-state", JSON.stringify(normalized));
        localStorage.setItem("sloi-building-transparency-v1", "done");
      } catch (error) { console.warn("Could not persist building transparency", error); }
    }
    return normalized;
  } catch (error) {
    console.warn("Could not restore state", error);
    return layerSettings.normalizeState({ mode: "2d" }, stateOptions());
  }
}

const state = loadState();
// Optional calculations are enabled by extensions, never by legacy demo state.
state.shadows = false;
state.sun = false;
let savedCamera = null;
try { savedCamera = window.SloiMapCamera.load(localStorage); } catch (_) { /* Map works without storage. */ }
if (!savedCamera) state.mode = "2d";
let storedPitch = state.mode === "3d" ? (savedCamera?.pitch || 56) : 0;
try {
  const savedPitch = JSON.parse(localStorage.getItem("sloi-pitch-angle"));
  if (state.mode === "3d" && typeof savedPitch === "number" && savedPitch > 0 && savedPitch <= 60) storedPitch = savedPitch;
} catch (_) {}
const pitchController = window.SloiMapCamera.createPitchController(storedPitch);
let themePreference = "system";
try { themePreference = localStorage.getItem("sloi-theme") || "system"; } catch (_) {}
const systemTheme = window.matchMedia("(prefers-color-scheme: dark)");
function applyTheme() {
  let prefersDark = systemTheme.matches;
  try { if (window.AndroidHost?.isDarkTheme) prefersDark = window.AndroidHost.isDarkTheme(); } catch (_) {}
  const dark = themePreference === "dark" || (themePreference === "system" && prefersDark);
  const themeChanged = document.documentElement.dataset.theme !== (dark ? "dark" : "light");
  document.documentElement.dataset.theme = dark ? "dark" : "light";
  state.basemap = dark ? "dark" : "light";
  document.querySelector('meta[name="theme-color"]').content = dark ? "#1e2127" : "#ffffff";
  for (const button of document.querySelectorAll("#theme-options button")) button.setAttribute("aria-pressed", String(button.dataset.theme === themePreference));
  try { window.AndroidHost?.setSystemBarTheme?.(dark); } catch (_) {}
  if (mapReady) applyMapState();
  if (mapReady && themeChanged && moduleHost) {
    routingUI?.updateTheme();
    if (moduleHost.entries.has("spb-metro") && moduleHost.get("spb-metro").enabled) {
      // Locally rasterized text halos follow the basemap without moving it.
      moduleHost.refresh("spb-metro").catch(error => console.debug("Transit theme refresh", error));
    }
  }
}
systemTheme.addEventListener("change", applyTheme);
applyTheme();

const moduleCards = new Map();
function renderModules(snapshots, change) {
  stopNames?.hideFor("line", snapshots.some(m => m.id === "spb-bus" && (m.status === "loading" || m.status === "ready")));
  const statuses = { disabled: "Выключен", loading: "Загрузка…", ready: "На карте", paused: "Приостановлен", error: "Не удалось загрузить" };
  for (const module of snapshots) {
    if (module.example) continue;
    let controls = moduleCards.get(module.id);
    if (!controls) {
      const card = document.createElement("section");
      card.className = "module-card extension-row";
      card.dataset.module = module.id;
      const setEnabled = enabled => enabled ? moduleHost.enable(module.id) : moduleHost.disable(module.id);
      const { label: toggleLabel, toggle } = createExtensionSwitch(`Модуль ${module.title}`, setEnabled);
      const { detail, detailToggle } = createExtensionDetail(module.id, module.title, setEnabled);
      detail.className = "module-configuration";
      detail.dataset.moduleSettings = module.id;
      const status = document.createElement("p"); status.className = "module-status"; status.setAttribute("role", "status");
      const settingsStatus = document.createElement("p"); settingsStatus.className = "module-status";
      settingsStatus.setAttribute("role", "status");
      const form = document.createElement("form"); form.className = "module-settings";
      const fields = new Map();
      for (const spec of window.SloiNativeShadows?.controls[module.id] || window.SloiMetro?.controls[module.id] || window.SloiLiveTransport?.controls[module.id] || window.SloiBundledModules.controls[module.id] || []) {
        const label = document.createElement("label"); label.textContent = spec.label;
        if (spec.type === "checkbox") label.className = "module-option-flag";
        const input = document.createElement(spec.type === "select" ? "select" : "input");
        input.setAttribute("aria-label", `${module.title}: ${spec.label}`);
        if (spec.type === "select") for (const choice of spec.options) {
          const option = document.createElement("option"); option.value = String(choice.value); option.textContent = choice.label; input.append(option);
        } else input.type = spec.type;
        for (const key of ["min", "max", "step", "maxLength"]) if (spec[key] !== undefined) input[key] = spec[key];
        if (spec.type !== "checkbox") input.value = String(module.settings[spec.key]); else input.checked = module.settings[spec.key];
        fields.set(spec.key, input); label.append(input); form.append(label);
      }
      const apply = document.createElement("button"); apply.type = "submit"; apply.className = "secondary-button"; apply.textContent = "Применить";
      form.append(apply);
      form.hidden = fields.size === 0;
      form.addEventListener("submit", async (event) => {
        event.preventDefault();
        const patch = {};
        for (const [key, input] of fields) patch[key] = typeof module.settings[key] === "boolean" ? input.checked : typeof module.settings[key] === "number" ? Number(input.value) : input.value;
        try {
          if (module.id === "spb-live") { patch.routes = ""; transportPresets?.clearActive(); }
          if (module.id === "spb-bus") {
            const current = moduleHost.get(module.id).settings;
            const normalize = window.SloiBundledModules.normalizeRouteNumber;
            if (patch.transportType !== current.transportType || normalize(patch.route) !== normalize(current.route)) patch.routeId = "";
          }
          await moduleHost.configure(module.id, patch);
        } catch (error) {
          settingsStatus.textContent = error.message;
          settingsStatus.hidden = false;
          settingsStatus.classList.add("is-error");
        }
      });
      const retry = document.createElement("button"); retry.type = "button"; retry.className = "secondary-button"; retry.textContent = "Повторить";
      retry.addEventListener("click", () => moduleHost.enable(module.id));
      const locate = document.createElement("button"); locate.type = "button"; locate.className = "secondary-button"; locate.textContent = "На карте";
      locate.setAttribute("aria-label", `Показать модуль ${module.title} на карте`);
      locate.addEventListener("click", () => {
        const bounds = moduleHost.get(module.id).bounds;
        if (!bounds) return;
        closeSheet();
        window.SloiMapCamera.fitBounds(map, bounds, { padding: 100, maxZoom: 16, duration: 500,
          eventData: { sloiOverview: module.id } });
      });
      const actions = document.createElement("div"); actions.className = "extension-actions";
      actions.append(retry, locate);
      detail.append(settingsStatus, form, actions);
      $("module-settings-list").append(extensionLink(module.title, detail, true));
      card.append(extensionLink(module.title, detail), toggleLabel, status);
      $("module-list").append(card);
      if (["spb-metro", "spb-live"].includes(module.id)) {
        const browse = document.createElement("button"); browse.type = "button"; browse.className = "secondary-button";
        browse.textContent = module.id === "spb-metro" ? "Линии метро" : "Наборы транспорта";
        browse.addEventListener("click", () => {
          if (module.id === "spb-metro") transportUI?.open("metro");
          else openTransportPresets();
        });
        actions.append(browse);
      }
      if (module.id === "shadows") {
        const refresh = document.createElement("button");
        refresh.type = "button"; refresh.className = "secondary-button"; refresh.dataset.shadowRefresh = "";
        refresh.textContent = "Обновить тени";
        refresh.addEventListener("click", async () => {
          try {
            if (!moduleHost.get("shadows").enabled) await moduleHost.enable("shadows");
            acceptedShadowRevision = -1;
            wakeShadowViewport();
          } catch (error) { setShadowStatus(error.message, true); }
        });
        actions.append(refresh, elements.cancelShadowScene);
      }
      controls = { card, detail, toggle, detailToggle, status, settingsStatus, retry, locate, fields, settingsSignature: JSON.stringify(module.settings) };
      moduleCards.set(module.id, controls);
    }
    controls.toggle.checked = controls.detailToggle.checked = module.enabled;
    if (module.id === "skate") $("skate-add").hidden = !module.enabled || module.status !== "ready";
    controls.card.dataset.status = module.status;
    const liveShadowStatus = module.id === "shadows" && module.enabled && shadowExtensionActive;
    const shadowMessage = liveShadowStatus ? elements.shadowStatus.textContent : "";
    const shadowError = Boolean(shadowMessage && elements.shadowStatus.classList.contains("is-error"));
    const statusError = module.status === "error" || shadowError;
    const shortStatus = liveShadowStatus ? shortShadowStatus(shadowMessage, shadowError)
      : statusError ? statuses.error : module.status === "loading" ? statuses.loading : "";
    controls.status.textContent = shortStatus;
    controls.status.hidden = !shortStatus;
    controls.status.classList.toggle("is-error", statusError);
    controls.settingsStatus.textContent = module.error || module.warning || module.storageWarning || shadowMessage || statuses[module.status];
    controls.settingsStatus.classList.toggle("is-error", statusError);
    controls.retry.hidden = module.status !== "error";
    controls.locate.hidden = module.status !== "ready" || !module.bounds;
    const settingsSignature = JSON.stringify(module.settings);
    if (controls.settingsSignature !== settingsSignature) {
      if (module.id === "wind") windUI?.sync(module.settings);
      for (const [key, input] of controls.fields) {
        if (input.type === "checkbox") input.checked = module.settings[key]; else input.value = String(module.settings[key]);
      }
      controls.settingsSignature = settingsSignature;
    }
  }
  updateActiveCount(snapshots);
  if (change === "warning") transportUI?.refreshStatus();
  else transportUI?.refresh();
}

function renderDistanceSettings() {
  distances.render($("distance-settings"), id => !window.SloiExtensionLoader.ids.includes(id) || moduleCards.has(id));
}

function beginMapTool() {
  leavePlaceSurface(); cancelPendingLocation(); transportUI?.close();
  closeSheet(false); routingUI?.close(); cancelSearch();
}

function nearbyBuildings(grid) {
  const bounds = { west: grid.lng - grid.width * grid.dx / 2, east: grid.lng + grid.width * grid.dx / 2,
    south: grid.lat - grid.height * grid.dy / 2, north: grid.lat + grid.height * grid.dy / 2 };
  const batches = [];
  for (const entry of viewport.loaded.values()) {
    if (entry.features && boundsIntersect(entry.bounds, bounds)) batches.push(entry.features);
  }
  if (!batches.length && data?.buildings.features.length) {
    const [[west, south], [east, north]] = data.region.bounds;
    if (boundsIntersect(bounds, { west, south, east, north })) batches.push(data.buildings.features);
  }
  return batches;
}

async function mountExtension(id, base) {
  if (id === "skate") {
    skateUI = window.SloiSkate.install({ map, host: moduleHost, storage: appStorage,
      begin() {
        windUI?.back(); beginMapTool();
        document.body.classList.add("skate-active");
        setLayerVisibility("selected-location", false);
      },
      finish() {
        document.body.classList.remove("skate-active");
        setLayerVisibility("selected-location", !routingUI?.isActive());
        if (pendingGeo) {
          const request = pendingGeo; pendingGeo = null;
          openGeoRequest(request);
        }
        extensionLoader?.refresh();
      },
    });
    skateUI.mount(moduleCards.get(id).detail);
  } else if (id === "wind") {
    windUI = window.SloiWind.install({ map, host: moduleHost, storage: appStorage, base, distances,
      scale: buildingScale, economy: () => economyMode, localFeatures: nearbyBuildings, scheduleGeometry: scheduleViewportTiles,
      begin: beginMapTool,
      settings: () => openSettingsPage("extension-detail", { detail: moduleCards.get(id).detail, opener: $("wind-chip") }),
    });
    windUI.mount(moduleCards.get(id).detail);
  }
  await moduleHost.restore(id);
  if (activeSettingsPanel === "distances") renderDistanceSettings();
}

function unmountExtension(id, replacing) {
  const controls = moduleCards.get(id);
  if (!controls) { moduleHost.unregister(id, replacing); return; }
  if (controls && controls.detail === activeExtensionDetail) backSettingsPage();
  moduleHost.unregister(id, replacing);
  if (id === "skate") {
    $("skate-add").hidden = true;
    skateUI?.dispose(); skateUI = null;
  }
  if (id === "wind") { windUI?.dispose(); windUI = null; }
  controls?.detail.remove(); controls?.card.remove();
  $("module-settings-list").querySelector('[data-extension-open="' + id + '"]')?.remove();
  moduleCards.delete(id);
  if (activeSettingsPanel === "distances") renderDistanceSettings();
}

function initializeModules() {
  const storage = appStorage;
  const getWatchedVehicle = () => vehicleWatch?.watchedVehicle();
  moduleHost = new window.SloiModules.Host({ map, storage, distances, onChange: renderModules, deferred: window.SloiExtensionLoader.ids,
    anchor: "route-lines-anchor", pointAnchor: "transport-icons-anchor", vehicleAnchor: "route-points-anchor",
    getWatchedVehicle, onVehicleFrame: (source, frame) => vehicleWatch?.updateVehicleFrame(source, frame),
    services: { shadows: activateShadowExtension } });
  moduleHost.setMapOccluded(!$("settings-page").hidden);
  window.SloiBundledModules.register(moduleHost);
  window.SloiLiveTransport?.register(moduleHost, {
    getWatchedVehicle, onWatchedPosition: position => vehicleWatch?.updatePosition(position),
    onJourneyPositions: positions => routingUI?.setJourneyPositions(positions),
  });
  window.SloiMetro?.register(moduleHost);
  window.SloiNativeShadows.register(moduleHost);
  transportPresets = window.SloiTransportPresets.create({ storage,
    onSelect: async (routes, { isCurrent }) => {
      const snapshot = await moduleHost.configure("spb-live", { routes: routes === null ? "" : JSON.stringify(routes), route: "" });
      if (!isCurrent()) return;
      const result = snapshot.enabled ? snapshot : await moduleHost.enable("spb-live");
      if (isCurrent() && result.status === "error") throw new Error(result.error || "Не удалось открыть транспорт");
    },
  });
  vehicleWatch = window.SloiVehicleWatch.install(map);
  transportUI = window.SloiTransportUI.install({ map, distances, vehicleWatch, host: moduleHost, presets: transportPresets, editor: $("transport-presets-editor"),
    onSearch() {
      openSheet("search", { focusSearch: true });
      searchFromTransport = true;
      elements.placeQuery.placeholder = "Номер маршрута или остановка";
      elements.placeQuery.select();
    },
    recentRoutes: () => searchHistory.list().filter(item => item.kind === "transport" && item.routeId).slice(0, 6),
    onRecentRoute: entry => openTransportRoute({
      id: entry.routeId, type: entry.transportType, number: entry.number,
      direction: entry.direction, stopId: entry.stopId,
    }, "", () => transportUI.open()),
    onOpen: () => { leavePlaceSurface(); cancelPendingLocation(); closeSheet(false); routingUI?.close(); cancelSearch(); $("transport-open").setAttribute("aria-expanded", "true"); },
    onOpenRoute() {
      leavePlaceSurface(); routingUI?.close(); routingUI?.clear();
      closeSheet(false); cancelSearch(); invalidateLocation();
      const stamp = cameraInputGeneration;
      return () => cameraInputGeneration === stamp;
    },
    onClose: () => { $("transport-open").setAttribute("aria-expanded", "false"); },
    onEditPresets: (create = false) => {
      const liveDetails = moduleCards.get("spb-live")?.detail;
      if (liveDetails) openSettingsPage("extension-detail", { detail: liveDetails, opener: $("transport-open") });
      openTransportPresets(create);
    },
  });
  moduleHost.restore();
  $("skate-add").addEventListener("click", () => skateUI?.add());
  extensionLoader = window.SloiExtensionLoader.create({
    native: window.AndroidHost, mount: mountExtension, unmount: unmountExtension,
    busy: id => id === "skate" && skateUI?.active(),
    report(text) {
      const warning = $("extension-package-warning");
      warning.textContent = text; warning.hidden = !text;
    },
  });
  extensionLoader.refresh();
}
let shadowWasEnabled = state.shadows;
let presets = loadPresets();
let libraryLoaded = false;
let importBusy = false;

function setImportStatus(message, isError = false) {
  elements.importStatus.textContent = message;
  elements.importStatus.classList.toggle("is-error", isError);
}

function setImportBusy(busy) {
  importBusy = busy;
  elements.importButton.disabled = busy || !libraryLoaded || !mapReady;
  const water = customLayers.get(window.SloiDataExtension.storageId("spb-drinking-water"))?.extension;
  $("install-water").disabled = elements.importButton.disabled;
  $("install-water").textContent = water ? "Обновить" : "Установить";
  $("extension-catalog").hidden = Boolean(water?.revision);
}

async function restoreCustomLayers() {
  try {
    const result = await layerLibrary.load();
    for (const entry of result.entries) {
      if (typeof entry.enabled === "boolean" && Number.isFinite(entry.opacity)) {
        state.customLayers[entry.id] = { enabled: entry.enabled, opacity: entry.opacity };
      }
      attachCustomLayer(entry);
    }
    if (result.warnings.length) setImportStatus(result.warnings.join(". "), true);
    applyMapState();
  } catch (error) {
    setImportStatus(`Не удалось открыть библиотеку: ${error.message}`, true);
  } finally {
    libraryLoaded = true;
    reconcileCustomSettings();
    applyMapState();
    setImportBusy(false);
  }
}

function reconcileCustomSettings() {
  if (!libraryLoaded) return;
  state.customLayers = Object.fromEntries(Object.entries(state.customLayers)
    .filter(([id]) => customLayers.has(id)));
  state.layerOrder = currentLayerOrder();
}

function attachCustomLayer(entry) {
  const checked = entry.bounds && Number.isInteger(entry.featureCount)
    ? { data: entry.data, bounds: entry.bounds, featureCount: entry.featureCount }
    : window.SloiLayerRuntime.validateGeoJson(entry.data);
  const record = { ...entry, bounds: checked.bounds, featureCount: checked.featureCount };
  const style = window.SloiLayerRuntime.geoJsonStyle(entry.id, entry.color);
  const previous = layerControls.get(entry.id);
  previous?.detach();
  function removeSource() {
    for (const spec of style.layers) {
      if (map.getLayer(spec.id)) map.removeLayer(spec.id);
    }
    if (map.getSource(style.sourceId)) map.removeSource(style.sourceId);
  }
  // Packages already have a zoom rule. Plain GeoJSON can be hidden
  // on a scale change without unloading or re-parsing its source.
  const inRange = () => Boolean(record.extension) || distances.visible(entry.id) !== false;
  for (const binding of style.bindings) binding.visible = inRange;
  customLayers.set(entry.id, record);
  const descriptor = customDescriptor(record);
  layerRuntime.register({
    ...descriptor, dataType: "geojson", sourceLabel: descriptor.source,
    mapLayers: () => {
      if (!settingsForLayer(descriptor).enabled) {
        removeSource();
        return [];
      }
      if (!map.getSource(style.sourceId)) {
        map.addSource(style.sourceId, { type: "geojson", data: checked.data,
          ...(entry.extension ? { attribution: window.SloiDataExtension.attributionHtml(entry.extension) } : {}) });
        for (const spec of style.layers) {
          map.addLayer(spec, "selected-location");
        }
      }
      return style.bindings;
    },
    getSettings: () => settingsForLayer(descriptor),
    apply: () => {
      const color = customLayers.get(entry.id).color;
      window.SloiDataExtension.applyToMap(map, style.layers, record.extension);
      for (const spec of style.layers) {
        const property = { fill: "fill-color", line: "line-color", circle: "circle-color" }[spec.type];
        setPaintIfChanged(spec.id, property, color);
      }
    },
  });
  const controls = createLayerControls(descriptor);
  layerControls.set(entry.id, controls);
  if (!record.extension) {
    controls.detail.querySelector(".extension-enable").after(distances.control(entry.id, "Скрывать при отдалении"));
    record.releaseDistance = distances.subscribe(entry.id, () => {
      if (settingsForLayer(descriptor).enabled) for (const spec of style.layers) setLayerVisibility(spec.id, inRange());
    });
  }
  controls.detach = () => {
    record.releaseDistance?.();
    layerRuntime.unregister(entry.id);
    removeSource();
    controls.card.remove();
    controls.detail.remove();
    if (popup) { popup.remove(); popup = null; }
  };
  controls.directoryLink = extensionLink(entry.name, controls.detail, true);
  if (previous) previous.directoryLink.replaceWith(controls.directoryLink);
  else $("installed-data-layers").append(controls.directoryLink);
  if (record.extension) {
    controls.detail.append(window.SloiDataExtension.controls(record.extension, async settings => {
      await layerLibrary.updateExtensionSettings(entry.id, settings);
      if (customLayers.get(entry.id) !== record) return;
      Object.assign(record.extension, settings);
      detailStatus.hidden = true;
      applyMapState();
    }));
  }
  const actions = document.createElement("div");
  actions.className = "extension-actions";
  const detailStatus = document.createElement("p");
  detailStatus.className = "module-status is-error";
  detailStatus.setAttribute("role", "status");
  detailStatus.hidden = true;
  const locate = document.createElement("button");
  locate.type = "button";
  locate.className = "secondary-button";
  locate.textContent = "На карте";
  locate.setAttribute("aria-label", `Показать слой ${entry.name} на карте`);
  locate.addEventListener("click", () => {
    const center = map.getCenter().toArray();
    const target = record.extension && window.SloiDataExtension.nearestVisiblePoint(record, center);
    if (record.extension && !target) {
      detailStatus.textContent = "С этим фильтром нет объектов";
      detailStatus.hidden = false;
      return;
    }
    detailStatus.hidden = true;
    state.customLayers[entry.id] = { ...settingsForLayer(descriptor), enabled: true };
    applyMapState();
    closeSheet();
    focusDataLayer(record, target);
  });
  const remove = document.createElement("button");
  remove.type = "button";
  remove.className = "secondary-button";
  remove.textContent = "Удалить";
  remove.setAttribute("aria-label", `Удалить слой ${entry.name}`);
  remove.addEventListener("click", async () => {
    remove.disabled = true;
    try {
      await layerLibrary.remove(entry.id);
      controls.detach();
      try { distances.set(entry.id, 0); } catch (error) { console.warn(error.message); }
      customLayers.delete(entry.id);
      controls.directoryLink.remove();
      setImportBusy(importBusy);
      layerControls.delete(entry.id);
      delete state.customLayers[entry.id];
      state.layerOrder = state.layerOrder.filter((id) => id !== entry.id);
      applyMapState();
      setImportStatus(`Слой «${entry.name}» удалён.`);
      if (activeExtensionDetail === controls.detail && !$("settings-page").hidden) backSettingsPage();
    } catch (error) {
      remove.disabled = false;
      setImportStatus(error.message, true);
      detailStatus.textContent = error.message;
      detailStatus.hidden = false;
    }
  });
  actions.append(locate, remove);
  controls.detail.append(actions, detailStatus);
  if (previous?.detail === activeExtensionDetail) showSettingsPanel("extension-detail", { detail: controls.detail });
}

// On the first frame after a pan MapLibre can hit the bus line while its
// stop sprites are still waiting for placement. Resolve that tap against
// the same loaded geometry, without drawing an extra circle under the icon.
function routeStopAt(line, point) {
  if (line?.source !== "module-spb-bus:route-source" || line.properties.kind !== "route") return null;
  const icon = map.getLayer("module-spb-bus:route-point-icon");
  if (!icon || map.getZoom() < icon.minzoom || map.getLayoutProperty(icon.id, "visibility") === "none") return null;
  let nearest = null, distance = 12;
  for (const candidate of map.querySourceFeatures(line.source, { filter: ["==", ["get", "kind"], "stop"] })) {
    if (candidate.geometry.type !== "Point") continue;
    const pixels = map.project(candidate.geometry.coordinates).dist(point);
    if (pixels < distance) {
      nearest = { source: line.source, geometry: candidate.geometry, properties: candidate.properties };
      distance = pixels;
    }
  }
  return nearest;
}

function bindPopupDistance(opened, id) {
  if (!distances.supports(id)) return;
  const release = distances.subscribe(id, visible => { if (visible === false) opened.remove(); });
  opened.once("close", release);
}

function showCustomPopup(event) {
  if (routingUI?.isPicking?.() || placesUI?.isPicking()) return;
  const feature = event.features?.[0];
  if (!feature) return;
  const properties = feature.properties || {};
  const vehicle = properties.kind === "vehicle" && feature.source?.startsWith("module-spb-live:");
  const officialStop = properties.kind === "stop" && feature.source === "module-spb-bus:route-source";
  const isStop = feature.geometry?.type === "Point" && (officialStop
    || (properties.kind === "bus_stop" && feature.source === "stop-names"));
  const isStation = properties.kind === "metro_station" && feature.source === "module-spb-metro:stations-source";
  const content = document.createElement("div");
  content.className = "building-popup";
  placesUI?.close();
  const heading = document.createElement("strong");
  heading.textContent = isStop ? window.SloiStopRoutes.displayName(properties.name) || "Остановка" : String(properties.name || "Объект слоя");
  if (vehicle || isStop || isStation) {
    const type = vehicle ? properties.vehicleType : isStation ? "metro-plain" : properties.transportType;
    const badge = document.createElement("i");
    badge.className = "transport-popup-symbol";
    badge.append(window.SloiRouteSymbols.create(type, "ui-icon") || window.SloiIcons.create("stop"));
    const color = window.SloiLiveTransport.types[type]?.color;
    if (color) badge.style.setProperty("--route-color", color);
    heading.prepend(badge);
    heading.className = "transport-popup-name";
  }
  content.append(heading);
  if (isStop) {
    content.classList.add("stop-popup");
  } else if (["vehicle", "metro_station", "metro_entrance", "metro_line", "bus_stop", "stop"].includes(properties.kind)) {
    for (const key of ["detail", "statusText"]) {
      if (!properties[key]) continue;
      const row = document.createElement("span");
      if (vehicle && key === "detail") row.className = "vehicle-identity";
      row.textContent = String(properties[key]);
      content.append(row);
    }
  } else {
    for (const [key, value] of Object.entries(properties).filter(([key]) => key !== "name").slice(0, 8)) {
      const row = document.createElement("span");
      row.textContent = `${key}: ${value}`;
      content.append(row);
    }
  }
  popup?.remove();
  const anchor = feature.geometry?.type === "Point" ? feature.geometry.coordinates : event.lngLat;
  const opened = popup = new maplibregl.Popup({ offset: 12, closeOnMove: vehicle && routingUI?.isGuiding() })
    .setLngLat(anchor).setDOMContent(content).addTo(map);
  opened.getElement().querySelector(".maplibregl-popup-close-button")?.setAttribute("aria-label", "Закрыть карточку");
  if (!event.selectedStop) {
    const source = feature.source || "";
    const owner = /^module-([a-z0-9-]+):/.exec(source)?.[1] || source.replace(/-source$/, "");
    bindPopupDistance(opened, owner);
  }
  if (vehicle) {
    opened.addClassName("vehicle-popup");
    if (vehicleWatch && properties.vehicleId && properties.route) {
      vehicleWatch.addAction(content, properties, opened);
      window.SloiMapCamera.fitStopPopup(map, opened);
    }
  }
  if (vehicle && !routingUI?.isGuiding() && properties.routeId && properties.route) {
    const link = document.createElement("button");
    link.className = "primary-button popup-route"; link.type = "button"; link.dataset.openRoute = properties.routeId;
    link.textContent = "Маршрут " + properties.route;
    link.addEventListener("click", () => openTransportRoute({
      id: properties.routeId, type: properties.vehicleType, number: properties.route, direction: properties.routeDirection,
    }));
    content.append(link);
  } else if (feature.geometry?.type === "Point" && properties.kind !== "vehicle") {
    const [longitude, latitude] = feature.geometry.coordinates;
    const name = [properties.kind === "metro_entrance" && properties.detail, heading.textContent].filter(Boolean).join(" · ");
    appendPlaceActions(content, { name, latitude, longitude });
  }
  opened.setLngLat(opened.getLngLat());
  const controller = isStop || isStation ? new AbortController() : null;
  opened.on("close", () => {
    controller?.abort();
    if (popup === opened) popup = null;
  });
  if (isStation && properties.stationKeys) {
    // A shared marker may represent several differently named stations.
    // Resolve the stable local keys instead of guessing from the label.
    const keys = String(properties.stationKeys).split(",");
    Promise.all(keys.map(id => transitSearch.station(id, controller.signal))).then(places => {
      if (controller.signal.aborted || popup !== opened) return;
      const list = document.createElement("div");
      list.className = "metro-choices";
      for (const place of places.filter(Boolean)) {
        const link = document.createElement("button");
        link.type = "button";
        link.textContent = keys.length === 1 && place.entrances.length ? "Входы и выходы" : place.name;
        link.style.setProperty("--line-color", place.lines[0].color);
        link.append(window.SloiIcons.create("next"));
        link.addEventListener("click", () => choosePlace(place, { zoom: 16.4 }));
        list.append(link);
      }
      if (list.childElementCount) content.insertBefore(list, content.querySelector(".place-actions"));
      opened.setLngLat(anchor);
    }).catch(() => { /* The basic station card remains available. */ });
  }
  if (!isStop) return;

  opened.addClassName("stop-card");
  opened.setMaxWidth("300px");
  const fitStop = window.SloiMapCamera.fitStopPopup(map, opened);
  const section = document.createElement("div");
  section.className = "stop-routes";
  const status = document.createElement("div");
  status.className = "stop-routes-status";
  status.setAttribute("role", "status");
  const body = document.createElement("div");
  section.append(status, body);
  content.append(section);

  const { load, types } = window.SloiStopRoutes;
  const location = { id: officialStop ? properties.stopId : undefined, name: properties.name, coordinates: feature.geometry.coordinates };
  const pinned = event.selectedStop;
  const current = () => popup === opened && !controller.signal.aborted;
  // The answer can grow the popup after MapLibre has chosen its anchor.
  const reposition = () => {
    if (!current()) return;
    opened.setLngLat(opened.getLngLat());
    fitStop();
  };
  const action = (label, handler) => {
    const button = document.createElement("button");
    button.type = "button";
    button.className = "secondary-button";
    button.textContent = label;
    button.addEventListener("click", handler);
    return button;
  };

  function selectPlatform(platform) {
    if (!current() || !validLonLat(platform?.coordinates)) return;
    const [longitude, latitude] = platform.coordinates;
    const point = { name: window.SloiStopRoutes.displayName(platform.name || location.name), kind: "bus_stop", latitude, longitude, stopId: platform.id };
    heading.textContent = point.name;
    opened.setLngLat(platform.coordinates);
    placesUI.actions(content.querySelector(".place-actions"), point, true);
    if (pinned && selectedPlace === pinned) {
      Object.assign(pinned, point);
      elements.regionName.textContent = point.name;
      restoreSelectedLocation();
    }
  }

  function showPlatforms(platforms, saved) {
    if (!current()) return;
    selectPlatform(location);
    status.textContent = saved ? "Площадки из сохранённых схем" : "Выберите площадку";
    const choices = document.createElement("div");
    choices.className = "stop-platforms";
    for (const platform of platforms) {
      const label = `${platform.name} · ${Math.round(platform.distance)} м`;
      const button = action(label, () => displayRoutes(platform, platforms, saved));
      button.classList.add("stop-platform");
      button.setAttribute("aria-label", `${types[platform.type]}, ${label}`);
      button.prepend(window.SloiTransportSymbols.create(platform.type));
      choices.append(button);
    }
    body.replaceChildren(choices);
    reposition();
  }

  async function displayRoutes(stop, alternatives, saved = !navigator.onLine) {
    if (!current()) return;
    if (alternatives) selectPlatform(stop);
    status.textContent = "Загружаю маршруты…";
    body.replaceChildren();
    reposition();
    try {
      const options = { signal: controller.signal };
      let result = await window.SloiBundledModules.catalogStopRoutes?.(stop, options);
      const fromCatalog = result && result.kind !== "missing";
      if (fromCatalog) saved = false;
      else if (!saved) {
        try { result = await load(stop, options); }
        catch (failure) {
          if (!current()) return;
          result = await window.SloiBundledModules.savedStopRoutes(stop, options);
          if (result.kind === "missing") throw failure;
          saved = true;
        }
      } else result = await window.SloiBundledModules.savedStopRoutes(stop, options);
      if (!current()) return;
      if (result.kind === "choose") {
        showPlatforms(result.platforms, saved);
        return;
      }
      if (alternatives && result.platform) selectPlatform(result.platform);
      if (result.kind === "missing") {
        status.textContent = saved ? "Нет сохранённых маршрутов" : "Площадка не найдена";
        if (saved) body.append(action("Повторить", () => displayRoutes(stop, alternatives)));
      } else if (!result.routes.length) {
        status.textContent = "Портал не указал маршруты";
      } else {
        status.textContent = saved ? "Сохранённые маршруты" : "";
        const routes = document.createElement("div");
        routes.className = "transport-route-preview stop-route-list";
        const colors = { bus: "#1a73f0", tram: "#eb5a2b", trolley: "#c48900" };
        for (const route of result.routes) {
          const title = `${types[route.type]} ${route.number}` + (route.destination ? " · " + route.destination : "");
          const button = action(route.number, () => {
            if (!current()) return;
            openTransportRoute({ ...route, stopId: result.platform?.id });
          });
          button.className = "transport-route-chip";
          button.dataset.openRoute = route.id;
          button.title = title;
          button.style.setProperty("--route-color", colors[route.type]);
          button.setAttribute("aria-label", title);
          button.prepend(window.SloiTransportSymbols.create(route.type));
          routes.append(button);
        }
        body.append(routes);
        if (saved && navigator.onLine) body.append(action("Запросить все", () => displayRoutes(stop, alternatives)));
      }
    } catch (_) {
      if (!current()) return;
      status.textContent = navigator.onLine ? "Не удалось загрузить маршруты" : "Маршруты недоступны без сети";
      body.append(action("Повторить", () => displayRoutes(stop, alternatives)));
    }
    if (alternatives) body.append(action("Другие площадки", () => showPlatforms(alternatives, saved)));
    reposition();
  }
  displayRoutes(location);
}

function focusDataLayer(record, target) {
  const { extension, bounds } = record;
  if (extension) {
    // Fitting a citywide collection can land below the minimum display zoom.
    // Pick the closest visible feature so the action always shows real data.
    map.flyTo({ center: target, zoom: Math.max(14, extension.minZoom + .2),
      duration: matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 550 });
    return;
  }
  window.SloiMapCamera.fitBounds(map, bounds, { padding: 70, maxZoom: 17, duration: 600,
    eventData: { sloiOverview: record.id } });
}

async function installDataLayer(name, text) {
  const input = window.SloiDataExtension.prepareImport(name, text);
  const previous = customLayers.get(input.id);
  let entry;
  if (previous?.extension) {
    entry = await layerLibrary.updatePackage(input, previous.extension.revision ?? 0, next => {
      if (!window.SloiDataExtension.confirmUpdate(previous, next)) return false;
      syncImportedDisplay();
      return true;
    });
    if (!entry) return null;
  } else {
    entry = await layerLibrary.put(input);
  }
  attachCustomLayer(entry);
  if (!previous) {
    state.customLayers[entry.id] = { enabled: true, opacity: entry.extension ? .95 : .7 };
    state.layerOrder = [...currentLayerOrder().filter(id => id !== entry.id), entry.id];
  }
  applyMapState();
  return { entry, updated: Boolean(previous) };
}

async function importGeoJson(name, text) {
  try {
    setImportStatus("Проверяю и сохраняю слой…");
    const result = await installDataLayer(name, text);
    if (!result) return setImportStatus("Обновление отменено.");
    const { entry, updated } = result;
    setImportStatus(`${updated ? "Обновлён" : "Добавлен"} слой «${entry.name}» · ${entry.featureCount} объектов`);
  } catch (error) {
    setImportStatus(`Не удалось добавить слой: ${error.message}`, true);
  } finally { setImportBusy(false); }
}

let lastImportedDisplay = "";
let importedDisplayTimer = null;
function syncImportedDisplay() {
  if (importedDisplayTimer !== null) window.clearTimeout(importedDisplayTimer);
  importedDisplayTimer = null;
  if (!libraryLoaded || typeof window.AndroidHost?.setImportedLayerDisplay !== "function") return;
  const display = JSON.stringify(state.customLayers);
  if (display === lastImportedDisplay) return;
  try {
    if (window.AndroidHost.setImportedLayerDisplay(display)) lastImportedDisplay = display;
  } catch (_error) {}
}
window.addEventListener("pagehide", syncImportedDisplay);
document.addEventListener("visibilitychange", () => {
  if (document.visibilityState === "hidden") syncImportedDisplay();
});
function saveState() {
  const serialized = JSON.stringify(state);
  if (serialized === lastSavedState) return;
  try {
    localStorage.setItem("sloi-map-state", serialized);
    lastSavedState = serialized;
    if (libraryLoaded && typeof window.AndroidHost?.setImportedLayerDisplay === "function"
      && JSON.stringify(state.customLayers) !== lastImportedDisplay) {
      if (importedDisplayTimer !== null) window.clearTimeout(importedDisplayTimer);
      importedDisplayTimer = window.setTimeout(syncImportedDisplay, 250);
    }
  } catch (error) {
    setPresetStatus("Настройки действуют, но не сохранятся после закрытия приложения.", true);
  }
}

function renderPixelRatio() {
  if (economyMode) return 1;
  // Preserve native sharpness on phone screens without allowing high-density
  // tablets/desktops to allocate an unbounded WebGL drawing buffer.
  const area = Math.max(1, window.innerWidth * window.innerHeight);
  return Math.min(window.devicePixelRatio || 1, 3, Math.sqrt(3_000_000 / area));
}

function viewportBudget() {
  return economyMode ? { tiles: 32, features: 6000, bytes: 8 * 1024 * 1024 }
    : { tiles: 64, features: 16000, bytes: 16 * 1024 * 1024 };
}

function scheduleMapState() {
  if (styleFrame !== null) return;
  styleFrame = window.requestAnimationFrame(() => { styleFrame = null; applyMapState(); });
}

function setPaintIfChanged(id, property, value) {
  if (!map.getLayer(id)) return;
  const current = map.getPaintProperty(id, property);
  if (Array.isArray(value) ? JSON.stringify(current) === JSON.stringify(value) : current === value) return;
  map.setPaintProperty(id, property, value);
}

function setPresetStatus(message, isError = false) {
  elements.presetStatus.textContent = message;
  elements.presetStatus.classList.toggle("is-error", isError);
}

function loadPresets() {
  try {
    return layerSettings.normalizePresets(JSON.parse(localStorage.getItem("sloi-map-presets") || "[]"));
  } catch (error) {
    setPresetStatus("Не удалось прочитать сохранённые наборы.", true);
    return [];
  }
}

function storePresets(next) {
  try {
    localStorage.setItem("sloi-map-presets", JSON.stringify(next));
    presets = next;
    renderPresets();
    return true;
  } catch (error) {
    setPresetStatus("Не удалось сохранить набор. Возможно, закончилось место.", true);
    return false;
  }
}

function renderPresets() {
  elements.presetList.replaceChildren();
  for (const preset of presets) {
    const row = document.createElement("div");
    row.className = "preset-row";
    const name = document.createElement("span");
    name.className = "preset-name";
    name.textContent = preset.name;
    const actions = document.createElement("div");
    actions.className = "preset-actions";
    const apply = document.createElement("button");
    apply.type = "button";
    apply.textContent = "Применить";
    apply.setAttribute("aria-label", `Применить набор «${preset.name}»`);
    apply.addEventListener("click", () => {
      stopPlayback();
      const previousMode = state.mode;
      Object.assign(state, layerSettings.applyPreset(preset.config, stateOptions()));
      reconcileCustomSettings();
      setPresetStatus(`Применён набор «${preset.name}».`);
      applyMapState();
      if (previousMode !== state.mode) applyCameraMode(true);
      showFrame(state.frame);
      scheduleViewportTiles();
      haptic();
    });
    const remove = document.createElement("button");
    remove.type = "button";
    remove.textContent = "Удалить";
    remove.setAttribute("aria-label", `Удалить набор «${preset.name}»`);
    remove.addEventListener("click", () => {
      if (storePresets(presets.filter((entry) => entry.id !== preset.id))) {
        setPresetStatus(`Набор «${preset.name}» удалён.`);
        elements.presetName.focus();
      }
    });
    actions.append(apply, remove);
    row.append(name, actions);
    elements.presetList.append(row);
  }
}

function haptic() {
  try {
    if (window.AndroidHost && typeof window.AndroidHost.haptic === "function") {
      window.AndroidHost.haptic();
    }
  } catch (error) {
    console.debug("Haptic feedback unavailable", error);
  }
}

function androidHost(method) {
  const host = window.AndroidHost;
  if (!host || typeof host[method] !== "function") {
    throw new Error("Локальный движок доступен только в Android-приложении");
  }
  return host;
}

function setPlaceStatus(message, isError = false) {
  elements.placeStatus.textContent = message;
  elements.placeStatus.classList.toggle("is-error", isError);
}

function shortShadowStatus(message, error) {
  if (error) return "Не удалось рассчитать";
  if (message.startsWith("Приблизьте")) return "Приблизьте карту";
  if (message.startsWith("Сейчас ночь")) return "Сейчас ночь";
  if (message.startsWith("Теней здесь")) return "Теней здесь нет";
  if (message.startsWith("Расчёт отменён")) return "Расчёт отменён";
  if (message.includes("края")) return "У края области";
  return pendingScene?.background || message.startsWith("Рассчитываю") ? "Расчёт…" : "";
}

function setShadowStatus(message, isError = false) {
  elements.shadowStatus.textContent = message;
  elements.shadowStatus.classList.toggle("is-error", isError);
  const controls = moduleCards.get("shadows");
  if (controls && shadowExtensionActive) {
    controls.settingsStatus.textContent = message || "На карте";
    controls.settingsStatus.classList.toggle("is-error", isError);
    const short = shortShadowStatus(message, isError);
    controls.status.textContent = short;
    controls.status.hidden = !short;
    controls.status.classList.toggle("is-error", isError);
  }
}

function setPlaceBusy(busy) {
  if (busy) stopPlayback();
  elements.placeSubmit.disabled = busy;
  elements.myLocation.disabled = busy;
  elements.loadCenter.disabled = busy;
  elements.locate.disabled = busy;
  elements.timeRange.disabled = busy || !frames.length;
  elements.play.disabled = busy || !frames.length;
  elements.retryFrame.disabled = busy;
  elements.sceneRecalculate.disabled = busy;
  elements.sceneDate.disabled = busy;
  elements.sceneTimezone.disabled = busy;
  elements.sceneToday.disabled = busy;
  elements.cancelScene.hidden = !busy;
  elements.cancelScene.textContent = "Отменить";
  elements.cancelShadowScene.hidden = !pendingScene;
}

function cancelPlaceOperation() {
  if (pendingScene && !pendingScene.background) { cancelSceneLoad(); return; }
  navigationGeneration++;
  invalidateLocation();
  setPlaceStatus("Поиск местоположения отменён.");
}

function localDateString(date = new Date()) {
  const year = date.getFullYear();
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${year}-${month}-${day}`;
}

function offsetLabel(minutes) {
  return `UTC${minutes < 0 ? "−" : "+"}${String(Math.floor(Math.abs(minutes) / 60)).padStart(2, "0")}:${String(Math.abs(minutes) % 60).padStart(2, "0")}`;
}

function sceneClock() {
  const time = frames[0]?.time || "";
  const offset = /([+-])(\d{2}):(\d{2})$/.exec(time);
  return {
    localDate: /^\d{4}-\d{2}-\d{2}T/.test(time) ? time.slice(0, 10) : localDateString(),
    offset: offset ? (offset[1] === "-" ? -1 : 1) * (Number(offset[2]) * 60 + Number(offset[3])) : -new Date().getTimezoneOffset(),
  };
}

function updateSceneClock(preserveInputs = false) {
  const clock = sceneClock();
  if (preserveInputs && validSceneDate(elements.sceneDate.value)) {
    clock.localDate = elements.sceneDate.value;
    const offset = Number(elements.sceneTimezone.value);
    if (Number.isInteger(offset) && offset >= -720 && offset <= 840) clock.offset = offset;
  }
  elements.sceneDate.value = clock.localDate;
  const offsets = new Set([clock.offset, 345, 525, 765]);
  for (let offset = -720; offset <= 840; offset += 30) offsets.add(offset);
  elements.sceneTimezone.replaceChildren();
  for (const offset of [...offsets].sort((a, b) => a - b)) {
    const option = document.createElement("option");
    option.value = String(offset);
    option.textContent = offsetLabel(offset);
    elements.sceneTimezone.append(option);
  }
  elements.sceneTimezone.value = String(clock.offset);
  elements.sceneDateLabel.textContent = clock.localDate
    ? `${clock.localDate.split("-").reverse().join(".")} · ${offsetLabel(clock.offset)}`
    : "Дата расчёта неизвестна";
}

function validSceneDate(value) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || value < "1900-01-01" || value > "2100-12-31") return false;
  const parsed = new Date(`${value}T12:00:00Z`);
  return Number.isFinite(parsed.getTime()) && parsed.toISOString().slice(0, 10) === value;
}

function invalidateFrameRequest() {
  window.clearTimeout(frameDebounceTimer);
  window.clearTimeout(frameWatchdog);
  frameDebounceTimer = null;
  frameWatchdog = null;
  frameRequestId++;
}

function showFrameFailure(message) {
  window.clearTimeout(frameWatchdog);
  frameWatchdog = null;
  stopPlayback();
  elements.retryFrame.hidden = !state.shadows;
  elements.sunValue.textContent = "Не удалось рассчитать тень";
  setShadowStatus(`Не удалось рассчитать тень: ${message}`, true);
}

function armSceneWatchdog(requestId) {
  window.clearTimeout(sceneWatchdog);
  sceneWatchdog = window.setTimeout(() => {
    if (pendingScene?.requestId === requestId) cancelSceneLoad("Расчёт не отвечает. Предыдущий район сохранён; можно повторить попытку.");
  }, 90000);
}

function cancelSceneLoad(message = data ? "Расчёт отменён. Предыдущий район сохранён." : "Расчёт отменён. Карта доступна для просмотра.") {
  if (!pendingScene) return;
  const current = pendingScene;
  pendingScene = null;
  window.clearTimeout(sceneWatchdog);
  invalidateFrameRequest();
  try { androidHost("cancelScene").cancelScene(current.requestId); } catch (error) { console.warn(error); }
  elements.cancelShadowScene.hidden = true;
  if (!current.background) setPlaceBusy(false);
  restoreSelectedLocation();
  if (current.background) setShadowStatus(message);
  else setPlaceStatus(message);
  showFrame(state.frame, false);
  current.resolve(null);
}

async function readJsonUrl(url, options = {}) {
  const controller = options.controller || new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), 20000);
  try {
    const response = await fetch(url, { cache: "no-store", credentials: "same-origin", signal: controller.signal });
    const text = await response.text();
    if (controller.signal.aborted) throw new DOMException("Чтение прервано", "AbortError");
    const maxBytes = options.maxBytes || 20 * 1024 * 1024;
    if (text.length > maxBytes) throw new Error("Результат слишком велик для отображения");
    let payload;
    try { payload = JSON.parse(text); } catch (_) { throw new Error("Результат содержит повреждённый JSON"); }
    if (!response.ok) {
      const message = payload && (payload.error || payload.message || payload.detail);
      throw new Error(message || `Локальный движок вернул HTTP ${response.status}`);
    }
    if (options.measure && payload && typeof payload === "object") {
      Object.defineProperty(payload, "_byteSize", { value: text.length * 2 });
    }
    return payload;
  } finally {
    window.clearTimeout(timeout);
  }
}

async function readLocalJson(url, pathPrefix, label, options) {
  const resolved = new URL(String(url), window.location.origin);
  if (resolved.origin !== window.location.origin || !resolved.pathname.startsWith(pathPrefix)) {
    throw new Error(`Движок вернул небезопасный путь к ${label}`);
  }
  return readJsonUrl(resolved.toString(), options);
}

function compassPoint(degrees) {
  if (!Number.isFinite(degrees)) return "";
  const points = ["С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ"];
  return points[Math.round(((degrees % 360) + 360) % 360 / 45) % points.length];
}

function destinationPoint(center, bearingDegrees, distanceMeters) {
  const radius = 6371008.8;
  const angularDistance = distanceMeters / radius;
  const bearing = bearingDegrees * Math.PI / 180;
  const latitude1 = center[1] * Math.PI / 180;
  const longitude1 = center[0] * Math.PI / 180;
  const latitude2 = Math.asin(
    Math.sin(latitude1) * Math.cos(angularDistance)
      + Math.cos(latitude1) * Math.sin(angularDistance) * Math.cos(bearing),
  );
  const longitude2 = longitude1 + Math.atan2(
    Math.sin(bearing) * Math.sin(angularDistance) * Math.cos(latitude1),
    Math.cos(angularDistance) - Math.sin(latitude1) * Math.sin(latitude2),
  );
  return [longitude2 * 180 / Math.PI, latitude2 * 180 / Math.PI];
}

let sunDirection = null;
function updateSunDirection(frame) {
  const source = mapReady && map.getSource("sun-direction");
  if (!frame || !data || !state.sun) {
    if (source && sunDirection?.source === source) source.setData({ type: "FeatureCollection", features: [] });
    sunDirection = null;
    return;
  }
  const azimuth = Number.isFinite(frame.azimuth) ? frame.azimuth : (frame.shadow_bearing + 180) % 360;
  const daylight = frame.altitude > .5 && Number.isFinite(azimuth);
  const sourceLabel = $("sun-source");
  if (sourceLabel) sourceLabel.textContent = daylight
    ? `На солнце: ${compassPoint(azimuth)} · азимут ${Math.round(azimuth)}°`
    : "Солнце ниже горизонта";
  if (!source) return;
  const center = data.region.center;
  if (!daylight) {
    if (sunDirection?.source === source) source.setData({ type: "FeatureCollection", features: [] });
    sunDirection = null;
    return;
  }
  if (sunDirection?.source === source && sunDirection.azimuth === azimuth
      && sunDirection.lon === center[0] && sunDirection.lat === center[1]) return;
  const target = destinationPoint(center, azimuth, 400);
  source.setData({ type: "FeatureCollection", features: [
    { type: "Feature", properties: { kind: "line" }, geometry: { type: "LineString", coordinates: [center, target] } },
    { type: "Feature", properties: { kind: "head" }, geometry: { type: "Point", coordinates: target } },
  ] });
  sunDirection = { source, azimuth, lon: center[0], lat: center[1] };
}

function setSelectedLocation(latitude, longitude) {
  if (!mapReady) return;
  const source = map.getSource("selected-location");
  if (source) {
    source.setData({
      type: "FeatureCollection",
      features: [{
        type: "Feature",
        properties: { kind: selectedPlace?.kind === "gps" ? "gps" : "point" },
        geometry: { type: "Point", coordinates: [longitude, latitude] },
      }],
    });
  }
}

function restoreSelectedLocation() {
  if (selectedPlace) setSelectedLocation(selectedPlace.latitude, selectedPlace.longitude);
  else if (mapReady) map.getSource("selected-location")?.setData({ type: "FeatureCollection", features: [] });
  updateRecenter();
}

function updateRecenter() {
  if (!mapReady || !selectedPlace || selectedPlace.kind === "gps") { elements.recenter.hidden = true; return; }
  const point = map.project([selectedPlace.longitude, selectedPlace.latitude]);
  const canvas = map.getCanvas();
  const close = Math.hypot(point.x - canvas.clientWidth / 2, point.y - canvas.clientHeight / 2) < 56;
  if (elements.recenter.hidden !== close) elements.recenter.hidden = close;
}

function saveCamera() {
  if (!mapReady) return;
  try {
    window.SloiMapCamera.save(localStorage, map);
    localStorage.setItem("sloi-pitch-angle", JSON.stringify(pitchController.intent));
  } catch (_) { /* Optional preference. */ }
}

function invalidateLocation() {
  locationGeneration++;
  if (elements.locate.getAttribute("aria-busy") === "true"
      && elements.placeStatus.textContent === "Определяю местоположение…") setPlaceStatus("");
  elements.locate.removeAttribute("aria-busy");
  if (!pendingScene || pendingScene.background) setPlaceBusy(false);
}

function cancelPendingLocation() {
  if (elements.locate.getAttribute("aria-busy") === "true") invalidateLocation();
}

function clearScene() {
  selectedPlaceNameRequest?.abort(); selectedPlaceNameRequest = null;
  navigationGeneration++;
  searchRequestId++;
  elements.placeResults.replaceChildren();
  cancelSceneLoad();
  invalidateLocation();
  stopPlayback();
  invalidateFrameRequest();
  if (window.AndroidHost && typeof window.AndroidHost.cancelShadowFrame === "function") window.AndroidHost.cancelShadowFrame();
  activeSceneId = null;
  data = null;
  windUI?.invalidate();
  frames = [];
  retainedFrames.clear();
  defaultFrame = 0;
  renderedShadowGeometry = undefined;
  state.frame = 0;
  sceneDataStatus = "OpenStreetMap";
  elements.dataStatus.textContent = sceneDataStatus;
  if (mapReady) {
    map.getSource("buildings")?.setData({ type: "FeatureCollection", features: [] });
    map.getSource("shadows")?.setData({ type: "FeatureCollection", features: [] });
  }
  if (popup) { popup.remove(); popup = null; }
  updateSceneClock(true);
  showFrame(0);
  applyMapState();
}

function leavePlaceSurface() {
  placeTrail = null;
  searchSelection++;
  if (placesUI?.isPicking()) setPendingSaveRole(null);
  placesUI?.close();
  placesUI?.hidePicker();
  popup?.remove();
}

function appendPlaceActions(content, place) {
  const actions = document.createElement("div");
  actions.className = "place-actions place-actions-compact";
  placesUI.actions(actions, place, true);
  content.append(actions);
}

function openGeoRequest(request) {
  if (skateUI?.active()) {
    pendingGeo = request;
    skateUI.back();
    return;
  }
  windUI?.back();
  setPendingSaveRole(null);
  leavePlaceSurface(); closeSheet(false); transportUI?.close();
  routingUI?.close(); routingUI?.clear();
  if (request.place) choosePlace(request.place);
  else {
    openSheet("search");
    elements.placeQuery.value = request.query;
    searchPlaces(request.query);
  }
}

function pointFromMap(lngLat, deferCamera = false) {
  const point = lngLat.wrap?.() || lngLat;
  if (!validLonLat([point.lng, point.lat])) return;
  haptic();
  choosePlace({ longitude: point.lng, latitude: point.lat, name: "Точка на карте" },
    { move: !deferCamera, zoom: map.getZoom(), duration: 230 });
  if (deferCamera) {
    const place = selectedPlace, input = cameraInputGeneration;
    return () => {
      if (cameraInputGeneration !== input || selectedPlace !== place || !placesUI.isCurrent(place) || map.isMoving()) return;
      map.easeTo({ center: point, duration: matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 230 });
    };
  }
}

function choosePlace(place, options = {}) {
  const role = pendingSaveRole;
  const edit = options.edit || Boolean(role);
  if (!validLonLat([place.longitude, place.latitude])) return;
  const parent = options.parent || (place.kind === "metro_entrance" && selectedPlace?.kind === "metro_station"
    && placesUI.isCurrent(selectedPlace) ? {
      station: selectedPlace, entrances: $("place-entrances").scrollLeft, zoom: map.getZoom(),
      search: placeTrail?.search,
    } : null);
  const search = options.returnTo || parent?.search || captureSearch();
  cancelSearch();
  setPendingSaveRole(null);
  leavePlaceSurface();
  transportUI?.close();
  if (routingUI?.isOpen()) routingUI.close();
  setLayerVisibility("selected-location", true);
  selectPlace(place.latitude, place.longitude, place.name, { ...options, place });
  if (place.kind === "bus_stop" && !edit) showSelectedStop(selectedPlace);
  else placesUI.open(selectedPlace, { edit, role });
  if (parent || search) placeTrail = { parent, search, place: selectedPlace, edit, popup };
}

function showSelectedStop(place) {
  showCustomPopup({ lngLat: [place.longitude, place.latitude], selectedStop: place, features: [{
      source: place.stopId ? "module-spb-bus:route-source" : "stop-names",
      properties: { kind: place.stopId ? "stop" : "bus_stop", stopId: place.stopId, name: place.name },
      geometry: { type: "Point", coordinates: [place.longitude, place.latitude] },
  }] });
}

function selectPlace(latitude, longitude, name = "Выбранное место", options = {}) {
  if (!validLonLat([longitude, latitude])) throw new Error("Получены некорректные координаты места");
  // Selecting a point does not change an active shadow extension. Its viewport
  // manager retires the previous area only after the replacement is ready.
  if (data && !shadowExtensionActive) clearScene();
  else {
    selectedPlaceNameRequest?.abort(); selectedPlaceNameRequest = null;
    navigationGeneration++; invalidateLocation();
    if (pendingScene && !pendingScene.background) cancelSceneLoad();
    popup?.remove();
  }
  selectedPlace = { ...options.place, latitude, longitude, name };
  if (["Выбранное место", "Точка на карте", "Рядом со мной"].includes(name) && !selectedPlace.role) {
    const place = selectedPlace, controller = new AbortController();
    selectedPlaceNameRequest = controller;
    window.SloiPlaceNames.resolve(place, { signal: controller.signal }).then((label) => {
      if (!label || controller.signal.aborted || selectedPlace !== place || place.role) return;
      place.name = label.name;
      elements.regionName.textContent = label.name;
      if (placesUI?.isCurrent(place)) placesUI.refresh();
    }).catch(() => {}).finally(() => {
      if (selectedPlaceNameRequest === controller) selectedPlaceNameRequest = null;
    });
  }
  elements.regionName.textContent = name;
  elements.recenter.hidden = false;
  restoreSelectedLocation();
  if (options.move !== false) {
    const zoom = options.zoom ?? Math.max(15.6, map.getZoom());
    const duration = window.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : (options.duration ?? 570);
    pendingPlaceCenter = { place: selectedPlace, zoom, input: cameraInputGeneration, end: performance.now() + duration,
      height: map.getCanvas().clientHeight, expires: performance.now() + Math.max(1300, duration * 2) };
    map.flyTo({ center: [longitude, latitude], zoom, duration });
  }
  resetSearchDraft();
  closeSheet();
}

function settlePlaceAfterKeyboard(resized = false) {
  // flyTo uses the dimensions from the first frame. Android may finish
  // dismissing its keyboard midway through the animation, shifting the pin.
  const pending = pendingPlaceCenter;
  if (!pending || (!resized && map.isMoving())) return;
  if (pending.input !== cameraInputGeneration || selectedPlace !== pending.place || activePanel
    || performance.now() > pending.expires || routingUI?.isActive() || transportUI?.isOpen()) {
    pendingPlaceCenter = null; return;
  }
  const height = map.getCanvas().clientHeight;
  if (height - pending.height < 50) return;
  const { longitude, latitude } = pending.place;
  const center = { lng: longitude, lat: latitude };
  if (resized && map.isMoving() && performance.now() < pending.end) {
    // Continue toward the same target using the new canvas while the keyboard
    // is closing. A subsequent resize can supersede this easing.
    pending.height = height;
    map.easeTo({ center, zoom: pending.zoom, duration: Math.max(0, pending.end - performance.now()) });
    return;
  }
  if (map.isMoving() || Math.abs(map.getZoom() - pending.zoom) > .01) return;
  pendingPlaceCenter = null;
  if (map.getCenter().distanceTo(center) > .2) map.jumpTo({ center });
}

function validLonLat(value) {
  return Array.isArray(value) && value.length >= 2
    && Number.isFinite(value[0]) && Math.abs(value[0]) <= 180
    && Number.isFinite(value[1]) && Math.abs(value[1]) <= 85;
}

function validCoordinateTree(value) {
  if (!Array.isArray(value) || value.length === 0) return false;
  if (typeof value[0] === "number") return validLonLat(value);
  return value.every(validCoordinateTree);
}

function validPolygonGeometry(geometry) {
  return geometry && (geometry.type === "Polygon" || geometry.type === "MultiPolygon")
    && validCoordinateTree(geometry.coordinates);
}

function validShadowGeometry(geometry) {
  return validPolygonGeometry(geometry)
    || (geometry?.type === "GeometryCollection"
      && Array.isArray(geometry.geometries) && geometry.geometries.length === 0);
}

function validateBundle(bundle) {
  const region = bundle && bundle.region;
  const buildings = bundle && bundle.buildings;
  const nextFrames = bundle?.layers?.shadows?.frames;
  const bounds = region && region.bounds;
  if (bundle?.schemaVersion !== 1 || !validLonLat(region?.center)
    || !Array.isArray(bounds) || bounds.length !== 2
    || !validLonLat(bounds[0]) || !validLonLat(bounds[1])
    || bounds[0][0] >= bounds[1][0] || bounds[0][1] >= bounds[1][1]
    || buildings?.type !== "FeatureCollection" || !Array.isArray(buildings.features)
    || !Array.isArray(nextFrames) || nextFrames.length === 0) {
    return false;
  }
  if (!buildings.features.every((feature) => feature?.type === "Feature"
    && validPolygonGeometry(feature.geometry)
    && Number.isFinite(feature.properties?.height)
    && Number.isFinite(feature.properties?.min_height ?? 0))) {
    return false;
  }
  return nextFrames.every((frame) => typeof frame?.label === "string"
    && Number.isFinite(frame.altitude)
    && Number.isFinite(frame.shadow_bearing)
    && (frame.geometry === null || validShadowGeometry(frame.geometry)));
}

function applyBundle(bundle, requestedName, keepCamera = false, background = false) {
  const region = bundle && bundle.region;
  const buildings = bundle && bundle.buildings;
  const nextFrames = bundle && bundle.layers && bundle.layers.shadows
    && bundle.layers.shadows.frames;
  if (!validateBundle(bundle)) {
    throw new Error("Локальный движок вернул несовместимый MapBundle");
  }

  const previousLabel = frames[state.frame] && frames[state.frame].label;
  stopPlayback();
  if (!background && popup) {
    popup.remove();
    popup = null;
  }
  activeSceneId = String(bundle.sceneId || region.id || "") || null;
  const normalizedFrames = nextFrames.map((frame) => ({
    ...frame,
    computed: typeof frame.computed === "boolean"
      ? frame.computed
      : frame.geometry !== null || frame.altitude <= .5,
  }));
  data = {
    region: { ...region, name: requestedName || region.name || "Выбранный район" },
    buildings,
    roofBounds: background ? buildingBounds(buildings) : null,
    shadeFrames: normalizedFrames,
    background,
    source: bundle.source,
    limitedCoverage: bundle.limitedCoverage === true,
    receivedAt: Date.now(),
  };
  frames = normalizedFrames;
  retainedFrames.clear();
  const initialFrame = bundle.layers.shadows.initialFrameIndex;
  defaultFrame = Number.isInteger(initialFrame) ? Math.max(0, Math.min(frames.length - 1, initialFrame)) : 0;
  if (!background) selectedPlace = { latitude: region.center[1], longitude: region.center[0], name: data.region.name };
  restoreSelectedLocation();
  const matchingFrame = previousLabel
    ? frames.findIndex((frame) => frame.label === previousLabel)
    : -1;
  state.frame = !background && matchingFrame >= 0
    ? matchingFrame
    : defaultFrame;
  elements.timeRange.max = String(frames.length - 1);
  if (!background) elements.regionName.textContent = data.region.name;
  const delivery = String(bundle.source || "").startsWith("city-pack:")
    ? "На устройстве" : bundle.cacheHit ? "Кэш" : "OpenStreetMap";
  elements.dataStatus.textContent = bundle.source === "night" ? "Сейчас ночь"
    : String(bundle.source).startsWith("basemap:") ? "Сохранённая карта" : `${buildings.features.length} зданий · ${delivery}`;
  map.getSource("buildings")?.setData(buildings);
  windUI?.invalidate();
  updateSceneClock();
  showFrame(state.frame);
  retainFrame(state.frame);
  applyMapState();
  if (!keepCamera) fitRegion(true);
  sceneDataStatus = elements.dataStatus.textContent;
  saveState();
}

function activateShadowExtension(options, signal) {
  if (!window.AndroidHost?.requestScene) throw new Error("Тени доступны в Android-приложении");
  shadowExtensionActive = true;
  state.shadows = true;
  state.shadowOpacity = options.opacity;
  shadowFailedView = null;
  shadowRetryAt = 0;
  applyMapState();
  scheduleViewportTiles();
  scheduleShadowViewport();
  const timer = window.setInterval(scheduleShadowViewport, 60000);
  return () => {
    window.clearInterval(timer);
    window.clearTimeout(shadowRefreshTimer);
    shadowExtensionActive = false;
    state.shadows = false;
    if (pendingScene?.background) cancelSceneLoad();
    invalidateFrameRequest();
    window.AndroidHost?.cancelShadowFrame?.();
    if (mapReady) { applyMapState(); scheduleViewportTiles(); }
  };
}

function currentViewportBox() {
  const bounds = viewportBounds();
  return bounds && [[bounds.west, bounds.south], [bounds.east, bounds.north]];
}

function readyShadowStatus() {
  const frame = frames[state.frame];
  if (!frame) return "";
  if (frame.altitude <= .5) return "Сейчас ночь — теней нет";
  if (!frame.computed || frame.geometry === null) return "Рассчитываю тени…";
  if (data?.limitedCoverage) return "По сохранённой карте · у края области возможны пропуски";
  if (String(data?.source).startsWith("basemap:")) return "По высотам сохранённой карты";
  return frame.geometry.type === "GeometryCollection" && !frame.geometry.geometries.length ? "Теней здесь нет" : "На карте";
}

function wakeShadowViewport() {
  shadowFailedView = null;
  shadowRetryAt = 0;
  shadowFailureBounds = null;
  scheduleShadowViewport();
}

function scheduleShadowViewport() {
  window.clearTimeout(shadowRefreshTimer);
  if (!shadowExtensionActive || !mapReady || document.hidden || mapTouchActive || map.isMoving()) return;
  if (distances.visible("shadows") === false) {
    setShadowStatus("Приблизьте карту для расчёта теней");
    return;
  }
  shadowRefreshTimer = window.setTimeout(() => {
    if (!shadowExtensionActive || document.hidden || mapTouchActive || map.isMoving() || distances.visible("shadows") === false) return;
    const now = new Date();
    const currentMinutes = now.getHours() * 60 + now.getMinutes();
    const clockMatches = (data?.source !== "night" || Date.now() - data.receivedAt < 60000)
      && sceneClock().localDate === localDateString(now)
      && sceneClock().offset === -now.getTimezoneOffset()
      && Math.abs((frames[state.frame]?.minutes ?? Number(frames[state.frame]?.label?.slice(0, 2)) * 60 + Number(frames[state.frame]?.label?.slice(3))) - currentMinutes) <= 15;
    const visible = currentViewportBox();
    let displayBounds;
    try {
      displayBounds = window.SloiShadowViewport.plan(visible);
      if (offlineBasemap.covers(visible) && !offlineBasemap.covers(displayBounds)) {
        displayBounds = window.SloiShadowViewport.plan(visible, { padding: false });
      }
    }
    catch (error) {
      if (pendingScene?.background) cancelSceneLoad("");
      setShadowStatus(error.message);
      return;
    }
    if (pendingScene?.background && !window.SloiShadowViewport.contains(pendingScene.displayBounds, visible)) cancelSceneLoad("");
    if (activeSceneId && acceptedShadowRevision === shadowDataRevision && clockMatches && window.SloiShadowViewport.contains(data?.region.bounds, visible)) {
      if (pendingScene?.background) cancelSceneLoad("");
      setShadowStatus(readyShadowStatus());
      return;
    }
    if (pendingScene && window.SloiShadowViewport.contains(pendingScene.displayBounds, visible)) return;
    const key = JSON.stringify(visible);
    if ((shadowFailedView === key || window.SloiShadowViewport.contains(shadowFailureBounds, visible)) && Date.now() < shadowRetryAt) return;
    loadViewportScene("Область карты", { displayBounds, background: true })
      .catch(async error => {
        if (!shadowExtensionActive || key !== JSON.stringify(currentViewportBox())) return;
        // Padding is optional: dense margins must not prevent a valid visible
        // area from being calculated. Retry exactly once without that margin.
        if (String(error.message).startsWith("Приблизьте карту для расчёта теней") && JSON.stringify(displayBounds) !== key) {
          try {
            await loadViewportScene("Область карты", { displayBounds: window.SloiShadowViewport.plan(visible, { padding: false }), background: true });
            return;
          } catch (retryError) { error = retryError; }
        }
        if (!shadowExtensionActive || key !== JSON.stringify(currentViewportBox())) return;
        shadowFailedView = key;
        shadowFailureBounds = displayBounds;
        shadowRetryAt = Date.now() + 60000;
        if (data && activeRoofs === data) updateBuildingVisibility();
        setShadowStatus(error.message, true);
      });
  }, 550);
}

async function loadViewportScene(name = "Область карты", options = {}) {
  const displayBounds = options.displayBounds || window.SloiShadowViewport.plan(currentViewportBox());
  const background = options.background !== false;
  const now = new Date();
  const localDate = options.localDate || localDateString(now);
  const timezoneOffsetMinutes = options.timezoneOffsetMinutes ?? -now.getTimezoneOffset();
  if (!validSceneDate(localDate) || !Number.isInteger(timezoneOffsetMinutes)
    || timezoneOffsetMinutes < -720 || timezoneOffsetMinutes > 840) {
    throw new Error("Выберите корректные дату и часовой пояс расчёта");
  }

  if (!background) { navigationGeneration++; invalidateLocation(); }
  const requestId = String(++sceneRequestId);
  if (pendingScene) pendingScene.resolve(null);
  window.clearTimeout(sceneWatchdog);
  invalidateFrameRequest();
  if (!background) { searchRequestId++; setPlaceBusy(true); }
  elements.cancelShadowScene.hidden = false;
  setShadowStatus("Рассчитываю тени…");
  const selectedMinutes = options.selectedMinutes ?? now.getHours() * 60 + now.getMinutes();
  const request = {
    requestId,
    displayBounds,
    localDate,
    timezoneOffsetMinutes,
    selectedMinutes,
    currentTimeOnly: background && !options.localDate && options.selectedMinutes === undefined,
    name,
  };
  return new Promise((resolve, reject) => {
    pendingScene = { requestId, name, resolve, reject, keepCamera: true, background, displayBounds, shadowDataRevision };
    try {
      androidHost("requestScene").requestScene(JSON.stringify(request));
      armSceneWatchdog(requestId);
    } catch (error) {
      pendingScene = null;
      elements.cancelShadowScene.hidden = true;
      if (!background) setPlaceBusy(false);
      setShadowStatus(`Не удалось запустить расчёт: ${error.message}`, true);
      showFrame(state.frame, false);
      reject(error);
    }
  });
}

function getCurrentPosition() {
  if (!navigator.geolocation) {
    return Promise.reject(new Error("Геолокация недоступна на этом устройстве"));
  }
  return new Promise((resolve, reject) => {
    navigator.geolocation.getCurrentPosition(resolve, (error) => {
      const messages = {
        1: "Разрешите приложению доступ к местоположению",
        2: "Не удалось определить местоположение. Проверьте, включена ли геолокация",
        3: "Истекло время определения местоположения",
      };
      reject(new Error(messages[error.code] || error.message || "Ошибка геолокации"));
    }, { enableHighAccuracy: true, timeout: 20000, maximumAge: 30000 });
  });
}

async function locateOnMap() {
  leavePlaceSurface();
  setSearchTab("results");
  cancelSearch();
  $("location-settings").hidden = true;
  navigationGeneration++;
  searchRequestId++;
  elements.placeResults.replaceChildren();
  cancelSceneLoad();
  const generation = navigationGeneration;
  const locationRequest = ++locationGeneration;
  setPlaceStatus("Определяю местоположение…");
  elements.locate.setAttribute("aria-busy", "true");
  setPlaceBusy(true);
  try {
    const position = await getCurrentPosition();
    if (generation !== navigationGeneration || locationRequest !== locationGeneration || document.hidden) return;
    const { latitude, longitude } = position.coords;
    if (pendingSaveRole) choosePlace({ latitude, longitude, name: "Рядом со мной" });
    else selectPlace(latitude, longitude, "Рядом со мной", { place: { kind: "gps" } });
  } catch (error) {
    if (generation === navigationGeneration && locationRequest === locationGeneration && !document.hidden && error?.name !== "AbortError") {
      openSheet("search");
      setPlaceStatus(error.message || "Не удалось определить местоположение", true);
      if (window.AndroidHost?.getLocationState) {
        try {
          const access = JSON.parse(window.AndroidHost.getLocationState());
          const button = $("location-settings");
          button.hidden = access.enabled && ["precise", "approximate"].includes(access.permission);
          button.dataset.locationOff = String(!access.enabled);
          button.textContent = access.enabled ? "Разрешить доступ в настройках" : "Включить геолокацию";
        } catch (_) { /* Keep the original location error. */ }
      }
    }
  } finally {
    if (locationRequest === locationGeneration) {
      elements.locate.removeAttribute("aria-busy");
      if (!pendingScene || pendingScene.background) setPlaceBusy(false);
    }
  }
}

function normalizePlace(item) {
  if (!item) return null;
  if (item.type === "Feature" && item.geometry?.type === "Point") {
    return {
      name: item.properties?.display_name || item.properties?.name || "Найденное место",
      longitude: Number(item.geometry.coordinates[0]),
      latitude: Number(item.geometry.coordinates[1]),
    };
  }
  return {
    name: item.display_name || item.name || item.label || "Найденное место",
    latitude: Number(item.latitude ?? item.lat),
    longitude: Number(item.longitude ?? item.lon),
  };
}

function renderPlaces(payload) {
  const rawItems = Array.isArray(payload)
    ? payload
    : payload?.places || payload?.results || payload?.features || [];
  const places = rawItems.map(normalizePlace).filter((place) => place
    && validLonLat([place.longitude, place.latitude]));
  renderSearchResults({ query: elements.placeQuery.value.trim(), places, transport: [] });
}

let searchController = null;
let searchLoading = false;
const nativePlaceRequests = new Map();
const searchErrors = new Map();
let lastSearchResults = { query: "", places: [], transport: [] };
let searchTab = "results";
const searchHistory = window.SloiSearchHistory.create({ storage: appStorage });
const searchTabs = ["results", "saved", "history"];
let placeTrail = null;

// A selection replaces the list on a phone. Keep the list in memory only
// for Back, so a fresh tap on Search can still start an unrelated lookup.
function captureSearch() {
  if (activePanel !== "search" || pendingSaveRole) return null;
  return {
    fromTransport: searchFromTransport,
    tab: searchTab, text: elements.placeQuery.value, results: resultPress.latest() || lastSearchResults,
    directionKey: document.activeElement?.dataset?.directionKey,
    scroll: $("search-" + searchTab + "-panel").scrollTop,
    places: offlinePlaceRevision, transit: window.SloiTransitCatalog.revision,
  };
}

function restoreSearch(saved) {
  openSheet("search");
  searchFromTransport = Boolean(saved.fromTransport);
  if (searchFromTransport) elements.placeQuery.placeholder = "Номер маршрута или остановка";
  elements.placeQuery.value = saved.text;
  const stale = saved.places !== offlinePlaceRevision || saved.transit !== window.SloiTransitCatalog.revision;
  if (stale && saved.text.trim()) searchPlaces(saved.text);
  else renderSearchResults(saved.results);
  setSearchTab(saved.tab);
  const panel = $("search-" + saved.tab + "-panel");
  panel.scrollTop = saved.scroll;
  if (saved.directionKey) [...panel.querySelectorAll(".place-directions")].find(button =>
    button.dataset.directionKey === saved.directionKey)?.focus({ preventScroll: true });
}

function capturePlace() {
  if (!selectedPlace || (!placesUI?.isCurrent(selectedPlace) && (!popup || placeTrail?.popup !== popup))) return null;
  const place = { ...selectedPlace }, zoom = map.getZoom();
  const { parent, search } = placeTrail || {};
  return () => choosePlace(place, { zoom, duration: 280, returnTo: search, parent });
}

function backFromPlace() {
  const trail = placeTrail;
  if (!trail || trail.place !== selectedPlace || (!placesUI?.isOpen() && (!popup || popup !== trail.popup))) {
    return placesUI?.back() || false;
  }
  if (placesUI?.isEditing() && !trail.edit) return placesUI.back();
  if (placesUI?.backCategory()) return true;
  if (popup) popup.remove();
  else placesUI.back({ dismissEditor: true });
  placeTrail = null;
  if (trail.parent) {
    const { station, zoom, entrances } = trail.parent;
    choosePlace(station, { zoom, duration: 280, returnTo: trail.search });
    $("place-entrances").scrollLeft = entrances;
  } else restoreSearch(trail.search);
  return true;
}

function setPendingSaveRole(role) {
  const changed = Boolean(role) !== Boolean(pendingSaveRole);
  pendingSaveRole = role;
  if (changed) {
    renderSearchHistory();
    if (lastSearchResults.query) renderSearchResults(lastSearchResults);
  }
  elements.placeQuery.placeholder = { home: "Адрес дома", work: "Адрес работы", favorite: "Добавить место" }[role] || "Поиск";
  $("search-shortcuts").classList.toggle("is-assigning", Boolean(role));
}

function resetSearchDraft() {
  cancelSearch();
  setPendingSaveRole(null);
  elements.placeQuery.value = "";
  $("clear-query").hidden = true;
  $("location-settings").hidden = true;
  searchErrors.clear();
  searchNeedsRefresh = false;
  lastSearchResults = { query: "", places: [], transport: [] };
  elements.placeResults.replaceChildren();
  visibleSearchCount = 0;
  $("search-start").hidden = false;
  setPlaceStatus("");
}

function openTransportRoute(selection, submittedQuery = "", returnToPanel = null) {
  if (!transportUI || !selection.id) return;
  const type = { bus: "Автобус", tram: "Трамвай", trolley: "Троллейбус" }[selection.type];
  if (!type) return;
  const title = type + " " + selection.number;
  const search = captureSearch();
  const returnTo = returnToPanel || (search ? () => restoreSearch(search) : selection.stopId ? capturePlace() : null);
  rememberSearch({ kind: "transport", title, query: title.toLowerCase(), transportType: selection.type,
    routeId: selection.id, number: String(selection.number), stopId: selection.stopId, direction: selection.direction }, submittedQuery);
  resetSearchDraft();
  return transportUI.openRoute(selection, returnTo);
}

function openSearchDirections(place, history) {
  const saved = captureSearch();
  if (!saved || !routingUI) return;
  if (history) rememberSearch(history);
  resetSearchDraft();
  routingUI.openTo(place, () => restoreSearch(saved));
}

function historyPlace(entry) {
  return { name: entry.title, latitude: entry.latitude, longitude: entry.longitude, kind: entry.placeKind };
}

function placeHistoryEntry(place, query) {
  const title = place.name || place.display_name || query;
  return { kind: "place", title, query: query || title, latitude: place.latitude,
    longitude: place.longitude, placeKind: place.kind, placeId: place.id };
}

async function openHistoryItem(entry) {
  if (entry.kind === "place") {
    cancelSearch();
    const turn = ++searchSelection;
    rememberSearch(entry);
    const place = historyPlace(entry);
    if (entry.placeKind === "metro_station") {
      try { Object.assign(place, await transitSearch.station(entry.placeId, new AbortController().signal)); } catch (_) {}
    }
    if (turn === searchSelection && activePanel === "search") choosePlace(place);
  } else if (entry.kind === "transport" && entry.routeId && !pendingSaveRole) {
    openTransportRoute({ id: entry.routeId, type: entry.transportType, number: entry.number,
      direction: entry.direction, stopId: entry.stopId });
  } else {
    elements.placeQuery.value = entry.query;
    searchPlaces(entry.query);
  }
}

function renderSearchHistory() {
  const entries = searchHistory.list();
  const make = (entry, removable) => {
    const symbol = entry.transportType || (entry.placeKind === "metro_station" ? "metro" : entry.placeKind === "bus_stop" ? "bus" : "");
    const node = window.SloiPlacesUI.row({ name: entry.title,
      symbol: symbol ? window.SloiTransportSymbols.create(symbol) : (entry.kind === "query" ? "history" : "place"),
      action: () => openHistoryItem(entry),
      directionKey: "recent:" + entry.latitude + "," + entry.longitude + ":" + entry.title,
      directions: !pendingSaveRole && entry.kind === "place"
        && (() => openSearchDirections(historyPlace(entry), removable ? null : entry)),
      remove: removable && (() => { searchHistory.remove(entry); renderSearchHistory(); }),
    });
    node.classList.add("search-history-item");
    return node;
  };
  const list = $("search-history-list"), recent = $("search-recent");
  list.replaceChildren(...entries.map(entry => make(entry, true)));
  recent.replaceChildren();
  if (!entries.length) {
    const empty = document.createElement("p"); empty.className = "search-history-empty";
    empty.textContent = "История пока пуста"; list.append(empty);
  } else {
    const heading = document.createElement("div"); heading.className = "section-label"; heading.textContent = "Недавние";
    recent.append(heading, ...entries.slice(0, 5).map(entry => make(entry, false)));
  }
  $("clear-search-history").hidden = !entries.length;
}

function rememberSearch(entry, query) {
  searchHistory.remember(entry, query);
  renderSearchHistory();
}

function setSearchTab(value) {
  searchTab = searchTabs.includes(value) ? value : "results";
  for (const id of searchTabs) {
    const selected = searchTab === id;
    const tab = $("search-" + id + "-tab");
    tab.setAttribute("aria-selected", String(selected)); tab.tabIndex = selected ? 0 : -1;
    $("search-" + id + "-panel").hidden = !selected;
  }
  if (searchTab !== "results") {
    const pending = searchLoading;
    cancelSearch();
    setPendingSaveRole(null);
    searchNeedsRefresh ||= pending && Boolean(elements.placeQuery.value.trim());
    if (searchTab === "history") renderSearchHistory();
    else { placesUI.renderSaved(); renderSavedJourneys(); }
  }
}

function searchStatus() {
  const found = visibleSearchCount > 0;
  if (searchErrors.has("spb-bus") && !pendingSaveRole && lastSearchResults.query
      && !lastSearchResults.transport.some(item => item.settings?.route)) {
    setPlaceStatus(navigator.onLine ? "Транспорт недоступен" : "Нет сохранённой схемы", !found);
    if (navigator.onLine) {
      const retry = document.createElement("button");
      retry.type = "button"; retry.textContent = "Повторить";
      retry.addEventListener("click", () => searchPlaces(elements.placeQuery.value));
      elements.placeStatus.append(retry);
    }
    return;
  }
  if (searchErrors.size && !found && !searchLoading) {
    setPlaceStatus([...searchErrors.values()].join(" · "), true);
  } else {
    const query = lastSearchResults.query;
    setPlaceStatus(!found && searchLoading ? "Поиск…"
      : !found && (query.length >= 2 || /^\d$/.test(query)) ? "Ничего не найдено" : "");
  }
}

const resultPress = window.SloiSearch.holdResults(elements.placeResults, renderSearchResults);

function renderSearchResults(result) {
  const changedQuery = lastSearchResults.query !== result.query;
  if (changedQuery) resultPress.reset();
  else if (resultPress.defer(result)) return;
  lastSearchResults = result;
  const previousKey = document.activeElement?.dataset?.searchResult;
  const previousDirection = document.activeElement?.dataset?.directionKey;
  const fragment = document.createDocumentFragment();
  const heading = text => {
    const label = document.createElement("div"); label.className = "section-label"; label.textContent = text; fragment.append(label);
  };
  const places = result.places.map(normalizePlace).filter(place => place && validLonLat([place.longitude, place.latitude]));
  const saved = savedPlaces.matching(result.query);
  const routes = result.transport.filter(item => item.settings?.route && !pendingSaveRole);
  const stations = result.transport.filter(item => ["metro_station", "bus_stop"].includes(item.kind));
  const transitFirst = window.SloiTransitSearch.explicit(result.query);
  const rest = places.filter(place => !saved.some(entry => savedPlacesApi.samePoint(place, entry))
    && (!transitFirst || !stations.some(entry => savedPlacesApi.samePoint(place, entry))));
  function renderAddresses() {
    if (saved.length) heading("Закладки");
    const colors = saved.length ? new Map(savedPlaces.mapCategories().map(group => [group.id, group.color])) : null;
    for (const entry of saved) {
      const symbol = entry.marker ? window.SloiBookmarkStyle.badge(entry, entry.role, colors.get(entry.categoryId)) : entry.role;
      placeRow(entry, symbol, entry.address);
    }
    if (rest.length && (transitFirst && (stations.length || routes.length) || saved.length)) heading("Места");
    for (const place of rest) placeRow(place, "place", place.name === "Точка на карте" ? savedPlacesApi.coordinates(place) : "");
  }
  if (!transitFirst) renderAddresses();
  if (routes.length || stations.length) heading("Транспорт");
  for (const route of routes) {
    const transportType = route.transportType;
    const typeName = { bus: "Автобус", tram: "Трамвай", trolley: "Троллейбус" }[transportType];
    if (!typeName) continue;
    const sameNumber = routes.some(other => other !== route && other.transportType === transportType && other.settings.route === route.settings.route);
    const button = document.createElement("button"); button.type = "button"; button.className = "place-result transport-result";
    button.dataset.searchResult = "transport:" + route.id;
    const number = document.createElement("strong"); number.className = "transport-result-number"; number.textContent = route.settings.route;
    const kind = document.createElement("span"); kind.className = "transport-result-type";
    const showDetail = (sameNumber || route.savedAt) && route.subtitle;
    kind.textContent = showDetail ? typeName + " · " + route.subtitle : typeName;
    button.append(window.SloiTransportSymbols.create(transportType), number, kind);
    button.setAttribute("aria-label", typeName + " " + route.settings.route + (showDetail ? " · " + route.subtitle : ""));
    button.addEventListener("click", () => openTransportRoute({ type: transportType, number: route.settings.route,
      id: route.settings.routeId, direction: route.settings.direction }, result.query));
    fragment.append(button);
  }
  function placeRow(place, symbol, subtitle) {
    const accessible = subtitle && subtitle !== place.name ? place.name + ", " + subtitle : place.name;
    const history = !place.role && !pendingSaveRole && placeHistoryEntry(place, result.query);
    const row = window.SloiPlacesUI.row({
      name: place.name, subtitle, symbol, accessible,
      directions: !pendingSaveRole && (() => openSearchDirections(place, history)),
      key: (place.kind || place.role || "place") + ":" + place.latitude + "," + place.longitude + ":" + place.name,
      action() {
        if (history) rememberSearch(history);
        choosePlace(place);
      },
    });
    const main = row.querySelector(".place-row") || row;
    if (place.kind) main.dataset.placeKind = place.kind;
    if (place.lines?.[0]) row.style.setProperty("--station-color", place.lines[0].color);
    fragment.append(row);
  }
  for (const station of stations) {
    placeRow(station, window.SloiTransportSymbols.create(station.kind === "metro_station" ? "metro" : station.transportType || "bus"), station.subtitle);
  }
  if (transitFirst) renderAddresses();
  $("clear-query").hidden = !elements.placeQuery.value;
  $("search-start").hidden = Boolean(result.query);
  visibleSearchCount = fragment.querySelectorAll(".place-result").length;
  // As local and network providers finish, retain an already focused or pressed
  // result instead of replacing it between pointerdown and click.
  if (!changedQuery) {
    const previous = new Map([...elements.placeResults.querySelectorAll("[data-search-result]")].map(node => [node.dataset.searchResult, node]));
    for (const row of fragment.querySelectorAll("[data-search-result]")) {
      const old = previous.get(row.dataset.searchResult);
      if (!old) continue;
      const current = old.closest(".place-row-wrap") || old;
      const next = row.closest(".place-row-wrap") || row;
      if (current.isEqualNode(next)) next.replaceWith(current);
    }
  }
  elements.placeResults.replaceChildren(fragment);
  if (changedQuery) $("search-results-panel").scrollTop = 0;
  if (previousKey || previousDirection) {
    const field = previousKey ? "searchResult" : "directionKey";
    [...elements.placeResults.querySelectorAll("button")].find(button =>
      button.dataset[field] === (previousKey || previousDirection))?.focus({ preventScroll: true });
  }
  searchStatus();
}

function queryPlaceSuggestions(query, { signal }) {
  const cancelled = () => Object.assign(new Error("Поиск отменён"), { name: "AbortError" });
  if (signal.aborted) return Promise.reject(cancelled());
  const point = savedPlacesApi.parseCoordinates(query);
  if (point) return Promise.resolve([point]);
  if (/^(?:geo:|https?:\/\/)/i.test(query)) return Promise.resolve([]);
  const center = map?.getCenter();
  if (!window.AndroidHost || typeof window.AndroidHost.searchPlaces !== "function") {
    return window.SloiSearch.webPlaces(query, { signal, center: center ? [center.lng, center.lat] : null, zoom: map?.getZoom() });
  }
  const requestId = String(++searchRequestId);
  // The native bridge intentionally runs only the latest search. Finish older
  // JS callers now as well, rather than leaving their promises until 14s later.
  for (const pending of [...nativePlaceRequests.values()]) pending.finish(cancelled());
  return new Promise((resolve, reject) => {
    const finish = (error, value) => {
      if (!nativePlaceRequests.has(requestId)) return;
      nativePlaceRequests.delete(requestId); clearTimeout(timer); signal.removeEventListener("abort", abort);
      if (error) reject(error); else resolve(value);
    };
    const cancelOwnedNativeRequest = () => {
      if (String(searchRequestId) !== requestId) return;
      searchRequestId++;
      try { window.AndroidHost.cancelPlaceSearch?.(); } catch (_) {}
    };
    const abort = () => {
      if (!nativePlaceRequests.has(requestId)) return;
      cancelOwnedNativeRequest();
      finish(cancelled());
    };
    const timer = setTimeout(() => {
      if (!nativePlaceRequests.has(requestId)) return;
      cancelOwnedNativeRequest();
      finish(new Error("Поиск не отвечает. Проверьте соединение."));
    }, 14000);
    nativePlaceRequests.set(requestId, { finish }); signal.addEventListener("abort", abort, { once: true });
    if (signal.aborted) { abort(); return; }
    try { window.AndroidHost.searchPlaces(JSON.stringify({ requestId, query, limit: 6, latitude: center?.lat, longitude: center?.lng, zoom: map?.getZoom() })); }
    catch (error) { finish(error); }
  });
}

const placeSearchOptions = {
  placeCache: window.SloiSearch.createPlaceCache(() =>
    [offlinePlaceRevision, window.SloiTransitCatalog.revision, typeof window.AndroidHost?.searchPlaces]),
  contextKey() {
    const center = map?.getCenter();
    return center ? `${center.lng.toFixed(2)},${center.lat.toFixed(2)},${Math.round(map.getZoom())}` : "";
  },
};

function placeSearchController() {
  if (!searchController) searchController = window.SloiSearch.create({
    ...placeSearchOptions,
    localFirst: window.SloiTransitSearch.localPlace,
    async places(query, options) {
      // A known line number in a downloaded catalogue needs no geocoder.
      if (!pendingSaveRole && await window.SloiBundledModules.hasCatalogMatch(query, options.signal)) return [];
      return queryPlaceSuggestions(query, options);
    },
    providers: () => [...(window.SloiBundledModules.searchProviders || []), transitSearch],
    debounceMs: 125,
    onResults: renderSearchResults,
    onError(error, provider) {
      if (error?.hasSavedRoutes) return;
      searchErrors.set(provider, provider === "places" ? error.message || "Поиск мест недоступен" : "Транспорт недоступен"); searchStatus();
    },
    onLoading(loading) { searchLoading = loading; elements.placeResults.setAttribute("aria-busy", String(loading)); searchStatus(); },
  });
  return searchController;
}

function cancelSearch() {
  resultPress.reset();
  searchController?.cancel();
  searchRequestId++;
}

function searchPlaces(query, immediate = true) {
  searchSelection++;
  cancelPendingLocation();
  setSearchTab("results");
  $("location-settings").hidden = true;
  searchNeedsRefresh = false;
  searchErrors.clear();
  const controller = placeSearchController();
  return immediate ? controller.submit(query) : controller.input(query);
}

function formatBytes(bytes) {
  const value = Math.max(0, Number(bytes) || 0);
  if (value >= 1073741824) return `${(value / 1073741824).toFixed(1)} ГБ`;
  if (value >= 1048576) return `${(value / 1048576).toFixed(value < 10485760 ? 1 : 0)} МБ`;
  if (value >= 1024) return `${Math.round(value / 1024)} КБ`;
  return `${Math.round(value)} Б`;
}

function cityPackPhase(record) {
  const phases = {
    "import-select": "Выберите ZIP или GeoPackage…",
    "import-copy": `Копирую пакет: ${formatBytes(record.current)}`,
    "import-check": "Проверяю данные…",
    metadata: "Проверяю размер…",
    retry: `Связь прервалась · попытка ${record.current} из ${record.total}`,
    download: `Загружено ${formatBytes(record.current)} из ${formatBytes(record.total)}`,
    extract: "Распаковываю пакет…",
    index: "Готовлю данные города…",
    ready: "Пакет установлен",
  };
  return phases[record.phase] || "Подготавливаю офлайн-пакет…";
}

const russianCount = new Intl.PluralRules("ru");
function countLabel(count, one, few, many) {
  const form = russianCount.select(count);
  return Number(count).toLocaleString("ru-RU") + " " + (form === "one" ? one : form === "few" ? few : many);
}

function totalCityBytes(record) {
  const state = offlinePlaceState;
  const indexes = [state?.streetMap, state?.routeGraph, ...(Array.isArray(state?.packs) ? state.packs : [])];
  return indexes.reduce((total, entry) => entry?.id === record.id && Number(entry.bytes) > 0
    ? total + Number(entry.bytes) : total, Number(record.installedBytes) || 0);
}

function renderOfflinePlacesState() {
  const status = $("offline-place-status"), retry = $("offline-place-retry");
  if (!offlinePlaceState) { status.hidden = true; retry.hidden = true; return; }
  const state = offlinePlaceState;
  const message = state.phase === "error" ? `Поиск на устройстве: ${state.error || "не удалось подготовить данные"}`
    : state.phase === "indexing" ? `Готовлю поиск на устройстве${Number(state.total) > 0 ? ` · ${Math.min(100, Math.floor(Number(state.current) / Number(state.total) * 100))}%` : "…"}`
      : Number(state.rows) > 0 ? `Поиск · ${countLabel(state.rows, "объект", "объекта", "объектов")}`
        : "Адреса и места будут доступны после установки данных города.";
  status.hidden = false;
  if (status.textContent !== message) status.textContent = message;
  retry.hidden = state.phase !== "error";
  const streets = $("street-map-status");
  const building = state.streetPhase === "indexing";
  const failed = state.streetPhase === "error";
  streets.hidden = !building && !failed && !state.streetMap;
  streets.textContent = failed ? "Улицы · " + (state.streetError || "Не удалось подготовить карту")
    : building ? "Готовлю улицы" + (state.streetTotal > 0 ? " · " + Math.min(100, Math.floor(state.streetCurrent / state.streetTotal * 100)) + "%" : "…")
    : state.streetMap ? "Улицы без сети · " + formatBytes(state.streetMap.bytes) : "";
  $("street-map-open").hidden = !state.streetMap;
  $("street-map-retry").hidden = !failed;
  const routes = $("offline-route-status");
  const preparing = state.routePhase === "indexing", error = state.routePhase === "error";
  routes.hidden = !preparing && !error && !state.routeGraph;
  routes.textContent = error ? "Маршруты · " + (state.routeError || "Не удалось подготовить данные")
    : preparing ? "Готовлю маршруты" + (state.routeTotal > 0 ? " · " + Math.min(100, Math.floor(state.routeCurrent / state.routeTotal * 100)) + "%" : "…")
    : state.routeGraph ? "Пешком и на велосипеде без сети · " + formatBytes(state.routeGraph.bytes) : "";
  $("offline-route-retry").hidden = !error;
  for (const control of cityPackControls.values()) control.refreshSize();
}

function renderCityPacks() {
  cityPackControls.clear();
  elements.cityPackList.replaceChildren();
  if (!cityPacks.size) {
    const empty = document.createElement("div");
    empty.className = "city-pack";
    empty.innerHTML = '<div class="city-pack-copy"><strong>Пакеты недоступны</strong><span>Проверьте соединение и откройте меню снова</span></div>';
    elements.cityPackList.append(empty);
    return;
  }
  for (const record of cityPacks.values()) {
    const card = document.createElement("div");
    card.className = "city-pack";
    card.dataset.status = record.status;
    const copy = document.createElement("div");
    copy.className = "city-pack-copy";
    const title = document.createElement("strong");
    title.textContent = record.name || record.id;
    const detail = document.createElement("span");
    const installed = hasInstalledCity(record);
    const downloading = record.status === "downloading";
    const resumable = Number(record.resumeBytes) > 0;
    const downloadSize = formatBytes(record.downloadBytes || record.total);
    let diskSize = formatBytes(totalCityBytes(record));
    const stamp = Date.parse(record.updatedAt || record.date || "");
    const updatedAt = Number.isFinite(stamp) ? new Date(stamp).toLocaleDateString("ru-RU") : "";
    const attribution = record.source && record.license ? record.imported ? " · OSM / ODbL" : " · BBBike / ODbL" : "";
    const describe = () => downloading
      ? cityPackPhase(record)
      : [
        record.status === "error" ? record.error || "Загрузка прервана" : "",
        installed ? `На устройстве · ${diskSize}${updatedAt ? ` · ${updatedAt}` : ""}${attribution}` : "",
        resumable ? `Загружено ${formatBytes(record.resumeBytes)} из ${downloadSize}` : "",
        !installed && !resumable && record.status !== "error"
          ? `Скачать ≈ ${downloadSize}${record.expectedInstalledBytes ? ` · на диске ≈ ${formatBytes(record.expectedInstalledBytes)}` : ""}${attribution}` : "",
      ].filter(Boolean).join("\n");
    detail.textContent = describe();
    const refreshSize = () => {
      if (!installed || downloading || card.dataset.status === "deleting") return;
      const actual = formatBytes(totalCityBytes(record));
      if (diskSize === actual) return;
      diskSize = actual;
      detail.textContent = describe();
    };
    copy.append(title, detail);

    const button = document.createElement("button");
    button.type = "button";
    if (downloading) {
      button.textContent = "Отмена";
      button.addEventListener("click", () => {
        androidHost("cancelCityPack").cancelCityPack(record.id);
      });
    } else {
      button.textContent = resumable ? "Продолжить" : record.status === "error" ? "Повторить" : installed ? "Обновить" : "Скачать";
      button.disabled = !navigator.onLine;
      button.addEventListener("click", () => {
        record.status = "downloading";
        record.phase = "metadata";
        record.current = Number(record.resumeBytes) || 0;
        record.total = record.current ? record.downloadBytes : 0;
        renderCityPacks();
        try { androidHost("downloadCityPack").downloadCityPack(record.id); }
        catch (error) { window.SloiApp.onCityPackError(record.id, error.message); }
      });
    }
    const actions = document.createElement("div"); actions.className = "city-pack-actions";
    actions.append(button);
    if (!downloading && (installed || resumable)) {
      const remove = document.createElement("button");
      remove.type = "button"; remove.className = "is-delete";
      const label = installed ? "Удалить" : "Сбросить";
      remove.textContent = label;
      remove.addEventListener("blur", () => { remove.textContent = label; });
      remove.addEventListener("click", () => {
        if (remove.textContent === label) { remove.textContent = label + "?"; return; }
        card.dataset.status = "deleting";
        for (const control of actions.children) control.disabled = true;
        detail.textContent = installed ? "Удаляю пакет…" : "Удаляю незавершённую загрузку…";
        try {
          if (installed) androidHost("deleteCityPack").deleteCityPack(record.id);
          else androidHost("cancelCityPack").cancelCityPack(record.id);
        } catch (error) { window.SloiApp.onCityPackError(record.id, error.message); }
      });
      actions.append(remove);
    }
    if (typeof window.AndroidHost?.importCityPack === "function") {
      const importButton = document.createElement("button"); importButton.type = "button"; importButton.className = "is-import";
      importButton.textContent = "Из файла"; importButton.disabled = downloading || record.status === "deleting";
      importButton.setAttribute("aria-label", `Импортировать пакет ${record.name || record.id}`);
      importButton.addEventListener("click", () => {
        record.status = "downloading"; record.phase = "import-select"; record.current = 0; record.total = 0; renderCityPacks();
        try { window.AndroidHost.importCityPack(record.id); }
        catch (error) { window.SloiApp.onCityPackError(record.id, error.message); }
      });
      actions.insertBefore(importButton, actions.querySelector(".is-delete"));
    }
    card.append(copy, actions);
    let progress = null;
    if (downloading) {
      progress = document.createElement("progress");
      progress.max = Math.max(1, Number(record.total) || 1);
      progress.value = Math.max(0, Number(record.current) || 0);
      if (!(Number(record.total) > 0)) progress.removeAttribute("value");
      card.append(progress);
    }
    cityPackControls.set(String(record.id), { card, button, detail, progress, refreshSize });
    elements.cityPackList.append(card);
  }
}

function requestCityPacks() {
  try {
    androidHost("listCityPacks").listCityPacks();
  } catch (error) {
    console.debug("City packs unavailable", error);
    elements.cityPackList.innerHTML = '<p class="control-note">Пакеты городов доступны в Android-приложении.</p>';
  }
}

const buildingDetail = Object.freeze({ fullScaleMeters: 200, flatScaleMeters: 250 });
const viewportMaxTiles = 96;
const sceneLayers = { flat: "buildings-flat", extrusion: "buildings-3d", numbers: "building-numbers" };

function viewportLayers() {
  return [...viewport.loaded.values()].map(entry => entry.layers).filter(Boolean);
}

// Insert directly into the current buildings group even if a user moved it
// above or below another layer. Empty cells have no MapLibre resources.
function viewportInsertBeforeLayer() {
  const after = viewportLayers().at(-1)?.extrusion || sceneLayers.extrusion;
  const order = map.getLayersOrder();
  const index = order.indexOf(after);
  return index < 0 ? "module-anchor" : order[index + 1];
}

function buildingColors() {
  const palette = window.SloiBasemap.buildingPalette(state.basemap, offlineBasemap.isUsingStreets() ? 1 : state.buildingOpacity);
  if (state.confidence) palette.fill = palette.roof = confidenceColor;
  return palette;
}

// Data-driven heights are physical metres. Assign once, since replacing them
// invalidates the source's entire tile cache, even for invisible layers.
function extrusionPaint(vector = false) {
  const meters = field => ["max", 0, ["min", 850, ["to-number", ["get", field], 0]]];
  return {
    "fill-extrusion-color": buildingColors().roof,
    "fill-extrusion-height": vector ? meters("render_height") : ["get", "height"],
    "fill-extrusion-base": vector ? meters("render_min_height") : ["get", "min_height"],
    "fill-extrusion-opacity": buildingAlpha(),
    "fill-extrusion-opacity-transition": { duration: 0, delay: 0 },
    "fill-extrusion-vertical-gradient": false,
  };
}

function buildingScale() {
  return window.SloiMapCamera.scaleMeters(map.getCenter().lat, map.getZoom());
}

function volumeLimit() {
  return distances.value("buildings") || buildingDetail.flatScaleMeters;
}

function buildingAlpha(scale = buildingScale()) {
  const far = volumeLimit(), near = far * (buildingDetail.fullScaleMeters / buildingDetail.flatScaleMeters);
  if (scale <= near || state.mode !== "3d") return state.buildingOpacity;
  const t = Math.max(0, (far - scale) / (far - near));
  // Only the narrow fade band can issue paint writes during a gesture.
  return state.buildingOpacity * (Math.round(48 * t * t * (3 - 2 * t)) / 48);
}

function windNeedsLocalBuildings() {
  return windUI?.needsBuildings() && (offlineBasemap.isUsingStreets() || !navigator.onLine);
}

function needsLocalBuildings() {
  // The local city street source has no footprints. The online map does.
  return mapReady && (windNeedsLocalBuildings()
    || (state.mode === "3d" && buildingScale() < volumeLimit())
    || (offlineBasemap.isUsingStreets() && buildingScale() < buildingDetail.flatScaleMeters));
}

// A house can have a different estimated height in each source. Acquiring
// local coverage requires the whole visible grid. Keeping it only requires
// roofs already being drawn in the overlapping part of the next view.
let activeRoofs = null;

function preferVectorRoofs() {
  // City features carry height provenance and geometry used to cast shadows.
  // Ordinary browsing needs only one 3D source, including after moveend.
  return !state.confidence && !shadowExtensionActive && !(data && !data.background);
}

function useVectorInsteadOfCity(bounds) {
  if (!state.buildings || state.mode !== "3d" || offlineBasemap.isUsingStreets()
    || !preferVectorRoofs() || windNeedsLocalBuildings()) return false;
  if (!hasVectorRoofs(undefined, viewport.vectorOnly)) return false;
  if (activeRoofs !== viewport || !canKeepLocalRoofs(bounds)) return true;
  // A full alternative may have arrived during a gesture. Remember it
  // here as well as on source events, before zooming out drops z14.
  viewport.vectorBackup = true;
  return false;
}

function canKeepLocalRoofs(bounds) {
  // A pending edge can fill in. A failed cell or the edge of the
  // installed city cannot, so allow the complete fallback to take over.
  if (viewport.blockedSignature && viewport.blockedSignature === viewport.signature) return false;
  const pack = viewport.pack?.bounds;
  if (pack && (bounds.west < pack.west || bounds.south < pack.south
    || bounds.east > pack.east || bounds.north > pack.north)) return false;
  for (const id of viewport.failures.keys()) {
    if (boundsIntersect(viewport.desired.get(id)?.bounds, bounds)) return false;
  }
  for (const entry of viewport.loaded.values()) {
    if (entry.renderable && boundsIntersect(entry.bounds, bounds)) return true;
  }
  return false;
}

function sceneRoofCoverage(bounds) {
  const [sw, ne] = data.region.bounds;
  if (sw[0] <= bounds.west && sw[1] <= bounds.south && ne[0] >= bounds.east && ne[1] >= bounds.north) return true;
  // Only the automatic shadow layer can extend an overlapping scene.
  if (activeRoofs !== data || !shadowExtensionActive || !boundsIntersect(data.roofBounds, bounds)) return false;
  return shadowViewSupported() && !(shadowFailureBounds && Date.now() < shadowRetryAt
    && window.SloiShadowViewport.contains(shadowFailureBounds, currentViewportBox()));
}

function buildingView(scale = buildingScale()) {
  const near = state.buildings && scale < buildingDetail.flatScaleMeters;
  const volume = near && state.mode === "3d" && scale < volumeLimit();
  const flat = near && !volume;
  const localFlat = flat && offlineBasemap.isUsingStreets();
  const hasScene = Boolean(data?.buildings.features.length);
  const bounds = (volume || localFlat) && (hasScene || viewport.loaded.size) ? viewportBounds() : null;
  const vectorAvailable = volume && (hasScene || viewport.desired.size > 0 || viewport.loaded.size > 0)
    && !offlineBasemap.isUsingStreets();
  // Keep an existing local roof until it leaves the view. Otherwise a
  // usable vector roof must not be replaced by a late native batch just
  // because the camera stopped moving.
  const keepLocal = volume && bounds && activeRoofs === viewport && canKeepLocalRoofs(bounds);
  const ordinary = preferVectorRoofs();
  const vectorReady = vectorAvailable && !keepLocal && hasVectorRoofs(undefined, ordinary || activeRoofs === "vector");
  const keepVector = vectorReady && (ordinary || (activeRoofs === "vector" && (mapTouchActive || map.isMoving())));
  // On a slow network, a city roof can be the first one actually shown
  // while other city cells still load. Do not overwrite it when MVT wins
  // the race against those neighbours.
  const fromViewport = !keepVector && bounds && (keepLocal || hasViewportBuildings(bounds)
    || (volume && !vectorReady && !hasScene && canKeepLocalRoofs(bounds)));
  const sceneCoversView = !keepVector && !fromViewport && hasScene && bounds && sceneRoofCoverage(bounds);
  const base = volume && !sceneCoversView && !fromViewport;
  // A street-only city pack has no building fallback. Show each local cell
  // as it arrives there, or when the network has no usable roofs.
  const vectorFallback = base && vectorReady;
  const holdLocal = volume && !fromViewport && (sceneCoversView || vectorFallback);
  const owner = !volume ? null : fromViewport ? viewport : sceneCoversView ? data : vectorFallback ? "vector" : null;
  return { volume, flat, localFlat, fromViewport, alpha: buildingAlpha(scale), base, owner,
    holdLocal, holdScene: hasScene && vectorFallback };
}

let buildingViewKey = "", buildingViewAlpha;
function updateBuildingVisibility(force = false, scale) {
  if (!mapReady) return;
  const { volume, flat, localFlat, fromViewport, alpha, base, owner, holdLocal, holdScene } = buildingView(scale);
  activeRoofs = owner;
  // An empty GeoJSON source still generates clipping masks for every tile.
  // Check the actual source; it can also be populated outside a scene bundle.
  const showScene = !fromViewport && map.getSource("buildings")?._data?.features?.length !== 0;
  const key = [volume, flat, localFlat, showScene, base, holdLocal, holdScene].join("/");
  const visibilityChanged = force || key !== buildingViewKey;
  const opacityChanged = visibilityChanged || alpha !== buildingViewAlpha;
  if (!visibilityChanged && !opacityChanged) return;
  buildingViewKey = key;
  buildingViewAlpha = alpha;
  // The opacity changes over dozens of zoom steps. Visibility only
  // changes at a threshold or when a different data source takes over.
  // Layout changes reload the shared vector source. Only an explicit
  // layer toggle should do that. A camera move or handover just changes
  // opacity. MapLibre skips the extrusion draw entirely at zero opacity.
  if (visibilityChanged) setLayerVisibility("basemap-volumes", state.buildings);
  if (opacityChanged) setPaintIfChanged("basemap-volumes", "fill-extrusion-opacity", base ? alpha : 0);
  for (const ids of [sceneLayers, ...viewportLayers()]) {
    if (visibilityChanged) {
      const scene = ids === sceneLayers;
      const available = !scene || showScene;
      const footprint = scene ? flat : localFlat;
      setLayerVisibility(ids.flat, footprint && available);
      setLayerVisibility(ids.extrusion, volume && available);
      setLayerVisibility(ids.numbers, (footprint || volume) && available);
    }
    if (opacityChanged) setPaintIfChanged(ids.extrusion, "fill-extrusion-opacity",
      (ids === sceneLayers ? holdScene : holdLocal) ? 0 : alpha);
  }
  if (!volume && !localFlat && viewport.requestId) {
    cancelViewportRequest();
    viewport.signature = null;
  }
}

function cityPackBounds(record) {
  const bounds = record?.bounds;
  if (Array.isArray(bounds) && validLonLat(bounds[0]) && validLonLat(bounds[1])) {
    return { west: bounds[0][0], south: bounds[0][1], east: bounds[1][0], north: bounds[1][1] };
  }
  if (!bounds || ![bounds.west, bounds.south, bounds.east, bounds.north].every(Number.isFinite)) return null;
  if (bounds.west >= bounds.east || bounds.south >= bounds.north) return null;
  return { west: bounds.west, south: bounds.south, east: bounds.east, north: bounds.north };
}

function hasInstalledCity(record) {
  // A download, import or failed update can coexist with a valid installed
  // revision. It remains usable until native publishes the replacement.
  return record?.status === "installed" || (["downloading", "error"].includes(record?.status)
    && Number(record.installedBytes) > 0 && Boolean(record.revision));
}

function activeInstalledPack() {
  for (const record of cityPacks.values()) {
    const bounds = cityPackBounds(record);
    if (hasInstalledCity(record) && bounds) {
      return {
        id: String(record.id),
        bounds,
        // Newer native catalogues expose revision directly. Older catalogues do not,
        // so tile responses establish the revision for this viewport epoch.
        revision: typeof record.revision === "string" && record.revision ? record.revision : null,
        catalogRevision: String(record.revision || record.updatedAt || record.date || record.installedBytes || "installed"),
      };
    }
  }
  return null;
}

function viewportBounds() {
  const bounds = map?.getBounds();
  if (!bounds) return null;
  return { west: bounds.getWest(), south: bounds.getSouth(), east: bounds.getEast(), north: bounds.getNorth() };
}

function boundsIntersect(a, b) {
  return a && b && a.west < b.east && a.east > b.west && a.south < b.north && a.north > b.south;
}

function viewportTileZoom(zoom) {
  // Building geometry is identical at these levels. A fixed grid keeps the
  // same sources alive through zoom instead of deleting and reloading a city.
  return 15;
}

function canonicalTileX(x, z) {
  const width = 2 ** z;
  return ((x % width) + width) % width;
}

function longitudeToTileX(longitude, z) {
  return (longitude + 180) / 360 * (2 ** z);
}

function latitudeToTileY(latitude, z) {
  const safeLatitude = Math.max(-85.05112878, Math.min(85.05112878, latitude));
  const radians = safeLatitude * Math.PI / 180;
  return (1 - Math.asinh(Math.tan(radians)) / Math.PI) / 2 * (2 ** z);
}

function tileBounds(z, x, y) {
  const width = 2 ** z;
  const west = x / width * 360 - 180;
  const east = (x + 1) / width * 360 - 180;
  const north = Math.atan(Math.sinh(Math.PI * (1 - 2 * y / width))) * 180 / Math.PI;
  const south = Math.atan(Math.sinh(Math.PI * (1 - 2 * (y + 1) / width))) * 180 / Math.PI;
  return { west, south, east, north };
}

function viewportTileId(z, x, y) {
  return `${z}/${x}/${y}`;
}

function viewportTileCenterDistance(tile, center) {
  const width = 2 ** tile.z;
  const centerX = longitudeToTileX(center.lng, tile.z);
  const centerY = latitudeToTileY(center.lat, tile.z);
  const rawX = Math.abs(tile.x + .5 - centerX);
  const dx = Math.min(rawX, width - rawX);
  const dy = tile.y + .5 - centerY;
  return dx * dx + dy * dy;
}

function parseViewportTileId(tileId) {
  const match = /^(15|16|17|18)\/(\d+)\/(\d+)$/.exec(String(tileId));
  if (!match) return null;
  const z = Number(match[1]);
  const x = Number(match[2]);
  const y = Number(match[3]);
  const width = 2 ** z;
  if (!Number.isSafeInteger(x) || !Number.isSafeInteger(y) || x < 0 || x >= width || y < 0 || y >= width) return null;
  return { id: `${z}/${x}/${y}`, z, x, y, bounds: tileBounds(z, x, y) };
}

function desiredViewportTiles(bounds, packBounds, z) {
  const width = 2 ** z;
  const minX = Math.floor(longitudeToTileX(bounds.west, z)) - 1;
  const maxX = Math.floor(longitudeToTileX(bounds.east, z)) + 1;
  const minY = Math.max(0, Math.floor(latitudeToTileY(bounds.north, z)) - 1);
  const maxY = Math.min(width - 1, Math.floor(latitudeToTileY(bounds.south, z)) + 1);
  const tiles = new Map();
  for (let rawX = minX; rawX <= maxX; rawX += 1) {
    const x = canonicalTileX(rawX, z);
    for (let y = minY; y <= maxY; y += 1) {
      const id = viewportTileId(z, x, y);
      const tile = { id, z, x, y, bounds: tileBounds(z, x, y) };
      if (boundsIntersect(tile.bounds, packBounds)) tiles.set(id, tile);
    }
  }
  return tiles;
}

function viewportLayerIds(tileId) {
  const tile = parseViewportTileId(tileId);
  if (!tile) return null;
  const suffix = `${tile.z}-${tile.x}-${tile.y}`;
  return { source: `viewport-buildings-${suffix}`, flat: `viewport-buildings-flat-${suffix}`,
    extrusion: `viewport-buildings-3d-${suffix}`, numbers: `viewport-building-numbers-${suffix}` };
}

function installBuildingHover(buildingInfo) {
  // A delegated enter/leave pair runs two spatial queries per layer on
  // every mouse move. Query all visible buildings once, even with a city pack.
  const hover = window.matchMedia("(any-hover: hover)");
  const base = [sceneLayers.flat, sceneLayers.extrusion, "basemap-volumes",
    "base-light:building", "base-dark:building", ...buildingInfo.baseNumberLayers];
  const canvas = map.getCanvas();
  function reset() {
    if (canvas.style.cursor === "pointer") canvas.style.cursor = "";
  }
  function move(event) {
    if (!hover.matches || mapTouchActive || map.isMoving() || event.originalEvent?.buttons) return reset();
    const ids = base.slice();
    for (const { layers } of viewport.loaded.values()) {
      if (layers) ids.push(layers.flat, layers.extrusion);
    }
    const layers = ids.filter(id => {
      const layer = map.getLayer(id);
      return layer && layer.visibility !== "none";
    });
    if (layers.length && map.queryRenderedFeatures(event.point, { layers }).length) {
      if (canvas.style.cursor !== "pointer") canvas.style.cursor = "pointer";
    } else reset();
  }
  map.on("mousemove", move);
  map.on("mouseout", reset);
  map.on("movestart", reset);
}

function removeViewportTile(tileId) {
  if (!mapReady) return;
  const ids = viewportLayerIds(tileId);
  if (!ids) return;
  if (map.getLayer(ids.numbers)) map.removeLayer(ids.numbers);
  for (const layerId of [ids.flat, ids.extrusion]) {
    if (map.getLayer(layerId)) map.removeLayer(layerId);
  }
  if (map.getSource(ids.source)) map.removeSource(ids.source);
}

function cancelViewportReads(keep) {
  viewport.retry.length = 0;
  for (const [id, controller] of viewport.reads) {
    if (keep?.has(id)) continue;
    viewport.reads.delete(id);
    controller.abort();
  }
}

function cancelViewportRequest(keep) {
  window.clearTimeout(viewport.timer);
  viewport.timer = null;
  const requestId = viewport.requestId;
  if (requestId) {
    try {
      androidHost("cancelViewportBuildings").cancelViewportBuildings();
    } catch (error) {
      console.debug("Viewport cancellation unavailable", error);
    }
  }
  viewport.pending.clear();
  cancelViewportReads(keep);
  viewport.requestId = null;
}

function discardViewportTiles(cancel = false) {
  viewport.vectorOnly = false;
  viewport.vectorBackup = false;
  if (activeRoofs === viewport) activeRoofs = null;
  if (cancel) cancelViewportRequest();
  else {
    window.clearTimeout(viewport.timer);
    viewport.timer = null;
    viewport.pending.clear();
    cancelViewportReads();
    viewport.requestId = null;
  }
  for (const tileId of viewport.loaded.keys()) removeViewportTile(tileId);
  viewport.loaded.clear();
  viewport.failures.clear();
  windUI?.invalidate();
  viewport.desired.clear();
  viewport.pack = null;
  viewport.packRevision = null;
  elements.dataStatus.textContent = sceneDataStatus;
}

function hasVectorRoofs(cache = map.style?.sourceCaches?.openmaptiles, retain = false) {
  if (!cache) return false;
  // A single available vector tile cannot stand in for a missing quarter
  // of the map. Keep drawing local cells while that area has no parent.
  for (const id in cache._tiles) {
    const tile = cache._tiles[id];
    if (retain && tile.state !== "errored") continue;
    if (!tile.aborted && !tile.hasData() && !cache.hasRenderableParent(tile.tileID)) return false;
  }
  return window.SloiBasemap.hasRenderableTile(cache, tile => tile?.buckets?.["basemap-volumes"]);
}

function hasViewportBuildings(bounds) {
  // An owner cell can contain a footprint extending into another cell.
  // Check both the visible grid and the actual geometry envelopes. The
  // prefetch margin alone must never delay the handover.
  const z = viewportTileZoom(map.getZoom());
  const left = Math.floor(longitudeToTileX(bounds.west, z)), right = Math.ceil(longitudeToTileX(bounds.east, z));
  const top = Math.floor(latitudeToTileY(bounds.north, z)), bottom = Math.ceil(latitudeToTileY(bounds.south, z));
  if ((right - left) * (bottom - top) > viewport.loaded.size) return false;
  for (let x = left; x < right; x++) for (let y = top; y < bottom; y++) {
    if (!viewport.loaded.has(viewportTileId(z, canonicalTileX(x, z), y))) return false;
  }
  let found = false;
  for (const entry of viewport.loaded.values()) {
    if (!entry.layers || !boundsIntersect(entry.bounds, bounds)) continue;
    if (!entry.settled) return false;
    if (entry.ready) found = true;
  }
  return found;
}

// SourceCache changes its visible tiles during a camera update. Read the
// final set after synchronous loading events, including re-entry on a pan.
const changedBuildingSources = new Set();
function viewportSourceReady(event) {
  const source = event.sourceId;
  if (!(source === "openmaptiles" || source?.startsWith("viewport-buildings-"))) return;
  if (!viewport.loaded.size && !data?.buildings.features.length && !viewport.requestId && !viewport.vectorOnly) return;
  const scheduled = changedBuildingSources.size > 0;
  changedBuildingSources.add(source);
  if (scheduled) return;
  queueMicrotask(() => {
    const vectorChanged = changedBuildingSources.has("openmaptiles");
    let changed = vectorChanged;
    for (const sourceId of changedBuildingSources) {
      if (sourceId === "openmaptiles") continue;
      const id = sourceId.slice("viewport-buildings-".length).replaceAll("-", "/");
      const entry = viewport.loaded.get(id);
      const cache = map.style?.sourceCaches?.[sourceId];
      if (!entry?.layers || !cache) continue;
      const tiles = Object.values(cache._tiles);
      const settled = map.getSource(sourceId)?.loaded() && tiles.every(tile =>
        tile.aborted || tile.hasData() || cache.hasRenderableParent(tile.tileID));
      const renderable = window.SloiBasemap.hasRenderableTile(cache, tile => {
        const buckets = tile?.buckets;
        return buckets?.[entry.layers.extrusion] || buckets?.[entry.layers.flat];
      });
      if (entry.renderable !== renderable || entry.settled !== settled) changed = true;
      entry.renderable = renderable;
      entry.ready = settled && renderable;
      entry.settled = settled;
    }
    changedBuildingSources.clear();
    if (changed && (viewport.loaded.size || data?.buildings.features.length)) updateBuildingVisibility();
    // A vector tile may arrive after the city request started, or turn
    // out to be empty after camera release. Reconcile only on a change
    // of coverage, outside MapLibre's synchronous source updates.
    if (vectorChanged && (viewport.pack || viewport.vectorOnly) && mapReady && !document.hidden
      && !mapTouchActive && !map.isMoving() && needsLocalBuildings()) {
      if (useVectorInsteadOfCity(viewportBounds()) !== viewport.vectorOnly) refreshViewportTiles();
    }
  });
}

function buildingBounds(buildings) {
  const bounds = { west: 180, east: -180, north: -90, south: 90 };
  function include(ring) {
    for (const [x, y] of ring) {
      bounds.west = Math.min(bounds.west, x);
      bounds.east = Math.max(bounds.east, x);
      bounds.south = Math.min(bounds.south, y);
      bounds.north = Math.max(bounds.north, y);
    }
  }
  for (const { geometry } of buildings.features) {
    if (geometry.type === "Polygon") include(geometry.coordinates[0]);
    else for (const polygon of geometry.coordinates) include(polygon[0]);
  }
  return bounds;
}

// MapLibre 4.7 consults hasTile for each source before asking the worker
// to build buckets. Restrict this GeoJSON source to the geometry envelope
// plus its 128/512 buffer. Ownership by interior point means the footprint
// can extend beyond the original z15 cell, including into a neighbour.
function restrictBuildingTiles(source, bounds) {
  const west = longitudeToTileX(bounds.west, 0), east = longitudeToTileX(bounds.east, 0);
  const north = latitudeToTileY(bounds.north, 0), south = latitudeToTileY(bounds.south, 0);
  source.hasTile = id => {
    const { x, y, z } = id.canonical;
    const size = 2 ** z;
    return y + 1.25 >= north * size && y - .25 <= south * size
      && (x + 1.25 >= west * size && x - .25 <= east * size
        || x === 0 && 1.25 >= (1 - east) * size || x === size - 1 && 1.25 >= west * size);
  };
}

function updateViewportStatus() {
  if (viewport.blockedSignature && viewport.blockedSignature === viewport.signature) {
    elements.dataStatus.textContent = viewport.error || "Приблизьте карту для 3D-зданий";
    return;
  }
  if (!viewport.pack || !viewport.desired.size) return;
  if (viewport.failures.size) {
    const bounds = viewportBounds();
    for (const [id, message] of viewport.failures) {
      if (boundsIntersect(viewport.desired.get(id)?.bounds, bounds)) {
        elements.dataStatus.textContent = message;
        return;
      }
    }
  }
  let count = 0, loaded = 0;
  for (const [tileId, entry] of viewport.loaded) {
    if (viewport.desired.has(tileId)) { count += entry.featureCount; loaded++; }
  }
  elements.dataStatus.textContent = `${count} зданий · офлайн-пакет · ${loaded}/${viewport.desired.size} тайлов`;
}

function disableViewportForCurrentSignature(message) {
  viewport.error = message;
  viewport.blockedSignature = viewport.signature;
  cancelViewportRequest();
  applyMapState();
  updateViewportStatus();
}

function finishViewportTile(id, error = null) {
  if (!viewport.pending.delete(id)) return;
  viewport.reads.delete(id);
  if (error) {
    viewport.failures.set(id, error);
    if (activeRoofs === viewport) updateBuildingVisibility();
  }
  // A failed or dense neighbour must not discard the rest of the batch.
  // Native completion can precede the last asynchronous file read.
  if (!viewport.pending.size) {
    viewport.requestId = null;
    // A new native batch replaces the previous one. Finish the current
    // batch first, then request only the files lost during a handover.
    if (viewport.retry.length) {
      requestBuildingCells(viewport.retry.splice(0));
      return;
    }
    windUI?.invalidate();
  }
  updateViewportStatus();
}

function validateViewportTile(payload, expectedTile, pack) {
  const tile = payload?.tile;
  const responsePack = payload?.pack;
  const buildings = payload?.buildings;
  if (payload?.schemaVersion !== 1 || tile?.id !== expectedTile.id
    || tile.z !== expectedTile.z || tile.x !== expectedTile.x || tile.y !== expectedTile.y
    || responsePack?.id !== pack.id || typeof responsePack.revision !== "string" || !responsePack.revision
    || buildings?.type !== "FeatureCollection" || !Array.isArray(buildings.features)
    || !Number.isInteger(payload.featureCount) || payload.featureCount !== buildings.features.length
    || !Array.isArray(tile.bounds) || tile.bounds.length !== 2
    || !validLonLat(tile.bounds[0]) || !validLonLat(tile.bounds[1])) {
    return false;
  }
  const bounds = { west: tile.bounds[0][0], south: tile.bounds[0][1], east: tile.bounds[1][0], north: tile.bounds[1][1] };
  const expected = expectedTile.bounds;
  const close = (a, b) => Math.abs(a - b) < 0.000001;
  if (!close(bounds.west, expected.west) || !close(bounds.south, expected.south)
    || !close(bounds.east, expected.east) || !close(bounds.north, expected.north)) return false;
  if (pack.revision && responsePack.revision !== pack.revision) return false;
  if (viewport.packRevision && responsePack.revision !== viewport.packRevision) return false;
  return buildings.features.every((feature) => feature?.type === "Feature"
    && validPolygonGeometry(feature.geometry)
    && Number.isFinite(feature.properties?.height)
    && Number.isFinite(feature.properties?.min_height ?? 0));
}

function releaseBuildingCell(id) {
  if (viewport.loaded.get(id)?.layers) removeViewportTile(id);
  viewport.loaded.delete(id);
}

// Keep a small strip of recently used sources for an immediate reverse
// pan. Reserve space for every requested cell before retaining any extras.
function retainBuildingCells(desired, capacity, priority) {
  const spare = Math.min(economyMode ? 4 : 9, capacity - desired.size);
  const previous = [];
  for (const id of viewport.loaded.keys()) {
    if (desired.has(id)) continue;
    const tile = viewport.desired.get(id);
    if (tile && spare > 0) previous.push(tile);
    else releaseBuildingCell(id);
  }
  if (previous.length > spare) {
    previous.sort(priority);
    for (let i = spare; i < previous.length; i++) releaseBuildingCell(previous[i].id);
  }
}

function addViewportTile(tileId, payload) {
  const ids = viewportLayerIds(tileId);
  if (!ids || !mapReady) return false;
  const budget = viewportBudget();
  const byteSize = payload.featureCount ? (payload._byteSize || JSON.stringify(payload.buildings).length * 2) : 0;
  let features = payload.featureCount;
  let bytes = byteSize;
  for (const [id, entry] of viewport.loaded) {
    if (id !== tileId) { features += entry.featureCount; bytes += entry.byteSize || 0; }
  }
  const fits = () => features <= budget.features && bytes <= budget.bytes;
  if (!fits() && payload.featureCount <= budget.features && byteSize <= budget.bytes) {
    // File reads can finish out of order. A speculative neighbour may not
    // take the last available bytes away from a visible building.
    const bounds = viewportBounds();
    const visible = boundsIntersect(viewport.desired.get(tileId)?.bounds, bounds);
    const candidates = [];
    for (const [id, entry] of viewport.loaded) {
      if (id === tileId || !entry.featureCount || boundsIntersect(entry.bounds, bounds)) continue;
      const cell = viewport.desired.get(id);
      if (!cell || (visible && !boundsIntersect(cell.bounds, bounds))) candidates.push(id);
    }
    candidates.sort((a, b) => Number(viewport.desired.has(a)) - Number(viewport.desired.has(b)));
    const evict = [];
    for (const id of candidates) {
      const entry = viewport.loaded.get(id);
      features -= entry.featureCount;
      bytes -= entry.byteSize || 0;
      evict.push(id);
      if (fits()) break;
    }
    if (fits()) for (const id of evict) releaseBuildingCell(id);
  }
  if (!fits()) {
    throw new Error("Слишком плотный район для текущего режима. Приблизьте карту.");
  }
  if (viewport.loaded.has(tileId)) {
    removeViewportTile(tileId);
    viewport.loaded.delete(tileId);
  }
  if (!payload.featureCount) {
    viewport.loaded.set(tileId, { featureCount: 0, byteSize: 0 });
    updateBuildingVisibility();
    return true;
  }
  const before = viewportInsertBeforeLayer();
  const color = buildingColors();
  const { localFlat, volume, holdLocal } = buildingView();
  const bounds = buildingBounds(payload.buildings);
  // Local footprints have the same detail at every street zoom. Keep
  // precise geometry and reuse the z16 buckets (including house numbers)
  // instead of sending the same buildings back through workers at z17–19.
  map.addSource(ids.source, { type: "geojson", data: payload.buildings, buffer: 128, maxzoom: 16, tolerance: 0 });
  const source = map.getSource(ids.source);
  source.reparseOverscaled = false;
  restrictBuildingTiles(source, bounds);
  map.addLayer({
    id: ids.flat,
    type: "fill",
    source: ids.source,
    layout: { visibility: localFlat ? "visible" : "none" },
    paint: { "fill-color": color.fill, "fill-opacity": state.buildingOpacity, "fill-outline-color": color.outline },
  }, before);
  map.addLayer({
    id: ids.extrusion,
    type: "fill-extrusion",
    source: ids.source,
    layout: { visibility: volume ? "visible" : "none" },
    paint: { ...extrusionPaint(), ...(holdLocal ? { "fill-extrusion-opacity": 0 } : {}) },
  }, before);
  if (payload.buildings.features.some(feature => feature.properties?.house_number)) {
    const numbers = window.SloiBuildingInfo.labelLayer(ids.numbers, ids.source, state.basemap);
    numbers.layout.visibility = volume || localFlat ? "visible" : "none";
    map.addLayer(numbers, "building-numbers");
  }
  viewport.loaded.set(tileId, { featureCount: payload.featureCount, byteSize, bounds, layers: ids, ready: false, settled: false,
    features: payload.buildings.features });
  return true;
}

function refreshViewportTiles() {
  if (!mapReady || document.hidden || mapTouchActive || map.isMoving()) return;
  const pack = activeInstalledPack();
  const bounds = viewportBounds();
  const zoom = map.getZoom();
  if (!pack || !bounds || (!state.buildings && !windUI?.needsBuildings()) || !boundsIntersect(bounds, pack.bounds)) {
    if (viewport.requestId || viewport.loaded.size || viewport.vectorOnly) {
      discardViewportTiles(true);
      viewport.signature = null;
      viewport.blockedSignature = null;
      applyMapState();
    }
    return;
  }
  const needed = needsLocalBuildings();
  // A late vector response must not change a visible city roof. Once the
  // camera goes flat we can free those cells, even if the distant tiles
  // no longer contain any roofs. Keep the warm cache on street-only maps.
  const releaseHidden = !needed && viewport.vectorBackup && preferVectorRoofs() && !offlineBasemap.isUsingStreets();
  if (releaseHidden || (needed && useVectorInsteadOfCity(bounds))) {
    if (viewport.pack || viewport.requestId || viewport.loaded.size) {
      discardViewportTiles(true);
      viewport.signature = viewport.blockedSignature = null;
      updateBuildingVisibility();
    }
    viewport.vectorOnly = true;
    return;
  }
  if (!needed) {
    cancelViewportRequest();
    viewport.signature = null;
    updateBuildingVisibility();
    return;
  }
  viewport.vectorOnly = false;
  const z = viewportTileZoom(zoom);
  let desired = desiredViewportTiles(bounds, pack.bounds, z);
  const capacity = Math.min(viewportMaxTiles, viewportBudget().tiles);
  const center = map.getCenter();
  const priority = (left, right) => Number(boundsIntersect(right.bounds, bounds)) - Number(boundsIntersect(left.bounds, bounds))
    || viewportTileCenterDistance(left, center) - viewportTileCenterDistance(right, center)
    || left.id.localeCompare(right.id);
  // The surrounding ring is speculative. Trim it before refusing a view
  // whose actual on-screen cells would fit, including in economy mode.
  if (desired.size > capacity) {
    const ordered = [...desired.values()].sort(priority);
    if (!boundsIntersect(ordered[capacity].bounds, bounds)) {
      desired = new Map(ordered.slice(0, capacity).map(tile => [tile.id, tile]));
    }
  }
  const signature = `${pack.id}|${pack.catalogRevision}|${z}|${[...desired.keys()].sort().join(",")}`;
  if (desired.size > capacity) {
    viewport.signature = signature;
    disableViewportForCurrentSignature("Приблизьте карту для 3D-зданий");
    return;
  }
  if (viewport.blockedSignature === signature) {
    updateViewportStatus();
    return;
  }
  if (viewport.signature === signature) {
    updateViewportStatus();
    return;
  }

  const samePack = viewport.pack && viewport.pack.id === pack.id
    && viewport.pack.catalogRevision === pack.catalogRevision;
  if (!samePack) {
    discardViewportTiles(true);
    viewport.packRevision = null;
  } else {
    // The bridge may have already delivered URLs for cells shared by both
    // views. Keep their reads only under a known, unchanged pack revision.
    cancelViewportRequest(pack.revision && pack.revision === viewport.pack.revision ? desired : null);
    retainBuildingCells(desired, capacity, priority);
  }
  viewport.signature = signature;
  viewport.blockedSignature = null;
  viewport.error = null;
  viewport.failures.clear();
  viewport.pack = pack;
  viewport.desired = desired;
  const tiles = [...desired.values()]
    .filter((tile) => !viewport.loaded.has(tile.id))
    .filter(tile => !viewport.reads.has(tile.id))
    .sort(priority);
  for (const id of viewport.reads.keys()) viewport.pending.add(id);
  updateBuildingVisibility();
  if (!tiles.length && !viewport.pending.size) {
    updateViewportStatus();
    return;
  }
  requestBuildingCells(tiles);
}

function requestBuildingCells(tiles) {
  const requestId = `viewport-${++viewport.epoch}`;
  viewport.requestId = requestId;
  if (!tiles.length) { updateViewportStatus(); return; }
  for (const tile of tiles) viewport.pending.add(tile.id);
  try {
    androidHost("requestViewportBuildings").requestViewportBuildings(JSON.stringify({
      requestId,
      tiles: tiles.map(({ z: tileZoom, x, y }) => ({ z: tileZoom, x, y })),
    }));
    updateViewportStatus();
  } catch (error) {
    disableViewportForCurrentSignature(`Не удалось загрузить 3D-здания: ${error.message}. Приблизьте карту.`);
  }
}

function scheduleViewportTiles() {
  window.clearTimeout(viewport.timer);
  if (mapTouchActive || !mapReady || map.isMoving() || document.hidden) return;
  if (!viewport.loaded.size && !viewport.requestId && !activeInstalledPack()) return;
  viewport.timer = window.setTimeout(refreshViewportTiles, 48);
}

async function readGeneratedJson(url) {
  return readLocalJson(url, "/generated/", "результату");
}

async function readViewportJson(url, controller) {
  return readLocalJson(url, "/viewport/", "viewport-тайлу", { maxBytes: 4 * 1024 * 1024, measure: true, controller });
}

Object.assign(window.SloiApp, {
  onOfflinePlacesState(payload) {
    try {
      const state = typeof payload === "string" ? JSON.parse(payload) : payload;
      if (!state || typeof state !== "object") return;
      const revision = String(state.revision || state.signature || "");
      const changed = revision !== offlinePlaceRevision;
      offlinePlaceState = state; offlinePlaceRevision = revision;
      window.SloiOfflinePlacesRevision = revision;
      window.SloiLocalRouting.update(state.routeGraph);
      offlineBasemap.setStreetMap(state.streetMap);
      renderOfflinePlacesState();
      if (changed) {
        cancelSearch();
        searchController?.dispose(); searchController = null;
        renderSearchResults({ query: "", places: [], transport: [] });
        searchErrors.clear();
        searchNeedsRefresh = elements.placeQuery.value.trim().length >= 2;
        routingUI?.invalidateSearchData?.();
        if (activePanel === "search" && searchNeedsRefresh) {
          searchNeedsRefresh = false;
          searchPlaces(elements.placeQuery.value, true);
        }
      }
    } catch (error) { console.warn("Invalid offline search state", error); }
  },
  onSceneProgress(requestId, stage, current, total) {
    if (!pendingScene || String(requestId) !== pendingScene.requestId) return;
    armSceneWatchdog(String(requestId));
    const byteProgress = stage === "download-bytes";
    const fallback = byteProgress
      ? `Загружаю OSM: ${(Math.max(0, Number(current)) / 1048576).toFixed(1)} МБ`
      : stage === "download"
        ? "Подключаюсь к источнику OSM…"
      : stage === "buildings"
        ? "Разбираю здания на телефоне…"
        : stage === "initial-shadow"
          ? "Считаю выбранную тень на телефоне…"
          : "Готовлю район на телефоне…";
    const progress = byteProgress && Number(total) > 0
      ? ` из ${(Number(total) / 1048576).toFixed(1)} МБ`
      : !byteProgress && Number(total) > 0
        ? ` · ${Number(current)}/${Number(total)}`
        : "";
    setShadowStatus(fallback + progress);
  },
  async onSceneReady(requestId, url) {
    if (!pendingScene || String(requestId) !== pendingScene.requestId) return;
    const current = pendingScene;
    try {
      const bundle = await readGeneratedJson(url);
      if (!pendingScene || pendingScene.requestId !== current.requestId) return;
      if (current.background && (!shadowExtensionActive || current.shadowDataRevision !== shadowDataRevision
        || !window.SloiShadowViewport.contains(current.displayBounds, currentViewportBox()))) {
        current.resolve(null);
        scheduleShadowViewport();
        return;
      }
      applyBundle(bundle, current.name, current.keepCamera, current.background);
      acceptedShadowRevision = current.shadowDataRevision;
      if (window.AndroidHost && typeof window.AndroidHost.acceptScene === "function") {
        window.AndroidHost.acceptScene(activeSceneId);
      }
      shadowFailedView = null;
      shadowRetryAt = 0;
      shadowFailureBounds = null;
      setShadowStatus(readyShadowStatus());
      if (!current.background) { elements.placeResults.replaceChildren(); closeSheet(); }
      current.resolve(bundle);
    } catch (error) {
      if (!pendingScene || pendingScene.requestId !== current.requestId) return;
      setShadowStatus(`Не удалось открыть результат: ${error.message}`, true);
      restoreSelectedLocation();
      current.reject(error);
    } finally {
      if (pendingScene && pendingScene.requestId === current.requestId) {
        pendingScene = null;
        window.clearTimeout(sceneWatchdog);
        elements.cancelShadowScene.hidden = true;
        if (!current.background) setPlaceBusy(false);
        else setShadowStatus(elements.shadowStatus.textContent, elements.shadowStatus.classList.contains("is-error"));
        showFrame(state.frame, false);
      }
    }
  },
  onSceneError(requestId, message) {
    if (!pendingScene || String(requestId) !== pendingScene.requestId) return;
    const current = pendingScene;
    pendingScene = null;
    window.clearTimeout(sceneWatchdog);
    elements.cancelShadowScene.hidden = true;
    if (!current.background) setPlaceBusy(false);
    const error = new Error(String(message || "Ошибка локального расчёта"));
    setShadowStatus(`Не удалось рассчитать тени: ${error.message}`, true);
    restoreSelectedLocation();
    showFrame(state.frame, false);
    current.reject(error);
  },
  onPlacesReady(requestId, payloadText) {
    try {
      const payload = typeof payloadText === "string" ? JSON.parse(payloadText) : payloadText;
      const pending = nativePlaceRequests.get(String(requestId));
      if (pending) { pending.finish(null, Array.isArray(payload) ? payload : payload?.places || payload?.results || []); return; }
      if (String(requestId) !== String(searchRequestId)) return;
      elements.placeSubmit.disabled = false;
      renderPlaces(payload);
    } catch (error) {
      const pending = nativePlaceRequests.get(String(requestId));
      if (pending) pending.finish(new Error("Поиск вернул повреждённые данные"));
      else if (String(requestId) === String(searchRequestId)) setPlaceStatus(`Поиск вернул повреждённые данные: ${error.message}`, true);
    }
  },
  onPlacesError(requestId, message) {
    const pending = nativePlaceRequests.get(String(requestId));
    if (pending) { pending.finish(new Error(String(message || "Поиск недоступен"))); return; }
    if (String(requestId) !== String(searchRequestId)) return;
    elements.placeSubmit.disabled = false;
    setPlaceStatus(`Поиск недоступен: ${String(message || "ошибка сети")}`, true);
  },
  onCityPacks(payloadText) {
    try {
      const payload = typeof payloadText === "string" ? JSON.parse(payloadText) : payloadText;
      const records = payload?.packs || payload?.cities || [];
      const installedSignature = () => JSON.stringify([...cityPacks.values()].filter(hasInstalledCity)
        .map(record => [record.id, record.revision || record.updatedAt || record.date || record.installedBytes || "installed"]).sort());
      const previousShadowSources = installedSignature();
      const previous = activeInstalledPack();
      cityPacks.clear();
      for (const record of records) cityPacks.set(String(record.id), { ...record });
      const next = activeInstalledPack();
      const previousKey = previous && `${previous.id}|${previous.catalogRevision}`;
      const nextKey = next && `${next.id}|${next.catalogRevision}`;
      if (previousKey !== nextKey) {
        if (viewport.requestId || viewport.loaded.size || viewport.vectorOnly) {
          discardViewportTiles(true);
          applyMapState();
        }
        viewport.signature = null;
        viewport.blockedSignature = null;
        viewport.pack = null;
        viewport.packRevision = null;
      }
      if (previousShadowSources !== installedSignature()) {
        shadowDataRevision++;
        if (pendingScene?.background) cancelSceneLoad("");
        wakeShadowViewport();
      }
      renderCityPacks();
      applyMapState();
      scheduleViewportTiles();
    } catch (error) {
      console.warn("Invalid city pack catalog", error);
    }
  },
  onCityPackProgress(id, phase, current, total) {
    const record = cityPacks.get(String(id));
    if (!record) return;
    record.status = "downloading";
    record.phase = String(phase);
    record.current = Number(current) || 0;
    record.total = Number(total) || 0;
    if (record.phase === "download" && record.total > 0) record.downloadBytes = record.total;
    let controls = cityPackControls.get(String(id));
    if (!controls?.progress || controls.card.dataset.status !== "downloading") {
      renderCityPacks();
      controls = cityPackControls.get(String(id));
    }
    controls.detail.textContent = cityPackPhase(record);
    controls.progress.max = Math.max(1, record.total);
    if (record.total > 0) controls.progress.value = Math.max(0, record.current);
    else controls.progress.removeAttribute("value");
  },
  onCityPackChanged(payloadText) {
    window.SloiApp.onCityPacks(payloadText);
  },
  onCityPackError(id, message, catalog) {
    if (catalog) window.SloiApp.onCityPacks(catalog);
    const record = cityPacks.get(String(id));
    if (record) {
      record.status = "error";
      record.error = String(message || "ошибка загрузки");
      renderCityPacks();
    }
    if (!record) elements.cityPackList.textContent = `Пакеты недоступны: ${String(message || "ошибка")}`;
  },
  async onViewportTileReady(requestId, tileId, url) {
    if (String(requestId) !== viewport.requestId) return;
    const expectedTile = parseViewportTileId(tileId);
    if (!expectedTile || !viewport.desired.has(expectedTile.id) || !viewport.pending.has(expectedTile.id)) return;
    if (viewport.reads.has(expectedTile.id)) return;
    const controller = new AbortController();
    viewport.reads.set(expectedTile.id, controller);
    const pack = viewport.pack;
    let payload;
    try {
      payload = await readViewportJson(url, controller);
      // Identity protects a return to the same cell after a cancellation.
      // The active request ID may have changed during an overlapping pan.
      if (viewport.reads.get(expectedTile.id) !== controller
        || !viewport.desired.has(expectedTile.id) || !viewport.pending.has(expectedTile.id) || !pack) return;
      if (!validateViewportTile(payload, expectedTile, pack)) {
        throw new Error("Получен несовместимый viewport-тайл");
      }
      viewport.packRevision = payload.pack.revision;
      if (!addViewportTile(expectedTile.id, payload)) throw new Error("Не удалось добавить viewport-тайл на карту");
      finishViewportTile(expectedTile.id);
    } catch (error) {
      if (viewport.reads.get(expectedTile.id) !== controller) return;
      // Native cache pruning at the start of the next batch can remove a
      // previous URL before WebView opens it. Retry only transferred reads.
      if (payload === undefined && String(requestId) !== viewport.requestId) {
        viewport.retry.push(expectedTile);
        finishViewportTile(expectedTile.id);
      } else {
        finishViewportTile(expectedTile.id, `Часть зданий недоступна. ${error.message}`);
      }
    }
  },
  onViewportTileError(requestId, tileId, code, message) {
    if (String(requestId) !== viewport.requestId) return;
    if (!tileId && code === "INVALID_REQUEST") {
      disableViewportForCurrentSignature("Не удалось запросить здания для этой области");
      return;
    }
    const tile = parseViewportTileId(tileId);
    if (!tile || !viewport.desired.has(tile.id) || !viewport.pending.has(tile.id)) return;
    const detail = String(message || code || "ошибка движка");
    const tooDense = String(code || "").toLowerCase() === "too_dense";
    finishViewportTile(tile.id, tooDense
      ? "Слишком много зданий на одном участке. Остальные участки доступны."
      : `Часть зданий недоступна. ${detail}`);
  },
  onViewportBatchComplete(requestId) {
    if (String(requestId) !== viewport.requestId) return;
    // URL reads are asynchronous; do not clear pending here or a late fetch
    // could be mistaken for a stale callback and leave a visible hole.
    updateViewportStatus();
  },
  onViewportInvalidated() {
    if (viewport.requestId || viewport.loaded.size) {
      discardViewportTiles(true);
      applyMapState();
    }
    viewport.signature = null;
    viewport.blockedSignature = null;
    viewport.error = null;
    scheduleViewportTiles();
  },
  async onFrameReady(sceneId, index, requestId, url) {
    if (String(sceneId) !== activeSceneId || String(requestId) !== String(frameRequestId)) return;
    try {
      const payload = await readGeneratedJson(url);
      if (String(sceneId) !== activeSceneId || String(requestId) !== String(frameRequestId)) return;
      const safeIndex = Number(index);
      const frame = payload?.frame || payload;
      if (!Number.isInteger(safeIndex) || safeIndex < 0 || safeIndex >= frames.length
        || !frame || (frame.geometry !== null && !validShadowGeometry(frame.geometry))) {
        throw new Error("Некорректный кадр тени");
      }
      frames[safeIndex] = { ...frames[safeIndex], ...frame, computed: true };
      retainFrame(safeIndex);
      window.clearTimeout(frameWatchdog);
      frameWatchdog = null;
      if (state.frame === safeIndex) {
        showFrame(safeIndex, false);
        setShadowStatus(`Тень ${frames[safeIndex].label} рассчитана на телефоне.`);
      }
    } catch (error) {
      if (String(sceneId) !== activeSceneId || String(requestId) !== String(frameRequestId)) return;
      if (state.frame === Number(index)) {
        showFrameFailure(error.message);
      }
    }
  },
  onFrameError(sceneId, index, requestId, message) {
    if (String(sceneId) !== activeSceneId || String(requestId) !== String(frameRequestId)) return;
    if (state.frame === Number(index)) {
      showFrameFailure(String(message || "ошибка движка"));
    }
  },
  onGeoJsonImported(name, text) { importGeoJson(name, text); },
  onGeoJsonImportError(message) {
    setImportBusy(false);
    setImportStatus(String(message || "Не удалось прочитать файл"), true);
  },
  onGeoJsonImportCancelled() {
    setImportBusy(false);
    setImportStatus("Выбор файла отменён.");
  },
});

function shadowCollection(geometry) {
  if (!geometry || (geometry.type === "GeometryCollection"
    && Array.isArray(geometry.geometries) && geometry.geometries.length === 0)) {
    return { type: "FeatureCollection", features: [] };
  }
  return {
    type: "FeatureCollection",
    features: [{ type: "Feature", properties: {}, geometry }],
  };
}

const confidenceColor = [
  "match",
  ["get", "height_source"],
  "height", "#3f8b67",
  "levels", "#e0a22f",
  "#c76357",
];

function setLayerVisibility(id, visible) {
  if (mapReady && map.getLayer(id)) {
    const value = visible ? "visible" : "none";
    if (map.getLayoutProperty(id, "visibility") !== value) map.setLayoutProperty(id, "visibility", value);
  }
}

function layerAvailable(layer) {
  if (layer.id === "shadows" || layer.id === "sun") return frames.length > 0;
  if (layer.id === "buildings") return mapReady;
  return true;
}

function retainFrame(index) {
  if (!activeSceneId || !frames[index]?.geometry) return;
  retainedFrames.delete(index);
  retainedFrames.set(index, JSON.stringify(frames[index].geometry).length * 2);
  let bytes = [...retainedFrames.values()].reduce((sum, value) => sum + value, 0);
  for (const [old, size] of retainedFrames) {
    if (retainedFrames.size <= 3 && bytes <= 4 * 1024 * 1024) break;
    if (old === index) continue; // The displayed frame is the irreducible working set.
    frames[old] = { ...frames[old], geometry: null, computed: false };
    retainedFrames.delete(old);
    bytes -= size;
  }
}

function shadowViewSupported() {
  if (!shadowExtensionActive) return true;
  if (distances.visible("shadows") === false) return false;
  try { window.SloiShadowViewport.plan(currentViewportBox(), { padding: false }); return true; }
  catch (_) { return false; }
}

distances.subscribe("buildings", () => {
  updateBuildingVisibility(true);
  scheduleViewportTiles();
});
distances.subscribe("shadows", visible => {
  if (!shadowExtensionActive) return;
  setLayerVisibility("ground-shadows", shadowViewSupported());
  if (visible === false) {
    window.clearTimeout(shadowRefreshTimer);
    if (pendingScene?.background) cancelSceneLoad("");
    invalidateFrameRequest();
    window.AndroidHost?.cancelShadowFrame?.();
    setShadowStatus("Приблизьте карту для расчёта теней");
  } else wakeShadowViewport();
});

function shadowWorkAllowed() {
  return mapReady && Boolean(data) && !document.hidden && !map.isMoving() && !mapTouchActive
    && shadowViewSupported()
    && boundsIntersect(viewportBounds(), { west: data.region.bounds[0][0], south: data.region.bounds[0][1], east: data.region.bounds[1][0], north: data.region.bounds[1][1] });
}

function updateScale(meters = buildingScale()) {
  distances.update(meters);
  const label = meters >= 1000 ? `${(meters / 1000).toFixed(meters >= 10000 ? 0 : 1)} км` : `${Math.round(meters)} м`;
  const node = $("map-scale-label");
  if (node.textContent !== label) node.textContent = label;
}

function updateMapDetail() {
  const meters = buildingScale();
  updateScale(meters);
  updateBuildingVisibility(false, meters);
}

function applyControls() {
  const focused = document.activeElement;
  elements.mode2d.setAttribute("aria-pressed", String(state.mode === "2d"));
  elements.mode3d.setAttribute("aria-pressed", String(state.mode === "3d"));
  elements.baseLight.setAttribute("aria-pressed", String(state.basemap === "light"));
  elements.baseDark.setAttribute("aria-pressed", String(state.basemap === "dark"));
  elements.confidenceToggle.checked = state.confidence;
  const buildingsAvailable = Boolean(data?.buildings.features.length || activeInstalledPack());
  elements.confidenceToggle.closest("label").hidden = !buildingsAvailable;
  elements.confidenceToggle.disabled = !state.buildings || !buildingsAvailable;
  elements.heightLegend.hidden = !state.confidence || !state.buildings || !buildingsAvailable;
  elements.timeCard.hidden = shadowExtensionActive || Boolean(data?.background) || !frames.length;
  updateRecenter();
  $("clear-scene").hidden = true;
  document.body.classList.toggle("has-scene", !elements.timeCard.hidden);
  const order = currentLayerOrder();
  for (const layer of allLayers()) {
    const controls = layerControls.get(layer.id);
    const available = layerAvailable(layer);
    const settings = settingsForLayer(layer);
    const opacity = Math.round(settings.opacity * 100);
    controls.toggle.checked = settings.enabled;
    controls.toggle.disabled = !available;
    if (controls.detailToggle) {
      controls.detailToggle.checked = settings.enabled;
      controls.detailToggle.disabled = !available;
    }
    controls.opacity.disabled = !available || !settings.enabled;
    controls.opacity.value = String(opacity);
    controls.output.value = controls.output.textContent = `${opacity}%`;
    const position = order.indexOf(layer.id);
    controls.up.disabled = position === order.length - 1;
    controls.down.disabled = position === 0;
  }
  const displayOrder = [...order].reverse();
  const currentOrder = [...elements.layerList.children].map((card) => card.dataset.layer);
  if (displayOrder.join() !== currentOrder.join()) {
    for (const id of displayOrder) elements.layerList.append(layerControls.get(id).card);
    if (focused && elements.layerList.contains(focused)) {
      const target = focused.disabled
        ? focused.closest(".layer-order")?.querySelector("button:not(:disabled)")
        : focused;
      target?.focus({ preventScroll: true });
    }
  }
  updateActiveCount();
}

function updateActiveCount(modules = moduleHost?.list() || []) {
  const layers = allLayers().filter((layer) => (layer.custom || (layer.id === "buildings" && (data || activeInstalledPack())))
    && layerAvailable(layer) && settingsForLayer(layer).enabled).length;
  const bookmarks = bookmarkLayer?.active() ? 1 : 0;
  elements.activeCount.textContent = String(layers + bookmarks + modules.filter((module) => module.enabled && module.status === "ready").length);
}

function moveLayerGroup(id, direction) {
  state.layerOrder = currentLayerOrder();
  const index = state.layerOrder.indexOf(id);
  const next = index + direction;
  if (index < 0 || next < 0 || next >= state.layerOrder.length) return;
  [state.layerOrder[index], state.layerOrder[next]] = [state.layerOrder[next], state.layerOrder[index]];
  applyMapState();
  haptic();
}

function initializeLayerRuntime() {
  layerRuntime = new window.SloiLayerRuntime.Runtime(map);
  for (const layer of layerSettings.registry) {
    layerRuntime.register({
      ...layer, sourceLabel: layer.source,
      available: () => layerAvailable(layer),
      getSettings: () => {
        const settings = settingsForLayer(layer);
        return layer.id === "shadows" ? { ...settings, enabled: settings.enabled && Boolean(data) } : settings;
      },
      mapLayers: () => {
        if (layer.id === "shadows") return [{ id: "ground-shadows", opacityProperty: "fill-opacity", visible: shadowViewSupported }];
        if (layer.id === "sun") return [
          { id: "sun-line", opacityProperty: "line-opacity" },
          { id: "sun-head", opacityProperty: "circle-opacity", extraOpacityProperties: ["circle-stroke-opacity"] },
        ];
        const view = buildingView();
        const bindings = [
          { id: sceneLayers.flat, opacityProperty: "fill-opacity", visible: () => view.flat && !view.fromViewport },
          { id: sceneLayers.extrusion, visible: () => view.volume && !view.fromViewport },
        ];
        for (const ids of viewportLayers()) {
          bindings.push(
            { id: ids.flat, opacityProperty: "fill-opacity", visible: () => view.localFlat },
            { id: ids.extrusion, visible: () => view.volume },
          );
        }
        return bindings;
      },
    });
  }
}

function applyMapState() {
  state.sun = false;
  if (styleFrame !== null) { window.cancelAnimationFrame(styleFrame); styleFrame = null; }
  if (shadowWasEnabled !== state.shadows) {
    shadowWasEnabled = state.shadows;
    invalidateFrameRequest();
    if (!state.shadows && window.AndroidHost && typeof window.AndroidHost.cancelShadowFrame === "function") window.AndroidHost.cancelShadowFrame();
    showFrame(state.frame, false);
  }
  applyControls();
  saveState();
  if (!mapReady) return;
  if (!state.shadows && renderedShadowGeometry !== undefined) {
    map.getSource("shadows")?.setData({ type: "FeatureCollection", features: [] });
    renderedShadowGeometry = undefined;
  }
  window.SloiBasemap.applyTheme(map, state.basemap, { buildings: state.buildings });
  bookmarkLayer?.setTheme(state.basemap);
  streetPreview?.setTheme(state.basemap);
  stopNames?.setTheme(state.basemap);
  refreshWorldTheme?.();
  const alpha = state.buildingOpacity;
  setPaintIfChanged("base-" + state.basemap + ":building", "fill-opacity",
    ["interpolate", ["linear"], ["zoom"], 13, alpha * .24, 15, alpha]);
  setPaintIfChanged("ground-shadows", "fill-color", state.basemap === "dark" ? "#09110e" : "#17231f");
  const color = buildingColors();
  setPaintIfChanged("basemap-volumes", "fill-extrusion-color",
    window.SloiBasemap.buildingPalette(state.basemap, alpha).roof);
  for (const ids of [sceneLayers, ...viewportLayers()]) {
    setPaintIfChanged(ids.flat, "fill-color", color.fill);
    setPaintIfChanged(ids.flat, "fill-outline-color", color.outline);
    setPaintIfChanged(ids.extrusion, "fill-extrusion-color", color.roof);
    if (map.getLayer(ids.numbers)) for (const [name, value] of Object.entries(window.SloiBuildingInfo.numberPaint(state.basemap))) {
      setPaintIfChanged(ids.numbers, name, value);
    }
  }
  layerRuntime.apply(state, currentLayerOrder(), { anchor: "module-anchor" });
  const meters = buildingScale();
  updateScale(meters);
  updateBuildingVisibility(true, meters);
}

function applyCameraMode(animate) {
  if (!mapReady) return;
  pitchController.select(state.mode === "3d" ? (pitchController.intent || 56) : 0);
  const camera = state.mode === "3d"
    ? { pitch: pitchController.intent }
    : { pitch: 0 };
  map.easeTo({ ...camera, duration: animate && !window.matchMedia("(prefers-reduced-motion: reduce)").matches ? 450 : 0 });
}

function requestFrame(index) {
  if (!activeSceneId || pendingScene || !state.shadows || !shadowWorkAllowed()) return;
  window.clearTimeout(frameDebounceTimer);
  window.clearTimeout(frameWatchdog);
  const requestId = String(++frameRequestId);
  const sceneId = activeSceneId;
  frameDebounceTimer = window.setTimeout(() => {
    if (pendingScene || !state.shadows || !shadowWorkAllowed() || activeSceneId !== sceneId || String(frameRequestId) !== requestId
      || state.frame !== index || frames[index]?.computed) return;
    try {
      setShadowStatus(`Считаю тень ${frames[index].label} на телефоне…`);
      androidHost("requestShadowFrame").requestShadowFrame(
        sceneId,
        index,
        requestId,
      );
      frameWatchdog = window.setTimeout(() => {
        if (sceneId !== activeSceneId || requestId !== String(frameRequestId) || state.frame !== index) return;
        invalidateFrameRequest();
        if (window.AndroidHost && typeof window.AndroidHost.cancelShadowFrame === "function") window.AndroidHost.cancelShadowFrame();
        showFrameFailure("Расчёт не отвечает. Повторите попытку.");
      }, 90000);
    } catch (error) {
      showFrameFailure(error.message);
    }
  }, 180);
}

function showFrame(index, persist = true) {
  if (!frames.length) {
    state.frame = 0;
    elements.timeRange.value = "0";
    elements.timeRange.max = "0";
    elements.timeRange.disabled = true;
    elements.play.disabled = true;
    elements.timeCard.hidden = true;
    elements.retryFrame.hidden = true;
    updateSunDirection(null);
    if (persist) saveState();
    return;
  }
  const value = Number(index);
  const safeIndex = Number.isInteger(value) ? Math.max(0, Math.min(frames.length - 1, value)) : 0;
  const frame = frames[safeIndex];
  elements.timeCard.hidden = shadowExtensionActive || Boolean(data?.background);
  elements.timeRange.disabled = Boolean(pendingScene);
  elements.play.disabled = Boolean(pendingScene);
  state.frame = safeIndex;
  elements.retryFrame.hidden = true;
  elements.timeRange.value = String(safeIndex);
  elements.timeValue.textContent = frame.label;
  elements.sunValue.textContent = frame.altitude <= .5
    ? "Солнце ниже горизонта — наземной тени нет"
    : `Солнце ${Math.round(frame.altitude)}° · тень ${Math.round(frame.shadow_bearing)}°`;
  elements.daylightPill.textContent = frame.altitude <= .5 ? "Ночь" : "День";
  elements.daylightPill.classList.toggle("is-night", frame.altitude <= .5);
  const needsComputation = frame.altitude > .5 && frame.geometry === null
    && frame.computed === false;
  if (mapReady && state.shadows && shadowWorkAllowed() && renderedShadowGeometry !== frame.geometry) {
    const source = map.getSource("shadows");
    if (source) { source.setData(shadowCollection(frame.geometry)); renderedShadowGeometry = frame.geometry; }
  }
  updateSunDirection(frame);
  if (needsComputation && state.shadows && shadowWorkAllowed()) {
    elements.sunValue.textContent = `Солнце ${Math.round(frame.altitude)}° · считаю тень…`;
    requestFrame(safeIndex);
  }
  if (state.shadows && mapReady && !shadowWorkAllowed()) elements.sunValue.textContent = "Приблизьте выбранный район для теней";
  if (persist) saveState();
}

function stopPlayback() {
  if (playbackTimer !== null) window.clearInterval(playbackTimer);
  playbackTimer = null;
  elements.play.textContent = "▶";
  elements.play.setAttribute("aria-label", "Запустить движение тени");
  elements.play.setAttribute("aria-pressed", "false");
}

function startPlayback() {
  if (!frames.length) return;
  if (state.shadows && !shadowWorkAllowed()) return;
  if (playbackTimer !== null) {
    stopPlayback();
    return;
  }
  haptic();
  elements.play.textContent = "❚❚";
  elements.play.setAttribute("aria-label", "Остановить движение тени");
  elements.play.setAttribute("aria-pressed", "true");
  playbackTimer = window.setInterval(() => {
    const current = frames[state.frame];
    if (state.shadows && current && current.altitude > .5 && current.geometry === null
      && current.computed === false) return;
    const next = (state.frame + 1) % frames.length;
    showFrame(next, false);
    if (next === 0) saveState();
  }, 900);
}

const activeSheet = () => activePanel === "search" ? elements.searchSheet
  : activePanel === "layers" ? elements.layersSheet : null;

function focusSettingsControl(control, fallback) {
  const target = control?.isConnected && control.tabIndex >= 0 && !control.disabled
    && !control.closest("[inert]") && control.getClientRects().length ? control : fallback;
  target.focus({ preventScroll: true });
}

function showSettingsPanel(panel, { detail = null, focus = null, direction = "forward" } = {}) {
  const titles = { settings: "Настройки", offline: "Офлайн-карты", distances: "Дальность показа", "module-settings": "Расширения", "transport-presets": "Наборы транспорта" };
  activeSettingsPanel = panel;
  activeExtensionDetail = panel === "extension-detail" ? detail : null;
  const page = $("settings-page");
  page.dataset.navigation = direction;
  for (const node of page.querySelectorAll(".settings-panel")) node.hidden = node.id !== `panel-${panel}`;
  if (panel === "extension-detail") {
    for (const section of $("panel-extension-detail").children) section.hidden = section !== detail;
    if (detail.dataset.extensionDetail === "bookmarks") bookmarkLayer.showSettings();
    $("panel-extension-detail").scrollTop = 0;
  }
  $("settings-title").textContent = activeExtensionDetail?.dataset.title || titles[panel];
  $("settings-back").setAttribute("aria-label", panel === "settings" ? "Вернуться к карте" : "Назад");
  $("nav-offline").setAttribute("aria-pressed", String(panel === "offline"));
  $("nav-module-settings").setAttribute("aria-pressed", String(panel === "module-settings"));
  if (panel === "offline") {
    offlineBasemap.prepare();
    refreshSchemeCache();
    refreshJourneyCache();
  }
  if (panel === "distances") renderDistanceSettings();
  focusSettingsControl(focus, $("settings-back"));
}

function openSettingsPage(panel = "settings", { detail = null, opener = document.activeElement, fromLayers = false } = {}) {
  cancelPendingLocation();
  const page = $("settings-page");
  const opening = page.hidden;
  if (opening) {
    settingsOpener = opener;
    settingsReturnToLayers = fromLayers;
    settingsTrail.length = 0;
    if (panel !== "settings" && panel !== "extension-detail" && !fromLayers) {
      const rootLink = panel === "offline" || panel === "distances" ? $("nav-" + panel) : $("nav-module-settings");
      settingsTrail.push({ panel: "settings", opener: rootLink });
    }
    closeSheet(false);
    page.hidden = false;
    page.inert = false;
    page.setAttribute("aria-hidden", "false");
    moduleHost?.setMapOccluded(true);
  } else if (activeSettingsPanel !== panel || activeExtensionDetail !== detail) {
    settingsTrail.push({ panel: activeSettingsPanel, detail: activeExtensionDetail, opener });
  }
  showSettingsPanel(panel, { detail, direction: opening ? "root" : "forward" });
  $("nav-settings").setAttribute("aria-expanded", "true");
  setMapInert(true);
}

function closeSettingsPage(restoreFocus = true, { animate = restoreFocus } = {}) {
  const page = $("settings-page");
  const wasOpen = !page.hidden;
  page.dataset.navigation = animate ? "back" : "instant";
  page.hidden = true;
  page.inert = true;
  page.setAttribute("aria-hidden", "true");
  if (wasOpen) moduleHost?.setMapOccluded(false);
  $("nav-settings").setAttribute("aria-expanded", "false");
  setMapInert(Boolean(activePanel));
  if (wasOpen && restoreFocus) {
    focusSettingsControl(settingsOpener, elements.layersButton);
  }
  settingsOpener = null;
  settingsReturnToLayers = false;
  settingsTrail.length = 0;
  activeExtensionDetail = null;
}

function openTransportPresets(create = false) {
  if (!transportUI) return;
  openSettingsPage("transport-presets");
  transportUI.showEditor(create ? null : undefined);
}

function backSettingsPage() {
  if (activeExtensionDetail?.dataset.extensionDetail === "bookmarks" && bookmarkLayer.back()) return;
  if (activeSettingsPanel === "transport-presets" && transportUI?.editorBack()) return;
  const previous = settingsTrail.pop();
  if (previous) {
    showSettingsPanel(previous.panel, { detail: previous.detail, focus: previous.opener, direction: "back" });
  } else if (settingsReturnToLayers) {
    const opener = settingsOpener;
    closeSettingsPage(false, { animate: true });
    openSheet("layers");
    focusSettingsControl(opener, elements.closeLayers);
  } else closeSettingsPage();
}

function openSheet(panel = "layers", { focusSearch = false } = {}) {
  if (["offline", "settings", "module-settings", "transport-presets", "distances"].includes(panel)) { openSettingsPage(panel); return; }
  cancelPendingLocation();
  const search = panel === "search";
  panel = search ? "search" : "layers";
  const opener = document.activeElement;
  // Settings and layers cover the current map task without ending it.
  if (search) {
    leavePlaceSurface();
    if (routingUI?.isOpen?.()) routingUI.close();
    transportUI?.close();
  }
  if (!$("settings-page").hidden) closeSettingsPage(false);
  if (panel !== activePanel) {
    if (activePanel) closeSheet(false);
    const launcher = search ? elements.searchButton : elements.layersButton;
    sheetOpener = opener?.tabIndex >= 0 && !opener.closest(".sheet, .settings-page, .routing-panel, .transport-panel")
      ? opener : launcher;
    activePanel = panel;
    const sheet = activeSheet();
    sheet.inert = false;
    sheet.classList.add("is-open");
    sheet.setAttribute("aria-hidden", "false");
    launcher.setAttribute("aria-expanded", "true");
    elements.layersButton.setAttribute("aria-pressed", String(!search));
    $("nav-map").setAttribute("aria-pressed", String(search));
    if (search) setSearchTab("results");
  }
  elements.scrim.classList.add("is-open");
  const focusTarget = search ? (focusSearch ? elements.placeQuery : elements.closeSearch) : elements.closeLayers;
  setMapInert(true);
  focusTarget.focus({ preventScroll: true });
  if (search && searchNeedsRefresh) {
    searchNeedsRefresh = false;
    searchPlaces(elements.placeQuery.value, true);
  }
}

function closeSheet(restoreFocus = true) {
  if (!$("settings-page").hidden) closeSettingsPage(restoreFocus);
  const sheet = activeSheet();
  if (!sheet) return;
  const search = activePanel === "search";
  const resumeTransport = search && searchFromTransport && restoreFocus;
  searchFromTransport = false;
  if (search) {
    searchSelection++;
    cancelPendingLocation();
    if (!placesUI?.isPicking()) setPendingSaveRole(null);
    if (searchLoading) searchNeedsRefresh = Boolean(elements.placeQuery.value.trim());
    cancelSearch();
  }
  const launcher = search ? elements.searchButton : elements.layersButton;
  if (sheet.contains(document.activeElement)) document.activeElement.blur();
  activePanel = null;
  sheet.inert = true;
  sheet.setAttribute("aria-hidden", "true");
  sheet.classList.remove("is-open");
  elements.scrim.classList.remove("is-open");
  launcher.setAttribute("aria-expanded", "false");
  setMapInert(!$("settings-page").hidden);
  elements.layersButton.setAttribute("aria-pressed", "false");
  $("nav-map").setAttribute("aria-pressed", "true");
  if (restoreFocus) {
    const opener = sheetOpener?.isConnected && !sheetOpener.closest("[inert]") && sheetOpener.getClientRects().length
      ? sheetOpener : launcher;
    opener.focus({ preventScroll: true });
  }
  sheetOpener = null;
  if (resumeTransport) transportUI?.open();
}

function setMapInert(inert) {
  if (inert) {
    transportUI?.pauseCamera();
    routingUI?.pauseCamera();
    if (pendingPlaceCenter && map?.isMoving()) map.stop();
    pendingPlaceCenter = null;
  }
  document.body.classList.toggle("map-covered", inert);
  for (const node of document.querySelectorAll("#map, .topbar, #quick-bookmarks, #wind-ui, #place-card, #point-picker, .map-actions, .bottom-nav, #time-card, .routing-chip, #transport-route-panel, #transport-panel, #routing-panel, #routing-picker, .routing-vehicle-locator")) {
    node.inert = inert;
  }
}

function fitRegion(animate) {
  if (!map || !data) return;
  const padding = { top: 120, right: 24, bottom: 190, left: 24 };
  if (state.mode !== "3d") {
    map.fitBounds(data.region.bounds, { padding, pitch: 0, bearing: map.getBearing(), duration: animate ? 650 : 0 });
    return;
  }
  const camera = map.cameraForBounds(data.region.bounds, { padding });
  if (camera) {
    map.easeTo({
      ...camera,
      zoom: Math.min(map.getMaxZoom(), Math.max(14.5, camera.zoom)),
      pitch: pitchController.intent || 56,
      bearing: map.getBearing(),
      duration: animate ? 650 : 0,
    });
    return;
  }
  map.fitBounds(data.region.bounds, { padding, pitch: pitchController.intent || 56, bearing: map.getBearing(), duration: animate ? 650 : 0 });
}

function showBasemapStatus(message) {
  if (message && !outsideSavedMap && offlineBasemap?.fallbackToCity()) message = "";
  basemapWarning = message;
  elements.connection.textContent = outsideSavedMap ? "Вне сохранённой области" : message;
  if (outsideSavedMap) {
    const link = document.createElement("button");
    link.type = "button"; link.textContent = "Вернуться";
    link.addEventListener("click", () => offlineBasemap.focusArea());
    elements.connection.append(link);
  } else if (message && offlineBasemap?.isUsingOffline() && navigator.onLine) {
    const retry = document.createElement("button");
    retry.type = "button"; retry.textContent = "Открыть онлайн";
    retry.addEventListener("click", () => offlineBasemap.tryOnline());
    elements.connection.append(retry);
  }
  elements.connection.classList.toggle("is-visible", Boolean(outsideSavedMap || message));
}

function buildingPopup(event, features) {
  const info = window.SloiBuildingInfo;
  const feature = features.find(item => ["Polygon", "MultiPolygon"].includes(item.geometry.type));
  const number = features.find(item => item.geometry.type === "Point" && item.sourceLayer === "housenumber");
  const properties = feature?.properties || number?.properties;
  if (!properties) return;
  placesUI?.close();
  // A house-number point and a footprint are independent in OpenMapTiles.
  // Only join them if exactly one distinct number falls inside the footprint.
  const joinedNumber = feature && !properties.house_number && map.getZoom() >= info.minZoom
    ? info.containedNumber(feature, map.querySourceFeatures("openmaptiles", { sourceLayer: "housenumber" })) : "";
  const { title, address, rows } = info.details(properties, joinedNumber);
  const content = document.createElement("div");
  content.className = "building-popup";
  const heading = document.createElement("strong");
  heading.textContent = title;
  content.append(heading);
  const addRow = text => {
    const row = document.createElement("span"); row.textContent = text;
    content.insertBefore(row, content.querySelector(".place-actions"));
  };
  rows.forEach(addRow);
  const location = { name: address || title, latitude: event.lngLat.lat, longitude: event.lngLat.lng };
  appendPlaceActions(content, location);
  if (popup) popup.remove();
  const opened = popup = new maplibregl.Popup({ offset: 12, closeButton: true })
    .setLngLat(event.lngLat)
    .setDOMContent(content)
    .addTo(map);
  const lookup = new AbortController();
  opened.on("close", () => { lookup.abort(); if (popup === opened) popup = null; });
  if (!address && map.getZoom() >= info.minZoom) {
    window.SloiPlaceNames.resolve({ longitude: event.lngLat.lng, latitude: event.lngLat.lat }, { signal: lookup.signal })
      .then(place => {
        if (popup === opened && !lookup.signal.aborted && !routingUI?.isPicking?.() && place?.distance <= 50 && place.name !== title) {
          addRow(`Рядом: ${place.name}`);
          location.name = place.name;
          opened.setLngLat(opened.getLngLat());
        }
      }).catch(() => {});
  }
}

elements.regionName.textContent = "";
elements.dataStatus.textContent = sceneDataStatus;
elements.economyMode.checked = economyMode;
updateSceneClock();
applyControls();
showFrame(state.frame);
requestCityPacks();
try { window.AndroidHost?.listOfflinePlaces?.(); } catch (error) { console.debug("Offline search unavailable", error); }
window.SloiTransitPackUI.install({
  host: window.AndroidHost, callbacks: window.SloiApp, formatBytes, countLabel,
  onChange() {
    routingUI?.invalidateSearchData();
    const query = elements.placeQuery.value.trim();
    if (!query) return;
    if (activePanel === "search" && searchTab === "results") searchPlaces(query, true);
    else searchNeedsRefresh = true;
  },
});
function cacheControls(panel, status, button, options) {
  let version = 0, timer;
  function disarm() {
    clearTimeout(timer);
    button.classList.remove("is-armed");
    button.textContent = "Очистить";
  }
  async function refresh() {
    disarm();
    const current = ++version, count = await options.count();
    if (version !== current) return;
    panel.hidden = !count;
    status.textContent = options.label(count);
  }
  button.addEventListener("click", async () => {
    if (!button.classList.contains("is-armed")) {
      button.textContent = options.confirm;
      button.classList.add("is-armed");
      timer = setTimeout(disarm, 4200);
      return;
    }
    version++;
    disarm();
    button.disabled = true;
    const cleared = await options.clear();
    button.disabled = false;
    if (!cleared) { status.textContent = options.error; return; }
    options.onClear?.();
    refresh();
  });
  return refresh;
}
const refreshSchemeCache = cacheControls($("saved-schemes"), $("saved-scheme-count"), $("clear-schemes"), {
  count: window.SloiBundledModules.cachedRouteCount,
  label: count => countLabel(count, "маршрут", "маршрута", "маршрутов"),
  confirm: "Удалить схемы?", error: "Не удалось очистить схемы",
  clear: window.SloiBundledModules.clearRouteCache,
  onClear() {
    searchController?.dispose(); searchController = null;
    resetSearchDraft();
  },
});
const refreshJourneyCache = cacheControls($("cached-journeys"), $("cached-journey-count"), $("clear-journeys"), {
  count: window.SloiJourneyStore.count,
  label: count => countLabel(count, "запись", "записи", "записей") + " · до 7 дней",
  confirm: "Очистить кэш?", error: "Не удалось очистить кэш",
  clear: window.SloiJourneyCache.clear,
});
$("offline-place-retry").addEventListener("click", () => window.AndroidHost?.prepareOfflinePlaces?.());
$("street-map-open").addEventListener("click", () => offlineBasemap.focusCity());
$("street-map-retry").addEventListener("click", () => window.AndroidHost?.prepareOfflinePlaces?.());
$("offline-route-retry").addEventListener("click", () => window.AndroidHost?.prepareOfflinePlaces?.());
renderPresets();
setImportBusy(true);

$("install-water").addEventListener("click", async () => {
  if (importBusy || !libraryLoaded) return;
  const status = $("catalog-status");
  setImportBusy(true);
  status.hidden = true;
  try {
    const name = "spb-drinking-water.sloi.json";
    const response = await fetch("catalog/" + name, { credentials: "omit", redirect: "error" });
    if (!response.ok) throw new Error("Файл слоя недоступен");
    const result = await installDataLayer(name, await response.text());
    if (result && !$("settings-page").hidden && activeSettingsPanel === "module-settings") {
      const { entry } = result;
      const link = [...$("installed-data-layers").children].find(node => node.dataset.extensionOpen === entry.id);
      openSettingsPage("extension-detail", { detail: layerControls.get(entry.id).detail, opener: link });
    }
  } catch (error) {
    status.hidden = false; status.textContent = error.message;
  } finally { setImportBusy(false); }
});
elements.importButton.addEventListener("click", () => {
  if (importBusy) return;
  setImportBusy(true);
  if (window.AndroidHost && typeof window.AndroidHost.importGeoJson === "function") {
    try { window.AndroidHost.importGeoJson(); }
    catch (error) { window.SloiApp.onGeoJsonImportError(error.message); }
  } else {
    elements.importFile.value = "";
    elements.importFile.click();
  }
});
elements.importFile.addEventListener("cancel", () => window.SloiApp.onGeoJsonImportCancelled());
elements.importFile.addEventListener("change", async () => {
  const file = elements.importFile.files[0];
  if (!file) { window.SloiApp.onGeoJsonImportCancelled(); return; }
  if (file.size > 2 * 1024 * 1024) { window.SloiApp.onGeoJsonImportError("Файл больше 2 МБ."); return; }
  try { await importGeoJson(file.name, await file.text()); }
  catch (error) { window.SloiApp.onGeoJsonImportError(error.message); }
});
elements.cancelScene.addEventListener("click", cancelPlaceOperation);
elements.cancelShadowScene.addEventListener("click", () => {
  shadowFailedView = JSON.stringify(currentViewportBox());
  shadowFailureBounds = pendingScene?.displayBounds || currentViewportBox();
  shadowRetryAt = Infinity;
  cancelSceneLoad();
});
$("clear-scene").addEventListener("click", () => {
  clearScene();
  restoreSelectedLocation();
  setPlaceStatus("Расчёт убран. Можно просматривать карту и добавлять свои слои.");
});
elements.retryFrame.addEventListener("click", () => showFrame(state.frame, false));
elements.economyMode.addEventListener("change", () => {
  economyMode = elements.economyMode.checked;
  try { localStorage.setItem("sloi-economy-mode", String(economyMode)); }
  catch (_) { setImportStatus("Режим действует, но не сохранится после закрытия.", true); }
  if (mapReady) {
    discardViewportTiles(true);
    viewport.signature = null;
    viewport.blockedSignature = null;
    viewport.error = null;
    map.setPixelRatio(renderPixelRatio());
    windUI?.refresh();
    applyMapState();
    scheduleViewportTiles();
  }
});
elements.sceneToday.addEventListener("click", () => { elements.sceneDate.value = localDateString(); });
elements.sceneDateForm.addEventListener("submit", (event) => {
  event.preventDefault();
  loadViewportScene("Область карты")
    .catch((error) => setPlaceStatus(error.message, true));
});

elements.presetForm.addEventListener("submit", (event) => {
  event.preventDefault();
  const name = elements.presetName.value.trim();
  if (!name) {
    setPresetStatus("Введите название набора.", true);
    return;
  }
  if (presets.length >= 20) {
    setPresetStatus("Можно сохранить до 20 наборов. Удалите ненужный набор.", true);
    return;
  }
  const preset = {
    id: `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`,
    name,
    config: layerSettings.capturePreset(state, frames[state.frame]?.label || "15:00"),
  };
  if (storePresets([...presets, preset])) {
    elements.presetName.value = "";
    setPresetStatus(`Набор «${name}» сохранён на этом устройстве.`);
  }
});

window.SloiSheetMotion.bind(elements.layersSheet, elements.layersSheet.querySelectorAll(".sheet-title,.sheet-handle"),
  () => closeSheet(), () => activePanel === "layers");
window.SloiSheetMotion.bind($("place-card"), document.querySelectorAll(".place-card-header"),
  () => placesUI.back(), () => placesUI?.isOpen() && !placesUI.isEditing(), () => {
    if (pendingPlaceCenter && map.isMoving()) map.stop();
    pendingPlaceCenter = null;
  });
elements.layersButton.addEventListener("click", () => openSheet("layers"));
elements.searchButton.addEventListener("click", () => openSheet("search", { focusSearch: true }));
$("route-open").addEventListener("click", () => routingUI?.open());
$("transport-open").addEventListener("click", () => transportUI?.open());
$("nav-map").addEventListener("click", closeSheet);
$("nav-offline").addEventListener("click", () => openSheet("offline"));
$("nav-module-settings").addEventListener("click", () => openSheet("module-settings"));
$("nav-distances").addEventListener("click", () => openSheet("distances"));
// This bridge exists only in the Vulkan build on a supported device. Android
// checks the calling frame before it opens the native activity.
$("renderer-options").hidden = typeof window.VulkanRendererHost?.postMessage !== "function";
$("nav-vulkan").addEventListener("click", () => {
  saveCamera();
  window.VulkanRendererHost?.postMessage("open");
});
$("settings-back").addEventListener("click", backSettingsPage);
$("nav-settings").addEventListener("click", () => openSheet("settings"));
for (const button of document.querySelectorAll("#theme-options button")) button.addEventListener("click", () => {
  themePreference = button.dataset.theme;
  try { localStorage.setItem("sloi-theme", themePreference); } catch (_) { setPresetStatus("Тема действует, но не сохранится.", true); }
  applyTheme();
});
elements.closeLayers.addEventListener("click", closeSheet);
elements.closeSearch.addEventListener("click", () => { if (!placesUI.backCategory()) closeSheet(); });
elements.scrim.addEventListener("click", closeSheet);
elements.mode2d.addEventListener("click", () => {
  state.mode = "2d";
  haptic();
  applyMapState();
  applyCameraMode(true);
});
elements.mode3d.addEventListener("click", () => {
  state.mode = "3d";
  haptic();
  applyMapState();
  applyCameraMode(true);
});
elements.baseLight.addEventListener("click", () => {
  state.basemap = "light";
  haptic();
  applyMapState();
});
elements.baseDark.addEventListener("click", () => {
  state.basemap = "dark";
  haptic();
  applyMapState();
});
elements.confidenceToggle.addEventListener("change", () => {
  state.confidence = elements.confidenceToggle.checked;
  haptic();
  applyMapState();
  scheduleViewportTiles();
});
elements.timeRange.addEventListener("input", () => {
  stopPlayback();
  invalidateFrameRequest();
  if (window.AndroidHost?.cancelShadowFrame) window.AndroidHost.cancelShadowFrame();
  if (sliderFrame !== null) cancelAnimationFrame(sliderFrame);
  sliderFrame = requestAnimationFrame(() => { sliderFrame = null; showFrame(elements.timeRange.value); });
});
elements.play.addEventListener("click", startPlayback);
elements.recenter.addEventListener("click", () => {
  haptic();
  if (selectedPlace) {
    cancelPendingLocation(); cameraInputGeneration++;
    map.flyTo({ center: [selectedPlace.longitude, selectedPlace.latitude], zoom: Math.max(15.6, map.getZoom()), duration: 520 });
  }
});
elements.locate.addEventListener("click", () => {
  haptic();
  locateOnMap();
});
elements.compass.addEventListener("click", () => {
  if (!map) return;
  haptic();
  cameraInputGeneration++;
  navigationGeneration++;
  invalidateLocation();
  map.easeTo({ bearing: 0, duration: window.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 300 });
});
elements.myLocation.addEventListener("click", () => {
  haptic();
  locateOnMap();
});
$("location-settings").addEventListener("click", () => {
  const host = window.AndroidHost;
  if ($("location-settings").dataset.locationOff === "true") host?.openLocationSettings?.();
  else host?.openAppSettings?.();
});
elements.loadCenter.addEventListener("click", () => {
  haptic();
  loadViewportScene("Область карты")
    .catch((error) => setPlaceStatus(error.message, true));
});
elements.placeForm.addEventListener("submit", (event) => {
  event.preventDefault();
  const query = elements.placeQuery.value.trim();
  if (query) rememberSearch({ kind: "query", query });
  searchPlaces(query);
});
for (const id of searchTabs) {
  $(`search-${id}-tab`).addEventListener("click", () => {
    setSearchTab(id);
    if (id === "results" && searchNeedsRefresh) searchPlaces(elements.placeQuery.value, true);
  });
}
$("search-tabs").addEventListener("keydown", event => {
  if (!["ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) return;
  event.preventDefault();
  const step = event.key === "ArrowRight" ? 1 : -1;
  const next = event.key === "Home" ? "results" : event.key === "End" ? "history"
    : searchTabs[(searchTabs.indexOf(searchTab) + step + searchTabs.length) % searchTabs.length];
  $(`search-${next}-tab`).click();
  $(`search-${next}-tab`).focus({ preventScroll: true });
});
$("clear-search-history").addEventListener("click", () => {
  searchHistory.clear();
  renderSearchHistory();
  $("search-history-tab").focus({ preventScroll: true });
});
function renderSavedJourneys() {
  journeyBookmarks?.refresh(placesUI.categoryFilter());
}
function openMapBookmark({ item, symbol }) {
  popup?.remove();
  if (symbol === "route") routingUI?.openSaved(item);
  else choosePlace(item, { move: false });
}

function openBookmarkGroup(records, coordinates) {
  placesUI.close();
  popup?.remove();
  const content = document.createElement("div");
  content.className = "bookmark-choices";
  const title = document.createElement("strong");
  title.textContent = "Закладки";
  content.append(title);
  for (const record of records) {
    const { item, symbol, group } = record;
    const row = window.SloiPlacesUI.row({ name: item.name,
      symbol: item.marker ? window.SloiBookmarkStyle.badge(item, symbol, group.color) : symbol,
      subtitle: (symbol === "route" ? "Маршрут · " : "") + group.name,
      action: () => openMapBookmark(record) });
    row.style.setProperty("--bookmark-color", item.marker?.color || group.color);
    content.append(row);
  }
  const opened = popup = new maplibregl.Popup({ offset: 16 })
    .setLngLat(coordinates).setDOMContent(content).addTo(map);
  window.SloiMapCamera.fitStopPopup(map, opened);
  bindPopupDistance(opened, "bookmarks");
  opened.on("close", () => { if (popup === opened) popup = null; });
}

function createBookmarkLayer() {
  const setEnabled = enabled => bookmarkLayer.setEnabled(enabled);
  const { label, toggle } = createExtensionSwitch("Показывать закладки", setEnabled);
  const { detail, detailToggle } = createExtensionDetail("bookmarks", "Закладки", setEnabled);
  toggle.id = "bookmarks-toggle";
  $("bookmark-layer").append(extensionLink("Закладки", detail), label);
  return window.SloiBookmarkLayer.install({
    places: savedPlaces, trips: savedJourneys, distances, detail, controls: [toggle, detailToggle],
    createSwitch: createExtensionSwitch, onHaptic: haptic, onOpen: openMapBookmark, onGroup: openBookmarkGroup,
    onFit() { closeSheet(false); map.getCanvas().focus({ preventScroll: true }); },
    onManage(empty) {
      openSheet("search");
      setSearchTab("saved");
      if (empty) $("add-saved-place").click();
      else $("search-saved-tab").focus({ preventScroll: true });
    },
  });
}
function renderQuickBookmarks() {
  const rail = $("quick-bookmarks");
  const content = document.createDocumentFragment();
  const colors = new Map(savedPlaces.mapCategories().map(group => [group.id, group.color]));
  function pin(item, symbol, launch) {
    const button = document.createElement("button"); button.type = "button";
    button.dataset.bookmark = item.id;
    button.setAttribute("aria-label", (symbol === "route" ? "Построить маршрут " : "Маршрут до места ") + item.name);
    const label = document.createElement("span"); label.dir = "auto"; label.textContent = item.name;
    const glyph = item.marker ? window.SloiBookmarkStyle.badge(item, symbol, colors.get(item.categoryId)) : window.SloiIcons.create(symbol);
    button.append(glyph, label);
    button.addEventListener("click", () => { haptic(); launch(); }); content.append(button);
  }
  for (const item of savedPlaces.list()) if (item.pinned) {
    pin(item, item.role, () => routingUI?.openTo(item));
  }
  for (const item of savedJourneys.list()) if (item.pinned) pin(item, "route", () => routingUI?.openSaved(item));
  rail.replaceChildren(content); rail.hidden = !rail.childElementCount;
}

placesUI = window.SloiPlacesUI.install({
  storage: savedPlaces, onHaptic: haptic, onSelect: choosePlace,
  onCategoryChange() { renderSavedJourneys(); },
  onRoute(place, key) { routingUI?.openForPlace(place, key, capturePlace()); },
  onDirections: openSearchDirections,
  onEditorBack: backFromPlace,
  onClose() { if (routingUI?.isActive()) setLayerVisibility("selected-location", false); },
  onDismiss(place) {
    if (selectedPlace !== place || place?.kind === "gps") return;
    selectedPlaceNameRequest?.abort(); selectedPlaceNameRequest = null;
    selectedPlace = null; elements.regionName.textContent = ""; restoreSelectedLocation();
  },
  onSave(place) {
    selectedPlaceNameRequest?.abort();
    elements.regionName.textContent = place.name;
    placesUI.renderSaved(); renderSavedJourneys();
  },
  onAssign(role) {
    resetSearchDraft(); setPendingSaveRole(role); setSearchTab("results");
    $("search-results-panel").scrollTop = 0;
    elements.placeQuery.focus({ preventScroll: true });
  },
  onStartPick() { placesUI.startPicker(); closeSheet(false); map?.getCanvas().focus({ preventScroll: true }); },
  onPick() { pointFromMap(map.getCenter()); },
  onReturn() { openSheet("search", { focusSearch: true }); },
});
journeyBookmarks = window.SloiJourneyBookmarks.install({
  store: savedJourneys, container: $("saved-journeys-list"), categories: () => savedPlaces.categories(),
  mapCategories: () => savedPlaces.mapCategories(),
  createCategory: name => savedPlaces.createCategory(name),
  onOpen: trip => routingUI?.openSaved(trip),
  onChange() { placesUI.renderSaved(); routingUI?.refreshBookmark(); },
});
bookmarkLayer = createBookmarkLayer();
renderQuickBookmarks();
placesUI.renderSaved();
renderSearchHistory();
$("clear-query").addEventListener("click", () => {
  elements.placeQuery.value = "";
  searchPlaces("");
  elements.placeQuery.focus({ preventScroll: true });
});
elements.placeQuery.addEventListener("input", () => searchPlaces(elements.placeQuery.value, false));
elements.placeQuery.addEventListener("compositionstart", () => placeSearchController().compositionStart());
elements.placeQuery.addEventListener("compositionend", () => {
  searchErrors.clear(); placeSearchController().compositionEnd(elements.placeQuery.value);
});
window.addEventListener("pagehide", cancelSearch);
document.addEventListener("visibilitychange", () => {
  moduleHost?.setSuspended(document.hidden);
  if (document.hidden) {
    window.clearTimeout(shadowRefreshTimer);
    if (pendingScene?.background) cancelSceneLoad("");
    saveCamera();
    stopPlayback();
    invalidateFrameRequest();
    if (window.AndroidHost && typeof window.AndroidHost.cancelShadowFrame === "function") window.AndroidHost.cancelShadowFrame();
    cancelViewportRequest();
    viewport.signature = null;
  } else {
    showFrame(state.frame, false);
    scheduleViewportTiles();
    wakeShadowViewport();
  }
});
window.addEventListener("online", wakeShadowViewport);
function refreshSearchAfterConnectivity() {
  routingUI?.invalidateSearchData();
  for (const { button, card } of cityPackControls.values()) {
    if (card.dataset.status !== "downloading" && card.dataset.status !== "deleting") button.disabled = !navigator.onLine;
  }
  const query = elements.placeQuery.value.trim();
  if (!query) return;
  if (activePanel === "search" && searchTab === "results") searchPlaces(query);
  else searchNeedsRefresh = true;
}
window.addEventListener("online", refreshSearchAfterConnectivity);
window.addEventListener("offline", refreshSearchAfterConnectivity);
window.addEventListener("pagehide", saveCamera);
document.addEventListener("keydown", (event) => {
  if (event.key === "Escape" && !event.isComposing && !event.defaultPrevented && (skateUI?.back() || windUI?.back())) {
    event.preventDefault();
    return;
  }
  const settingsOpen = !$("settings-page").hidden;
  const surface = settingsOpen ? $("settings-page") : activeSheet();
  if (!surface && event.key === "Escape" && !event.isComposing && backFromPlace()) event.preventDefault();
  if (!surface) return;
  if (event.key === "Escape") {
    event.preventDefault();
    if (settingsOpen) backSettingsPage(); else if (!placesUI.backCategory()) closeSheet();
  } else if (event.key === "Tab") {
    const focusable = [...surface.querySelectorAll("button, input, select, summary, [tabindex='0']")]
      .filter((node) => {
        if (node.disabled || node.tabIndex < 0 || !node.getClientRects().length) return false;
        for (let parent = node.parentElement; parent && parent !== surface; parent = parent.parentElement) {
          if (parent.matches("details:not([open])") && parent.querySelector(":scope > summary") !== node) return false;
        }
        return true;
      });
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (event.shiftKey && document.activeElement === first) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first.focus();
    }
  }
});

try {
  map = new maplibregl.Map({
    transformRequest: window.SloiBasemap.transformRequest,
    container: "map",
    pixelRatio: renderPixelRatio(),
    maxTileCacheSize: 64,
    // Finish in-flight parent tiles while more detailed children load.
    cancelPendingTileRequestsWhileZooming: false,
    fadeDuration: window.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 180,
    ...(savedCamera || window.SloiMapCamera.defaultCamera),
    pitch: storedPitch,
    minZoom: 1,
    maxZoom: 19,
    maxPitch: 60,
    cooperativeGestures: false,
    bearingSnap: 0,
    transformCameraUpdate: (next) => {
      const result = pitchController.update(next);
      state.mode = pitchController.intent > .1 ? "3d" : "2d";
      return result;
    },
    attributionControl: false,
    style: (() => {
      const style = window.SloiBasemap.createStyle(state.basemap);
      style.sources.openmaptiles.url = offlineBasemap.initialUrl(savedCamera || window.SloiMapCamera.defaultCamera);
      return style;
    })(),
  });
  const resizeMapResolution = () => {
    const pixelRatio = renderPixelRatio();
    if (map.getPixelRatio() !== pixelRatio) map.setPixelRatio(pixelRatio);
  };
  window.addEventListener("resize", resizeMapResolution);
  map.on("remove", () => window.removeEventListener("resize", resizeMapResolution));
  window.SloiBasemapRecovery.install({ map, document, onStatusChange: showBasemapStatus,
    onMetadataFailure: () => offlineBasemap.fallbackToCity() });
  // A touch pair produces many MapLibre jumpTo() calls. Each emits a full
  // movestart/moveend pair, even before the next paint. Save only on release.
  let touchMoved = false;
  function beginCameraChange() {
    if (playbackTimer !== null) stopPlayback();
    const computing = frameWatchdog !== null;
    if (computing || frameDebounceTimer !== null) invalidateFrameRequest();
    if (computing) window.AndroidHost?.cancelShadowFrame?.();
  }
  function finishCameraChange() {
    if (!mapReady || map.isMoving()) return;
    settlePlaceAfterKeyboard();
    saveCamera();
    offlineBasemap.refresh();
    scheduleViewportTiles();
    scheduleShadowViewport();
    updateMapDetail();
    updateRecenter();
    elements.mode2d.setAttribute("aria-pressed", String(state.mode === "2d"));
    elements.mode3d.setAttribute("aria-pressed", String(state.mode === "3d"));
    saveState();
    if (frames.length && state.shadows) {
      setLayerVisibility("ground-shadows", shadowViewSupported());
      showFrame(state.frame, false);
    }
  }
  const resolution = window.SloiMapResolution.install(map, () => mapTouchActive);
  window.SloiMapGestures.install(map, { onActiveChange(active) {
    mapTouchActive = active;
    if (active) return;
    if (touchMoved) {
      touchMoved = false;
      finishCameraChange();
    }
    // An index can finish loading even if both fingers stayed still.
    stopNames?.settle();
    resolution.settle();
  } });
  const updateCompass = () => {
    const bearing = map.getBearing();
    $("compass-needle").style.transform = `rotate(${-bearing}deg)`;
    const north = Math.abs(bearing) < .05;
    if (elements.compass.inert !== north) {
      elements.compass.inert = north;
      elements.compass.classList.toggle("is-north", north);
    }
  };
  map.on("rotate", updateCompass);
  updateCompass();
  // Manual camera input owns navigation. A late GPS or route reply
  // must not pull the map back after the user has begun exploring elsewhere.
  const cameraSurface = map.getCanvasContainer();
  const manualCameraInput = (event) => {
    if (!event.isTrusted || !cameraSurface.contains(event.target)) return;
    if (event.type === "keydown" && !["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "+", "-", "="].includes(event.key)) return;
    cameraInputGeneration++;
    navigationGeneration++;
    invalidateLocation();
  };
  for (const type of ["pointerdown", "wheel", "keydown"]) window.addEventListener(type, manualCameraInput, { capture: true, passive: true });
  map.on("remove", () => {
    for (const type of ["pointerdown", "wheel", "keydown"]) window.removeEventListener(type, manualCameraInput, true);
  });
  map.addControl(new maplibregl.AttributionControl({ compact: true }), "bottom-right");
  // MapLibre opens compact attribution when the first TileJSON arrives. Start
  // with its information button, leaving all credits available on demand.
  const attribution = map.getContainer().querySelector(".maplibregl-ctrl-attrib");
  const compactAttribution = () => {
    if (!attribution?.classList.contains("maplibregl-compact") || attribution.classList.contains("maplibregl-attrib-empty")) return;
    attribution.classList.remove("maplibregl-compact-show");
    attribution.removeAttribute("open");
    const button = attribution.querySelector("summary");
    button.title = "Сведения о карте";
    button.setAttribute("aria-label", "Сведения о карте");
    map.off("sourcedata", compactAttribution);
    map.off("styledata", compactAttribution);
  };
  map.on("sourcedata", compactAttribution);
  map.on("sourcedata", viewportSourceReady);
  map.on("sourcedataloading", viewportSourceReady);
  map.on("error", viewportSourceReady);
  map.on("dataabort", viewportSourceReady);
  map.on("styledata", compactAttribution);
  compactAttribution();

  const initializeMapLayers = () => {
    if (mapReady) return;
    map.addSource("shadows", {
      type: "geojson",
      data: shadowCollection(null),
    });
    map.addSource("buildings", {
      type: "geojson",
      data: { type: "FeatureCollection", features: [] },
    });
    map.addSource("selected-location", {
      type: "geojson",
      data: { type: "FeatureCollection", features: [] },
    });
    map.addSource("sun-direction", {
      type: "geojson", data: { type: "FeatureCollection", features: [] },
    });
    map.addLayer({
      id: "ground-shadows",
      type: "fill",
      source: "shadows",
      paint: {
        "fill-color": "#17231f",
        "fill-opacity": state.shadowOpacity,
      },
    });
    // Even at 85° latitude a 100px scale is over 250m below zoom 11.
    // At street zoom prepare the vector fallback before the first tilt.
    map.addLayer({
      id: "basemap-volumes", type: "fill-extrusion", source: "openmaptiles", "source-layer": "building", minzoom: 11,
      filter: ["all", [">", ["to-number", ["get", "render_height"], 0], 0], ["!=", ["get", "hide_3d"], true]],
      layout: { visibility: state.buildings ? "visible" : "none" },
      paint: { ...extrusionPaint(true), "fill-extrusion-opacity": 0 },
    });
    map.addLayer({
      id: "buildings-flat",
      type: "fill",
      source: "buildings",
      paint: {
        "fill-color": buildingColors().fill,
        "fill-opacity": state.buildingOpacity,
        "fill-outline-color": buildingColors().outline,
      },
    });
    map.addLayer({
      id: "buildings-3d",
      type: "fill-extrusion",
      source: "buildings",
      paint: extrusionPaint(),
    });
    map.addLayer({
      id: "sun-line", type: "line", source: "sun-direction",
      filter: ["==", ["get", "kind"], "line"],
      paint: { "line-color": "#ed9c13", "line-width": 3, "line-dasharray": [2, 1] },
    });
    map.addLayer({
      id: "sun-head", type: "circle", source: "sun-direction",
      filter: ["==", ["get", "kind"], "head"],
      paint: { "circle-radius": 9, "circle-color": "#ffba2c", "circle-stroke-color": "#fff4cc", "circle-stroke-width": 3 },
    });
    window.SloiMapSelection.addMarkerImages(map);
    map.addLayer(window.SloiMapSelection.selectionLayer());

    // Stable ceilings for base overlays, modules, route lines and vehicles.
    // Route points and the selected location stay above them.
    for (const id of ["module-anchor", "route-lines-anchor", "live-vehicles-anchor", "transport-icons-anchor", "bookmarks-anchor", "route-points-anchor"]) {
      map.addLayer({ id, type: "background", paint: { "background-opacity": 0 } }, "selected-location");
    }
    // Labels on top of the line stay readable where a route follows a road.
    // Keep all stop symbols and moving vehicles above the basemap text.
    for (const id of map.getLayersOrder()) {
      if (/^base-(light|dark):(highway[-_]name|label_|water_name)/.test(id)) map.moveLayer(id, "transport-icons-anchor");
    }
    // Saved locations are fixed above map labels and route lines, below
    // live vehicles, journey endpoints and the active selection.
    distances.update(window.SloiMapCamera.scaleMeters(map.getCenter().lat, map.getZoom()));
    bookmarkLayer.attach(map, state.basemap, "bookmarks-anchor");
    const buildingInfo = window.SloiBuildingInfo;
    map.addLayer(buildingInfo.labelLayer("building-numbers", "buildings", state.basemap), "route-lines-anchor");
    for (const id of buildingInfo.baseNumberLayers) map.moveLayer(id, "building-numbers");
    mapReady = true;
    streetPreview = window.SloiStreetPreview.install(map, state.basemap);
    stopNames = window.SloiBusStops.install(map, state.basemap, () => mapTouchActive);
    refreshWorldTheme = window.SloiWorldOverview.install(map, () => state.basemap, elements.locate);
    offlineBasemap.refresh();
    initializeLayerRuntime();
    applyMapState();
    showFrame(state.frame);
    scheduleViewportTiles();
    restoreCustomLayers();
    initializeModules();
    routingUI = window.SloiRoutingUI.install({ map, distances, lineAnchor: "live-vehicles-anchor",
      bookmarks: journeyBookmarks,
      modeStorage: appStorage,
      getDestination: () => selectedPlace?.kind === "gps" ? null : selectedPlace,
      getSavedPlaces: () => savedPlaces.list(),
      getRecentPlaces: () => searchHistory.list().filter(item => item.kind === "place").map(historyPlace),
      onSearchChoice: (place, query) => rememberSearch(placeHistoryEntry(place, query)),
      placeProviders: [transitSearch],
      getCurrentPosition,
      searchPlaces: queryPlaceSuggestions, placeSearchOptions,
      onOpen() {
        leavePlaceSurface(); transportUI?.close(); closeSheet(false); cancelSearch(); invalidateLocation();
        setLayerVisibility("selected-location", false);
      },
      onRouteChange(active) {
        stopNames.hideFor("journey", active);
        setLayerVisibility("selected-location", !active && !routingUI?.isOpen());
      },
      onJourneyChange: journeys => {
        if (popup?.getElement()?.classList.contains("vehicle-popup")) popup.remove();
        transportUI?.showJourneyVehicles(journeys);
      },
      onClose() {
        setLayerVisibility("selected-location", !routingUI?.isActive());
        $("route-open").focus({ preventScroll: true });
      },
    });
    elements.loading.classList.add("is-hidden");
    if (pendingGeo) { const request = pendingGeo; pendingGeo = null; openGeoRequest(request); }

    installBuildingHover(buildingInfo);
  };
  // Local overlays must not wait for raster tiles or a load event that already fired.
  function startLayers() {
    try { initializeMapLayers(); }
    catch (error) {
      mapReady = false;
      console.error("Map layers failed", error);
      showFatal("Не удалось подготовить слои карты");
    }
  }
  if (map.isStyleLoaded()) startLayers();
  else map.once("style.load", startLayers);

  map.on("error", (event) => {
    console.warn("MapLibre error", event.error);
  });
  map.on("move", updateMapDetail);
  map.on("movestart", event => {
    distances.beginMove(event.sloiRouteFit ? "journey" : event.sloiOverview);
    if (mapTouchActive && touchMoved) return;
    touchMoved = mapTouchActive;
    beginCameraChange();
  });
  map.on("moveend", () => { if (!mapTouchActive) finishCameraChange(); });
  map.on("resize", () => { if (pendingPlaceCenter) requestAnimationFrame(() => settlePlaceAfterKeyboard(true)); });
  const vehicleLayers = ["bus", "tram", "trolley"].flatMap(type =>
    ["vehicle-icon", "point", "label"].map(suffix => `module-spb-live:${type}-${suffix}`));
  function vehicleAt(point) {
    if (!navigator.onLine || placesUI.isPicking()) return null;
    const layers = vehicleLayers.filter(id => map.getLayer(id));
    if (!layers.length) return null;
    return map.queryRenderedFeatures(point, { layers }).find(feature => feature.properties.kind === "vehicle");
  }
  const pointGesture = window.SloiMapSelection.install(map, {
    enabled: () => mapReady && !routingUI?.isPicking?.() && !placesUI.isEditing() && !activePanel
      && !skateUI?.active() && !windUI?.active()
      && !mapTouchActive && $("settings-page").hidden,
    canPick: () => !vehicleWatch?.picking() && !routingUI?.isGuiding(),
    onPick: pointFromMap,
    movingTarget: vehicleAt,
  });
  map.on("click", (event) => {
    if (!mapReady || routingUI?.isPicking?.() || pointGesture.consumed() || placesUI.isEditing()) return;
    if (vehicleWatch?.picking()) {
      const stop = map.queryRenderedFeatures(event.point).find(feature => feature.geometry.type === "Point" &&
        ["module-spb-bus:route-source", "stop-names", "route-plan-source"].includes(feature.source)
        && ["stop", "bus_stop"].includes(feature.properties.kind));
      vehicleWatch.pick(stop?.geometry.coordinates || event.lngLat.wrap().toArray(), stop?.properties.name);
      return;
    }
    if (skateUI?.active()) { skateUI.tap(event, map.queryRenderedFeatures(event.point)); return; }
    if (windUI?.active()) { windUI.tap(event); return; }
    if (routingUI?.isGuiding()) {
      // A passenger can check a position's age without opening another
      // route, changing an endpoint or leaving the current journey.
      const vehicle = navigator.onLine && (pointGesture.takeTarget(event.point) || vehicleAt(event.point));
      if (vehicle) showCustomPopup({ features: [vehicle], lngLat: event.lngLat });
      return;
    }
    if (placesUI.isPicking()) { pointFromMap(event.lngLat); return; }
    const features = map.queryRenderedFeatures(event.point);
    if (selectedPlace && features.some(feature => feature.layer.id === "selected-location")) {
      if (selectedPlace.kind === "bus_stop") { showSelectedStop(selectedPlace); return; }
      popup?.remove(); placesUI.open(selectedPlace); return;
    }
    const moduleFeature = (navigator.onLine && pointGesture.takeTarget(event.point))
      || features.find(feature => bookmarkLayer.hit(feature) || feature.source === "stop-names" || /^(?:module|custom)-/.test(feature.layer.id));
    if (moduleFeature && bookmarkLayer.hit(moduleFeature)) {
      const input = cameraInputGeneration;
      bookmarkLayer.activate(moduleFeature, () => input === cameraInputGeneration && !map.isMoving()
        && !activePanel && $("settings-page").hidden && !routingUI?.isGuiding() && !routingUI?.isPicking()
        && !placesUI.isPicking() && !placesUI.isEditing());
      return;
    }
    if (skateUI && !$("skate-add").hidden && (!moduleFeature || moduleFeature.layer.id.startsWith("module-skate:"))) {
      const layers = window.SloiSkate.lineLayers.filter(id => map.getLayer(id));
      const { x, y } = event.point;
      if (layers.length && skateUI.tap(event, map.queryRenderedFeatures([[x - 10, y - 10], [x + 10, y + 10]], { layers }))) return;
    }
    if (moduleFeature) showCustomPopup({ features: [routeStopAt(moduleFeature, event.point) || moduleFeature], lngLat: event.lngLat });
    else {
      const buildings = features.filter(feature => window.SloiBuildingInfo.isBuildingLayer(feature.layer.id)
        && (feature.layer.type !== "fill-extrusion" || map.getPaintProperty(feature.layer.id, "fill-extrusion-opacity") !== 0));
      if (buildings.length) buildingPopup(event, buildings);
      else if (!placesUI.isEditing()) placesUI.close();
    }
  });
} catch (error) {
  console.error(error);
  showFatal(error.message || "Ошибка запуска карты");
}
