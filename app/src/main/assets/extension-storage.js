(function (root) {
  "use strict";
  const limits = Object.freeze({
    "sloi-modules-state": 512 * 1024,
    "sloi-transport-presets": 64 * 1024,
    "sloi-saved-places": 256 * 1024,
    "sloi-saved-journeys": 192 * 1024,
    "sloi-route-mode": 7,
    "sloi-search-history": 64 * 1024,
    "sloi-layer-distances": 4096,
    "sloi-skate-segments": 512 * 1024,
    "sloi-wind-forecast": 32768,
  });
  function create({ native, fallback } = {}) {
    const durable = typeof native?.readExtensionState === "function" && typeof native?.writeExtensionState === "function";
    function checkKey(key) { if (!Object.hasOwn(limits, key)) throw new Error("Неизвестное хранилище расширения"); }
    function checkValue(key, value) {
      checkKey(key);
      if (typeof value !== "string" || value.length > limits[key] || new TextEncoder().encode(value).length > limits[key]) throw new Error("Слишком большой объём настроек расширения");
    }
    function writeNative(key, value) {
      if (native.writeExtensionState(key, value) !== true) throw new Error("Не удалось сохранить настройки на устройстве");
    }
    return Object.freeze({
      getItem(key) {
        checkKey(key);
        if (durable) {
          const value = native.readExtensionState(key);
          if (value !== null && value !== undefined) { checkValue(key, value); return value; }
          if (key === "sloi-wind-forecast") return null;
          const previous = fallback?.getItem(key) ?? null;
          if (previous !== null) {
            checkValue(key, previous);
            if (key === "sloi-skate-segments" && typeof native.compareAndSetExtensionState === "function") {
              const result = native.compareAndSetExtensionState(key, null, previous);
              if (result === 0) {
                const latest = native.readExtensionState(key);
                checkValue(key, latest);
                return latest;
              }
              if (result !== 1) throw new Error("Не удалось перенести участки");
            } else writeNative(key, previous);
          }
          return previous;
        }
        const value = fallback?.getItem(key) ?? null;
        if (value !== null) checkValue(key, value);
        return value;
      },
      setItem(key, value) {
        checkValue(key, value);
        if (durable) {
          // Android acknowledges only after the disk commit, independently of
          // WebView's delayed localStorage flush or sudden process termination.
          writeNative(key, value);
          if (key === "sloi-wind-forecast") return;
          try { fallback?.setItem(key, value); } catch (_) { /* Native is authoritative. */ }
        } else {
          if (!fallback) throw new Error("Хранилище настроек недоступно");
          fallback.setItem(key, value);
        }
      },
      compareAndSetItem(key, expected, value) {
        checkValue(key, value);
        if (expected !== null) checkValue(key, expected);
        if (durable && typeof native.compareAndSetExtensionState === "function") {
          const result = native.compareAndSetExtensionState(key, expected, value);
          if (result === 0) return false;
          if (result !== 1) throw new Error("Не удалось сохранить изменения на устройстве");
          try { fallback?.setItem(key, value); } catch (_) { /* Native is authoritative. */ }
        } else {
          if (this.getItem(key) !== expected) return false;
          this.setItem(key, value);
        }
        return true;
      },
    });
  }
  root.SloiExtensionStorage = Object.freeze({ create });
})(typeof window !== "undefined" ? window : globalThis);
