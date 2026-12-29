(function (root) {
  "use strict";

  const fileType = "SloiDataExtension";
  const maxBytes = 2 * 1024 * 1024;
  const maximumZoom = 19;
  const idPattern = /^[a-z](?:[a-z0-9-]{0,42}[a-z0-9])?$/;
  const propertyPattern = /^[\p{L}][\p{L}\p{N}_.:-]{0,63}$/u;
  const defaultColor = "#7856bd";
  const entity = { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" };

  function object(value, label) {
    if (!value || typeof value !== "object" || Array.isArray(value)) {
      throw new Error(`${label}: ожидался объект`);
    }
    return value;
  }

  function line(value, label, maxLength, required = false) {
    if (value === undefined && !required) return "";
    const text = typeof value === "string" ? value.trim().replace(/\s+/g, " ") : "";
    if (text.length > maxLength || (required && !text) || typeof value !== "string") {
      throw new Error(`${label}: нужно указать текст до ${maxLength} символов`);
    }
    return text;
  }

  function normalizeSettings(value, hasFilter) {
    const { minZoom, filterEnabled } = object(value, "Настройки слоя");
    if (!Number.isInteger(minZoom) || minZoom < 0 || minZoom > maximumZoom) {
      throw new Error(`Масштаб показа должен быть целым числом от 0 до ${maximumZoom}`);
    }
    if (typeof filterEnabled !== "boolean" || (filterEnabled && !hasFilter)) {
      throw new Error("Указано неверное состояние фильтра");
    }
    return { minZoom, filterEnabled };
  }

  function storageId(id) {
    if (typeof id !== "string" || !idPattern.test(id)) {
      throw new Error("Идентификатор расширения должен состоять из строчных латинских букв, цифр и дефисов");
    }
    return `custom-extension-${id}`;
  }

  function normalizeMetadata(value) {
    const { id, revision, description, attribution, license, minZoom, filter, filterEnabled } = object(value, "Расширение");
    storageId(id);
    if (revision !== undefined && (!Number.isInteger(revision) || revision < 1 || revision > 2147483647)) {
      throw new Error("Ревизия должна быть целым числом от 1 до 2147483647");
    }
    const metadata = {
      id,
      description: line(description, "Описание", 400),
      attribution: line(attribution, "Источник данных", 180, true),
      license: line(license, "Лицензия", 120, revision !== undefined),
      ...(revision !== undefined ? { revision } : {}),
      ...normalizeSettings({ minZoom, filterEnabled }, Boolean(filter)),
    };
    if (filter !== undefined) {
      const { label, property, value: expected } = object(filter, "Фильтр");
      const validValue = typeof expected === "boolean" || (typeof expected === "number" && Number.isFinite(expected)
        && Math.abs(expected) <= 1e12) || (typeof expected === "string" && expected.length <= 200);
      if (typeof property !== "string" || !propertyPattern.test(property)
        || ["constructor", "prototype"].includes(property) || !validValue) {
        throw new Error("Фильтру нужно поле GeoJSON и простое сравниваемое значение");
      }
      metadata.filter = { label: line(label, "Название фильтра", 80, true), property, value: expected };
    }
    return metadata;
  }

  function prepareImport(filename, text) {
    if (typeof text !== "string" || text.length > maxBytes || new TextEncoder().encode(text).length > maxBytes) {
      throw new Error("Файл должен содержать текст JSON размером до 2 МиБ");
    }
    let data;
    try { data = JSON.parse(text.replace(/^\ufeff/, "")); }
    catch (_) { throw new Error("В файле есть ошибка синтаксиса JSON"); }
    if (data?.type !== fileType && !/\.sloi\.json$/i.test(filename || "")) {
      const name = String(filename || "Мой слой").replace(/\.(geojson|json)$/i, "").trim().slice(0, 60);
      return { name: name || "Мой слой", color: defaultColor, data };
    }
    if (data?.type !== fileType || data.version !== 1) {
      throw new Error("Поддерживаются файлы расширений Слоёв версии 1");
    }
    const style = data.style === undefined ? {} : object(data.style, "Оформление");
    const filterEnabled = data.filter === undefined ? false : object(data.filter, "Фильтр").enabled ?? false;
    const extension = normalizeMetadata({
      id: data.id,
      revision: data.revision,
      description: data.description,
      attribution: data.attribution,
      license: data.license,
      minZoom: style.minZoom ?? 13,
      filter: data.filter,
      filterEnabled,
    });
    return {
      id: storageId(extension.id),
      name: line(data.name, "Название слоя", 60, true),
      color: style.color ?? defaultColor,
      data: data.data,
      extension,
    };
  }

  function confirmUpdate(current, next) {
    function summary({ name, extension, featureCount, bounds }) {
      const revision = extension.revision ? `ревизия ${extension.revision}` : "без ревизии";
      const area = bounds.map(point => `[${point.map(value => value.toFixed(4)).join(", ")}]`).join(" — ");
      return `«${name}», ${revision}\nИсточник: ${extension.attribution}\nЛицензия: ${extension.license || "не указана"}`
        + `\nОбъектов: ${featureCount}\nГраницы (долгота, широта): ${area}`;
    }
    return root.confirm(`Обновить слой?\n\nСейчас: ${summary(current)}\n\nПосле обновления: ${summary(next)}`
      + "\n\nНастройки показа сохранятся. Если правило фильтра изменилось, применится настройка из файла.");
  }

  function attributionHtml(extension) {
    return extension?.attribution.replace(/[&<>"']/g, (char) => entity[char]);
  }

  function applyToMap(map, layers, extension) {
    if (!extension) return;
    const predicate = extension.filterEnabled
      ? ["==", ["get", extension.filter.property], extension.filter.value]
      : null;
    for (const spec of layers) {
      const layer = map.getLayer(spec.id);
      if (!layer) continue;
      if ((layer.minzoom ?? 0) !== extension.minZoom) {
        map.setLayerZoomRange(spec.id, extension.minZoom, spec.maxzoom ?? 24);
      }
      const desired = predicate ? ["all", spec.filter, predicate] : spec.filter;
      if (JSON.stringify(map.getFilter(spec.id)) !== JSON.stringify(desired)) {
        map.setFilter(spec.id, desired);
      }
    }
  }

  // Use the same Mercator plane as the map so a focus point lies on the drawn segment.
  function nearestVisiblePoint(entry, [lng, lat]) {
    const { extension } = entry;
    const filter = extension?.filterEnabled ? extension.filter : null;
    const radians = Math.PI / 180;
    const project = (latitude) => Math.asinh(Math.tan(latitude * radians)) / radians;
    const centerX = lng - 360 * Math.round(lng / 360);
    const centerY = project(lat);
    let best = null;
    let distance = Infinity;

    function consider(x, y, latitude) {
      const dx = x - centerX;
      const d = (dx - 360 * Math.round(dx / 360)) ** 2 + (y - centerY) ** 2;
      if (d < distance) {
        distance = d;
        best = [x, latitude ?? Math.atan(Math.sinh(y * radians)) / radians];
      }
    }

    function visitLine(points, ring = false) {
      let inside = false;
      let x = points[0][0];
      let y = project(points[0][1]);
      consider(x, y, points[0][1]);
      for (let i = 1; i < points.length; i += 1) {
        const [nextX, latitude] = points[i];
        const nextY = project(latitude);
        const dx = nextX - x;
        const dy = nextY - y;
        const lengthSquared = dx * dx + dy * dy;
        consider(nextX, nextY, latitude);
        if (lengthSquared > 0) {
          // A neighbouring world copy can be nearer across the antimeridian.
          for (let offset = -360; offset <= 360; offset += 360) {
            const cx = centerX + offset;
            const t = ((cx - x) * dx + (centerY - y) * dy) / lengthSquared;
            if (t > 0 && t < 1) consider(x + t * dx, y + t * dy);
          }
        }
        if (ring && (y > centerY) !== (nextY > centerY) && centerX < x + dx * (centerY - y) / dy) {
          inside = !inside;
        }
        x = nextX;
        y = nextY;
      }
      return inside;
    }

    function visitPolygon(rings) {
      let inside = visitLine(rings[0], true);
      for (let i = 1; i < rings.length; i += 1) {
        if (visitLine(rings[i], true)) inside = false;
      }
      if (inside) consider(centerX, centerY, lat);
    }

    for (const { properties, geometry } of entry.data.features) {
      if (filter && properties[filter.property] !== filter.value) continue;
      const { type, coordinates } = geometry;
      const multi = type.startsWith("Multi");
      for (const part of multi ? coordinates : [coordinates]) {
        if (type.endsWith("Point")) consider(part[0], project(part[1]), part[1]);
        else if (type.endsWith("LineString")) visitLine(part);
        else visitPolygon(part);
      }
      if (distance === 0) break;
    }
    return best;
  }

  function controls(extension, save) {
    const form = document.createElement("form");
    form.className = "module-settings data-extension-settings";
    const zoomLabel = document.createElement("label");
    zoomLabel.textContent = "Показывать с масштаба";
    const zoom = document.createElement("select");
    zoom.name = "minZoom";
    for (let level = 0; level <= maximumZoom; level += 1) {
      const option = document.createElement("option");
      option.value = String(level);
      option.textContent = level === 0 ? "При любом масштабе" : String(level);
      zoom.append(option);
    }
    zoom.value = String(extension.minZoom);
    zoomLabel.append(zoom);
    form.append(zoomLabel);

    let filter;
    if (extension.filter) {
      const filterLabel = document.createElement("label");
      filterLabel.className = "module-option-flag";
      filter = document.createElement("input");
      filter.type = "checkbox";
      filter.name = "filterEnabled";
      filter.checked = extension.filterEnabled;
      const labelText = document.createElement("span");
      labelText.textContent = extension.filter.label;
      filterLabel.append(filter, labelText);
      form.append(filterLabel);
    }

    const submit = document.createElement("button");
    submit.type = "submit";
    submit.className = "primary-button";
    submit.textContent = "Сохранить настройки";
    const status = document.createElement("p");
    status.className = "module-status";
    status.hidden = true;
    status.setAttribute("role", "status");
    form.append(submit, status);
    form.addEventListener("submit", async (event) => {
      event.preventDefault();
      if (submit.disabled) return;
      const settings = { minZoom: Number(zoom.value), filterEnabled: Boolean(filter?.checked) };
      submit.disabled = true;
      zoom.disabled = true;
      if (filter) filter.disabled = true;
      status.hidden = true;
      try {
        await save(settings);
        status.classList.remove("is-error");
        status.textContent = "Настройки сохранены";
      } catch (error) {
        status.classList.add("is-error");
        status.textContent = error?.message || "Не удалось сохранить настройки";
      } finally {
        submit.disabled = false;
        zoom.disabled = false;
        if (filter) filter.disabled = false;
        status.hidden = false;
      }
    });
    return form;
  }

  root.SloiDataExtension = Object.freeze({
    prepareImport, confirmUpdate, normalizeMetadata, normalizeSettings, storageId, attributionHtml,
    applyToMap, nearestVisiblePoint, controls,
  });
})(typeof window !== "undefined" ? window : globalThis);
