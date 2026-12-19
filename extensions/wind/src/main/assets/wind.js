(function (root) {
  "use strict";

  const weather = root.SloiWindForecast, model = root.SloiWindField;
  const defaults = { manual: false, speed: 5, from: 270 };
  const manifest = { id: "wind", apiVersion: 1, version: "1.1.0", title: "Ветер",
    description: "Прогноз по часам и влияние застройки на поток у земли", capabilities: [], defaults };
  const directions = ["С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ"];
  const cardinal = degrees => directions[Math.round(degrees / 45) % 8];
  const number = value => Number(value.toFixed(1)).toString().replace(".", ",");
  const value = speed => number(speed) + " м/с";
  const icon = name => root.SloiIcons.create(name);
  const $ = id => document.getElementById(id);
  const credit = '<a href="https://open-meteo.com/" rel="noreferrer">Open-Meteo</a> · '
    + '<a href="https://creativecommons.org/licenses/by/4.0/" rel="noreferrer">CC BY 4.0</a>';
  function arrow() {
    const node = icon("back");
    node.classList.add("wind-arrow");
    return node;
  }
  function orient(node, to, bearing) {
    node.style.transform = "rotate(" + (to + 90 - bearing) + "deg)";
  }
  function screenAngle(map, point, to) {
    const angle = to * Math.PI / 180;
    const a = map.project(point), b = map.project([point.lng + Math.sin(angle) * .00001 /
      Math.cos(point.lat * Math.PI / 180), point.lat + Math.cos(angle) * .00001]);
    return model.bearing(b.x - a.x, b.y - a.y);
  }
  function describe(reading, row) {
    const { road, vector, detail, pending, error } = reading;
    if (row.speed < .25) return "Штиль";
    if (!detail) return "Приблизьте карту до улицы";
    if (pending) return "Считаю поток у домов…";
    if (error) return "Модель недоступна · только фон";
    if (reading.outside) return "Только фон · за границей расчёта";
    if (!vector) return "Только фон · нет данных о домах";
    if (vector.blocked) return "Внутри дома · выберите улицу";
    const ratio = vector.ratio;
    const exposure = ratio < .33 ? "Заметно тише" : ratio < .66 ? "Примерно вдвое тише" : ratio < 1.14 ? "Как на открытом месте"
      : ratio < 1.4 ? "Усиление" : "Сильное усиление";
    if (ratio < .12 || !road) return exposure;
    const alignment = Math.abs(road.u * vector.u + road.v * vector.v) / ratio;
    return exposure + (alignment > .84 ? " · вдоль улицы" : alignment < .5 ? " · поперёк улицы" : " · наискосок");
  }

  function install({ map, host, storage, base, scale, distances, economy, localFeatures, scheduleGeometry, begin, settings }) {
    let session = null, cache, selection = null, hour = null, hourSignature = "";
    let expanded = false;
    const surface = document.createElement("div");
    surface.id = "wind-ui";
    surface.innerHTML = `
      <button id="wind-chip" class="glass" type="button" aria-label="Ветер на карте" aria-expanded="false" hidden>
        <span class="wind-speed"></span>
      </button>
      <div id="wind-probe" aria-hidden="true" hidden></div>
      <section id="wind-panel" aria-label="Ветер на улице" class="glass" hidden>
        <header>
          <span id="wind-compass"></span>
          <div class="wind-heading"><strong id="wind-location"></strong><div id="wind-local" role="status"></div></div>
          <button class="icon-button" id="wind-close" type="button" aria-label="Свернуть ветер"></button>
        </header>
        <div id="wind-reading"></div>
        <div id="wind-hours" aria-label="Почасовой прогноз" role="group"></div>
        <div id="wind-actions">
          <button type="button" class="text-action" id="wind-retry">Повторить</button>
          <button type="button" class="text-action" id="wind-options">Задать вручную</button>
        </div>
        <footer><div id="wind-origin"></div><button type="button" id="wind-about">О слое</button></footer>
      </section>`;
    host.register(manifest, activate);
    document.body.append(surface);
    surface.inert = map.getContainer().inert;
    const chip = $("wind-chip"), panel = $("wind-panel"), marker = $("wind-probe");
    const direction = arrow(), localArrow = arrow(), pinArrow = arrow();
    chip.prepend(direction);
    const fallbackIcon = icon("wind");
    $("wind-compass").append(localArrow, fallbackIcon); marker.append(pinArrow);
    $("wind-close").append(icon("close"));
    const detailBox = document.createElement("div");
    detailBox.className = "wind-settings";
    detailBox.innerHTML = `
      <button type="button" id="wind-show" class="primary-button">Посмотреть на карте</button>
      <div class="segment" id="wind-source-mode" role="group" aria-label="Источник ветра">
        <button type="button" data-manual="false">Прогноз</button>
        <button type="button" data-manual="true">Вручную</button>
      </div>
      <div id="wind-manual" hidden>
        <label>Откуда дует<select id="wind-from" aria-label="Откуда дует"></select></label>
        <label>Скорость <output for="wind-speed" id="wind-speed-out"></output></label>
        <input type="range" id="wind-speed" min="0" max="25" step="0.5" aria-label="Скорость ветра">
      </div>
      <p id="wind-provider">Прогноз на высоте 10 м. Пока слой включён, для обновлений и при переходе в другой район Open-Meteo получает округлённый центр карты. Сохранённый прогноз доступен без сети до суток.</p>
      <div class="wind-legend"><span>Тише</span><span>Открыто</span><span>Сильнее</span></div>
      <p>Стрелки показывают, куда дует ветер. Нажмите на скорость, затем на улицу, чтобы сравнить места.</p>
      <p>У домов показана примерная сила потока на высоте 1,75 м по форме и высоте зданий. Модель не учитывает рельеф, деревья и отдельные порывы.</p>
      <p>Данные ${credit}. Расчёт у зданий выполнен в «Слоях».</p>`;
    function sync(config) {
      if (!detailBox.isConnected) return;
      const manual = config.manual;
      for (const b of $("wind-source-mode").children) b.setAttribute("aria-pressed", String((b.dataset.manual === "true") === manual));
      $("wind-manual").hidden = !manual;
      $("wind-provider").hidden = manual;
      $("wind-speed").value = String(config.speed);
      $("wind-speed-out").value = value(config.speed);
      $("wind-from").value = String(config.from);
    }
    function mount(detail) {
      detail.append(detailBox);
      const names = ["С севера", "С северо-востока", "С востока", "С юго-востока", "С юга", "С юго-запада", "С запада", "С северо-запада"];
      names.forEach((name, i) => $("wind-from").append(new Option(name, String(i * 45))));
      sync(host.get("wind").settings);
      $("wind-source-mode").addEventListener("click", event => {
        const source = event.target.closest("button");
        if (source) host.configure("wind", { manual: source.dataset.manual === "true" });
      });
      $("wind-from").addEventListener("change", event => host.configure("wind", { from: Number(event.target.value) }));
      $("wind-speed").addEventListener("input", event => { $("wind-speed-out").value = value(Number(event.target.value)); });
      $("wind-speed").addEventListener("change", event => host.configure("wind", { speed: Number(event.target.value) }));
      $("wind-show").addEventListener("click", async () => {
        if (!host.get("wind").enabled) await host.enable("wind");
        if (!session) return;
        expand();
        const target = Math.min(distances.value("wind") || 100, 80);
        if (scale() > target) {
          map.easeTo({ zoom: Math.min(map.getMaxZoom(), map.getZoom() + Math.log2(scale() / target) + .1),
            duration: root.matchMedia("(prefers-reduced-motion: reduce)").matches ? 0 : 460 });
        }
      });
    }

    function expand() {
      if (!session || expanded) return;
      begin();
      expanded = true; selection = null;
      document.body.classList.add("wind-exploring");
      chip.setAttribute("aria-expanded", "true"); panel.hidden = false;
      session.render();
      $("wind-close").focus({ preventScroll: true });
    }
    function back() {
      if (!expanded) return false;
      expanded = false; selection = null;
      document.body.classList.remove("wind-exploring");
      chip.setAttribute("aria-expanded", "false"); panel.hidden = marker.hidden = true;
      if (hour !== null) { hour = null; session?.refresh(); }
      if (!chip.hidden) chip.focus({ preventScroll: true });
      return true;
    }
    chip.addEventListener("click", expand);
    $("wind-close").addEventListener("click", back);
    $("wind-about").addEventListener("click", () => { back(); settings(); });
    $("wind-options").addEventListener("click", () => { back(); settings(); });
    $("wind-retry").addEventListener("click", () => session?.refresh(true));
    $("wind-hours").addEventListener("click", event => {
      const button = event.target.closest("button");
      if (!button) return;
      hour = Number(button.dataset.at) || null;
      session?.refresh();
    });

    function renderHours(rows, entry) {
      const strip = $("wind-hours");
      strip.hidden = rows.length < 2;
      if (strip.hidden) { hourSignature = ""; return; }
      const signature = JSON.stringify([entry.offset, rows]);
      if (hourSignature !== signature) {
        hourSignature = signature;
        strip.replaceChildren(...rows.map((row, i) => {
          const b = document.createElement("button");
          b.type = "button";
          b.dataset.at = i ? String(row.time) : "0";
          const label = document.createElement("span"), amount = document.createElement("strong");
          label.textContent = i ? weather.clock(entry, row.time) : "Сейчас";
          amount.textContent = number(row.speed);
          b.setAttribute("aria-label", label.textContent + " · " + value(row.speed));
          b.append(label, amount); return b;
        }));
        strip.scrollLeft = 0;
      }
      for (const b of strip.children) b.setAttribute("aria-pressed", String(Number(b.dataset.at) === (hour || 0)));
    }

    function activate(ctx) {
      const manual = ctx.settings.manual;
      const config = { speed: ctx.settings.speed, from: ctx.settings.from, gust: null };
      if (config.speed < 0 || config.speed > 25 || config.from < 0 || config.from >= 360 || config.from % 45) {
        throw new Error("Проверьте скорость и направление ветра");
      }
      let row, entry, rows = [], waiting = null, retryAt = 0, failure = false, area = null;
      let timer, dataTimer, ended = false;
      let probe = null;
      const visible = () => scale() <= (distances.value("wind") || 1500);
      const covered = () => visible() && (manual || (entry && weather.near(map.getCenter().wrap(), entry)));
      const overlay = root.SloiWindOverlay.create({ map, base, scale, economy, localFeatures, changed: render, covered });
      const needsBuildings = () => visible() && scale() <= root.SloiWindOverlay.maxScale && row?.speed >= .25;

      function positionProbe() {
        const { point, angle } = probe;
        const screen = map.project(point);
        marker.style.left = screen.x + "px"; marker.style.top = screen.y + "px";
        const direction = screenAngle(map, point, angle);
        orient(localArrow, direction, 0); orient(pinArrow, direction, 0);
      }

      function render() {
        if (ended) return;
        const range = visible();
        chip.hidden = !range;
        const calm = row && row.speed < .25;
        chip.querySelector(".wind-speed").textContent = row ? (manual ? "Вручную · " : "") + value(row.speed)
          : waiting ? "Ветер…" : "Нет прогноза";
        direction.style.display = row && !calm ? "" : "none";
        const to = row ? (row.from + 180) % 360 : 0;
        orient(direction, screenAngle(map, map.getCenter(), to), 0);
        const stale = !manual && entry && (row !== entry.current || failure || !navigator.onLine);
        chip.classList.toggle("cached", Boolean(stale));
        if (!expanded) return;
        const display = range && Boolean(row);
        marker.hidden = $("wind-reading").hidden = !display;
        $("wind-actions").hidden = !range || display || Boolean(waiting);
        $("wind-origin").innerHTML = manual ? "Задано вручную" : credit;
        renderHours(display ? rows : [], entry);
        if (!display) {
          probe = null;
          localArrow.style.display = "none"; fallbackIcon.style.display = "";
          surface.dataset.band = "1";
          $("wind-location").textContent = range ? "Ветер" : "Приблизьте карту";
          $("wind-local").textContent = !range ? "За пределом слоя" : waiting ? "Получаю прогноз…" : "Прогноз недоступен";
          return;
        }
        const canvas = map.getCanvas();
        const box = panel.getBoundingClientRect();
        const side = box.left > canvas.clientWidth * .4;
        if (selection) {
          const p = map.project(selection);
          if (p.x < 18 || p.y < 18 || p.x > (side ? box.left : canvas.clientWidth) - 18 ||
              p.y > (side ? canvas.clientHeight : box.top) - 18) selection = null;
        }
        const target = selection || map.unproject(side ? [box.left / 2, canvas.clientHeight / 2]
          : [canvas.clientWidth / 2, Math.min(canvas.clientHeight / 2, box.top * .58)]);
        const reading = overlay.reading(target, !selection);
        const point = reading.point;
        const local = reading.vector;
        const angle = local && !local.blocked && local.ratio >= .12 ? model.bearing(local.u, local.v) : to;
        const undirected = calm || local?.blocked || local?.ratio < .12;
        localArrow.style.display = pinArrow.style.display = undirected ? "none" : "";
        fallbackIcon.style.display = undirected ? "" : "none";
        probe = { point, angle };
        positionProbe();
        const color = local && !local.blocked ? root.SloiWindRender.band(local.ratio) : 1;
        surface.dataset.band = String(color);
        $("wind-location").textContent = local?.blocked ? "Здание" :
          reading.road?.name || (reading.detail ? "Ветер в точке" : "Ветер в районе");
        $("wind-local").textContent = describe(reading, row);
        const parts = [manual ? "Вручную" : "На 10 м", value(row.speed)];
        if (!calm) parts.push(cardinal(row.from) + " → " + cardinal(to));
        if (row.gust !== null) parts.push("порывы " + value(row.gust));
        $("wind-reading").textContent = parts.join(" · ");
        if (!manual && stale && (!hour || failure || !navigator.onLine)) {
          $("wind-origin").prepend("Кэш " + weather.clock(entry, entry.saved) + " · ");
        }
      }
      function receive() {
        const now = weather.seconds();
        rows = entry ? weather.hours(entry, now) : [];
        if (!rows.some((r, i) => i && r.time === hour)) hour = null;
        row = manual ? config : (hour === null ? rows[0] : rows.find(r => r.time === hour));
        if (needsBuildings()) scheduleGeometry();
        if (!row) { overlay.clear(); render(); }
        else if (!map.isMoving()) overlay.paint(row);
      }
      function cancel() {
        if (!waiting) return;
        root.clearTimeout(waiting.timer);
        waiting.controller.abort();
        waiting = null;
      }
      function refresh(force = false) {
        if (ended || document.hidden || map.isMoving()) return;
        if (!visible()) {
          cancel(); entry = null; row = null;
          overlay.clear(); render(); return;
        }
        if (manual) { receive(); return; }
        const point = map.getCenter().wrap();
        if (!area || !weather.near(point, area)) {
          cancel(); failure = false; retryAt = 0;
          area = weather.region(point.lng, point.lat);
        }
        if (!area) return;
        cache ??= weather.store(storage);
        entry = cache.find(point);
        const now = weather.seconds();
        const fresh = entry && now - entry.saved < 900;
        if (waiting || !navigator.onLine || (!force && (fresh || now < retryAt))) {
          receive(); return;
        }
        const task = { controller: new AbortController() };
        waiting = task;
        task.timer = root.setTimeout(() => task.controller.abort(), 9500);
        receive();
        weather.request(area, task.controller.signal).then(result => {
          if (ended || waiting !== task) return;
          cache.save(result);
          retryAt = 0; failure = false;
        }).catch(() => {
          if (ended || waiting !== task) return;
          failure = true; retryAt = weather.seconds() + 60;
        }).finally(() => {
          root.clearTimeout(task.timer);
          if (ended || waiting !== task) return;
          waiting = null;
          if (map.isMoving() || !weather.near(map.getCenter().wrap(), area)) return;
          entry = cache.find(map.getCenter().wrap());
          ctx.reportWarning(failure ? (entry ? "Показываю сохранённый прогноз" : "Нет ответа от Open-Meteo") : null);
          receive();
        });
      }
      function onSource(event) {
        if (!needsBuildings() || (event && (event.sourceId !== "openmaptiles" || event.sourceDataType !== "content"))) return;
        if (event && !map.isSourceLoaded("openmaptiles")) return;
        overlay.invalidate();
        root.clearTimeout(dataTimer);
        dataTimer = root.setTimeout(() => {
          if (!ended && !map.isMoving() && needsBuildings()) overlay.paint(row);
        }, 260);
      }
      function followCamera() {
        // Only project the last probe during the gesture. Finding the street
        // and solving the next field happen once the camera has settled.
        if (!row) return;
        const valid = covered();
        chip.hidden = !valid;
        if (!valid) { marker.hidden = true; return; }
        orient(direction, screenAngle(map, map.getCenter(), (row.from + 180) % 360), 0);
        if (expanded && probe) { marker.hidden = false; positionProbe(); }
      }
      function online() { retryAt = 0; refresh(); }
      function pause() {
        const hidden = document.body.matches(".skate-active,.is-guiding,.is-picking-route,.is-point-picking");
        overlay.pause(map.getContainer().inert || hidden, hidden);
      }
      const observer = new MutationObserver(pause);
      observer.observe(document.body, { attributes: true, attributeFilter: ["class"] });
      observer.observe(map.getContainer(), { attributes: true, attributeFilter: ["inert"] });
      session = { render, refresh, needsBuildings, invalidate: () => onSource() };
      pause();
      ctx.onMove(() => refresh());
      root.addEventListener("online", online);
      root.addEventListener("offline", render);
      map.on("movestart", overlay.moving);
      map.on("move", followCamera);
      map.on("sourcedata", onSource);
      timer = root.setInterval(() => refresh(), 60000);
      function release() {
        if (ended) return;
        ended = true;
        cancel(); root.clearInterval(timer); root.clearTimeout(dataTimer);
        observer.disconnect(); overlay.destroy();
        map.off("movestart", overlay.moving); map.off("move", followCamera); map.off("sourcedata", onSource);
        root.removeEventListener("online", online); root.removeEventListener("offline", render);
        session = null;
        chip.hidden = true;
        if (document.hidden && expanded) { marker.hidden = true; }
        else back();
        scheduleGeometry();
      }
      ctx.signal.addEventListener("abort", release, { once: true });
      refresh();
      return release;
    }
    return Object.freeze({
      mount, sync, back,
      dispose() { back(); surface.remove(); },
      active: () => expanded,
      needsBuildings: () => session?.needsBuildings() || false,
      invalidate: () => session?.invalidate(),
      refresh: () => session?.refresh(),
      tap(event) { selection = event.lngLat; session?.render(); },
    });
  }
  root.SloiWind = Object.freeze({ install, describe });
})(window);
