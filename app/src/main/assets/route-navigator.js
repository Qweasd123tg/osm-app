(function (root) {
  "use strict";

  // The navigator owns a watch only while a selected journey is visible.
  // It does not replace the user's saved pin or start another routing request.
  function install({ map, panel, header, form, attribution, node, icon, iconButton, legIcon, legColor,
    distance, duration, clock, buildLegList, clearStop, mapArea, onFit, onBack, onFinish, onReplan }) {
    let session = null, watch = null, generation = 0, marker = null, scheduleTimer = null;
    const guide = node("div", "route-guide");
    guide.hidden = true;
    const turn = node("button", "guide-cue"); turn.type = "button";
    const symbol = node("span", "guide-symbol");
    const copy = node("span", "guide-copy");
    const title = node("strong", "guide-title"); title.setAttribute("aria-live", "polite");
    const detail = node("span", "guide-detail"), boarding = node("span", "guide-boarding");
    boarding.hidden = true;
    copy.append(title, detail, boarding);
    turn.append(symbol, copy, icon("expand"));
    const list = node("div", "guide-stops"); list.id = "guide-stops"; list.hidden = true;
    const runs = node("div", "guide-runs"); runs.setAttribute("role", "group");
    runs.setAttribute("aria-label", "Рейсы на этом пути");
    const progress = node("progress", "guide-progress"); progress.max = 1; progress.value = 0;
    progress.setAttribute("aria-label", "Пройденная часть пути");
    const tools = node("div", "guide-tools");
    const back = iconButton("guide-back", "back", "К вариантам маршрута");
    const full = iconButton("guide-fit", "fit", "Показать весь маршрут");
    const locate = iconButton("guide-follow", "locate", "Следовать за мной");
    const close = iconButton("guide-stop", "close", "Завершить навигацию");
    const metrics = node("div", "guide-metrics");
    const left = node("strong", "guide-left"), total = node("span", "guide-total");
    metrics.append(left, total); tools.append(back, metrics, full, locate, close);
    const notice = node("div", "guide-notice");
    const hint = node("span"); hint.setAttribute("role", "status");
    const recovery = node("button", "guide-recovery"); recovery.type = "button";
    notice.append(hint, recovery); notice.hidden = true;
    guide.append(turn, runs, list, notice, progress, tools);
    panel.insertBefore(guide, attribution);

    const reduced = () => root.matchMedia("(prefers-reduced-motion: reduce)").matches;
    function resize() {
      if (!session) return;
      const inset = (Math.max(0, root.innerHeight - panel.offsetTop) + 12) + "px";
      if (inset !== document.body.style.getPropertyValue("--guide-inset")) {
        document.body.style.setProperty("--guide-inset", inset);
      }
      if (session.follow && session.state?.state === "on-route" && session.centered) {
        showPosition(session.state);
      }
    }
    const observer = new ResizeObserver(resize);
    function setFollowing(value) {
      if (!session) return;
      session.follow = value;
      if (locate.getAttribute("aria-pressed") !== String(value)) locate.setAttribute("aria-pressed", String(value));
    }
    function untether() { setFollowing(false); }
    function setMessage(text = "", action = "", label = "") {
      setText(hint, text);
      if (notice.hidden !== !text) notice.hidden = !text;
      if (recovery.hidden !== !action) recovery.hidden = !action;
      if (recovery.dataset.action !== action) recovery.dataset.action = action;
      setText(recovery, label);
    }

    function cue(state, timing) {
      const { route, destination, tracker } = session;
      const index = state?.legIndex ?? 0;
      const leg = route.legs[index];
      const meters = state?.legRemaining ?? leg.distance;
      if (state?.state === "arrived") {
        return { kind: "check", primary: route.endGap >= 10 ? "Конец пути" : "Вы на месте",
          secondary: route.endGap >= 10 ? distance(route.endGap) + " до цели" : destination };
      }
      const label = stop => root.SloiStopRoutes.displayName(stop.name);
      if (leg.mode === "transit") {
        if (state?.atPlatform || !state) {
          const primary = leg.label + (leg.stops.length ? " · " + label(leg.stops[0]) : "");
          if (!Number.isFinite(leg.boardingTime)) {
            return { kind: legIcon(leg), primary, secondary: "Посадка на остановке" };
          }
          const when = clock.format(leg.boardingTime);
          const interval = leg.headwaySeconds
            ? " · интервал ≈ " + Math.max(1, Math.round(leg.headwaySeconds / 60)) + " мин" : "";
          const secondary = timing.nextBoarding?.status === "check" ? "По расписанию в " + when + interval
            : "Посадка по расписанию в " + when + interval;
          return { kind: legIcon(leg), primary, secondary };
        }
        const stop = leg.stops[state?.nextStopIndex ?? 1];
        const last = leg.stops.at(-1);
        const gap = Number.isFinite(state?.nextStopMeters) ? distance(state.nextStopMeters) : "";
        const secondary = stop && stop !== last ? "Далее · " + label(stop) + (gap ? " · " + gap : "")
          : stop && !gap ? "Выход на следующей остановке" : (gap || distance(meters)) + " до выхода";
        return { kind: legIcon(leg), primary: leg.label + (last ? " → " + label(last) : ""), secondary };
      }
      if (route.mode === "transit") {
        let next = null, remainingWalk = meters;
        for (let i = index + 1; i < route.legs.length; i++) {
          const item = route.legs[i];
          if (item.mode === "transit") { next = item; break; }
          remainingWalk += item.distance;
        }
        const toward = next?.stops?.length ? label(next.stops[0]) : next ? next.label : destination;
        return { kind: "walk", primary: "Пешком → " + toward,
          secondary: distance(remainingWalk) + (next ? " · " + next.label : " до цели")
            + (Number.isFinite(next?.boardingTime) ? " в " + clock.format(next.boardingTime) : "") };
      }
      const instruction = session.nextCue((state?.progress || 0) * tracker.total);
      if (instruction && instruction.icon !== "arrive") {
        return { kind: instruction.icon, primary: instruction.text,
          secondary: instruction.distance < 8 ? "Сейчас" : "Через " + distance(instruction.distance) };
      }
      return { kind: legIcon(leg), primary: destination,
        secondary: route.drawbridge ? "Уточните время разводки моста" : leg.label + " · " + distance(meters) };
    }

    const setText = (element, text) => { if (element.textContent !== text) element.textContent = text; };
    const waitLabel = seconds => seconds === 0 ? "без ожидания" : "ждать " + (seconds < 60 ? "< 1 мин" : duration(seconds));

    function updateCurrentWait(next) {
      if (list.hidden) return;
      const step = next ? list.firstElementChild?.children[next.legIndex] : null;
      const old = session.liveWait;
      if (!old || old.step !== step) {
        if (old?.element?.isConnected) setText(old.element, old.planned);
        const element = step?.querySelector(".routing-boarding-summary .routing-step-wait");
        // Only the live wait text changes once a step has been built.
        // The active row remains the same until the next boarding changes.
        session.liveWait = { step, element, planned: element?.textContent };
      }
      const waitRow = session.liveWait.element;
      if (!waitRow || !Number.isFinite(next.boardingTime)) return;
      const prefix = session.liveWait.planned.startsWith(" · ") ? " · " : "";
      const label = next.status === "check" ? "проверьте отправление"
        : next.status === "uncertain" ? "ожидание уточняется" : Number.isFinite(next.waitSeconds) ? waitLabel(next.waitSeconds) : null;
      setText(waitRow, label === null ? session.liveWait.planned : prefix + label);
    }

    function boardingHint(state, next) {
      if (!next || state?.state === "arrived") return { text: "" };
      const index = state?.legIndex ?? 0;
      const leg = session.route.legs[index];
      const platform = leg.mode === "transit" && next.legIndex === index;
      if (!platform && leg.mode !== "walk") return { text: "" };
      if (next.status === "uncertain") return { text: "Время подхода уточняется" };
      const walk = !platform && next.walkSeconds > 0 ? "До остановки ≈ " + duration(next.walkSeconds) + " · " : "";
      if (next.status === "check") {
        return { text: walk + (platform ? "Проверьте отправление" : "Посадка под вопросом · проверьте расписание"), attention: true };
      }
      const wait = next.waitSeconds;
      if (Number.isFinite(wait)) {
        const prefix = platform ? "Ждать " : "ждать после подхода ";
        return { text: walk + (wait === 0 ? "по плану без ожидания" : prefix + (wait < 60 ? "< 1 мин" : "≈ " + duration(wait))) };
      }
      if (Number.isFinite(next.plannedWait)) {
        return { text: walk + (next.plannedWait > 0 ? "по плану ждать " + duration(next.plannedWait) : "по плану без ожидания") };
      }
      return { text: walk + "ожидание неизвестно" };
    }

    // The clock only updates text. GPS projections, the map marker and
    // camera updates stay in the location-fix handler.
    function renderTiming(timing) {
      if (!session) return;
      const { state, route } = session, done = state?.state === "arrived";
      if (!timing) {
        const now = Date.now();
        // A long pause without an accurate walking fix cannot establish how
        // much of the approach was covered. At the last known platform the
        // schedule remains useful even when the phone is stationary.
        const stale = state && !state.atPlatform && (session.timingUncertain || now - session.fixAt > 45000);
        timing = session.tracker.estimate(stale ? { ...state, state: "uncertain" } : state, now);
      }
      const { kind, primary, secondary } = cue(state, timing);
      if (symbol.dataset.kind !== kind) {
        symbol.replaceChildren(icon(kind)); symbol.dataset.kind = kind;
      }
      setText(title, primary);
      setText(detail, secondary);
      const next = boardingHint(state, timing.nextBoarding);
      updateCurrentWait(timing.nextBoarding);
      setText(boarding, next.text);
      if (boarding.hidden !== !next.text) boarding.hidden = !next.text;
      const status = next.attention ? "attention" : "";
      if (boarding.dataset.status !== status) boarding.dataset.status = status;
      setText(left, done ? "Готово" : timing.remainingSeconds === null ? "Время уточняется"
        : "≈ " + duration(timing.remainingSeconds));
      const arrival = Number.isFinite(timing.arrivalTime) ? " · к " + clock.format(timing.arrivalTime)
        : Number.isFinite(route.arrivalTime) ? " · по плану к " + clock.format(route.arrivalTime)
        : route.mode === "transit" && route.local ? " · без учёта ожидания" : "";
      setText(total, done ? "" : distance(state?.remaining ?? route.distance) + arrival);
    }

    function render(timing) {
      renderTiming(timing);
      const { state, route } = session;
      const index = state?.legIndex ?? 0;
      const color = legColor(route.legs[index]);
      if (guide.style.getPropertyValue("--guide-color") !== color) guide.style.setProperty("--guide-color", color);
      const value = state?.progress ?? 0;
      if (progress.value !== value) progress.value = value;
      const status = state?.state || "waiting";
      if (guide.dataset.status !== status) guide.dataset.status = status;
      const row = list.firstElementChild?.children[index];
      if (session.currentStep !== row) {
        session.currentStep?.classList.remove("is-current");
        row?.classList.add("is-current");
        session.currentStep = row;
      }
    }

    function stopClock() {
      if (scheduleTimer !== null) root.clearInterval(scheduleTimer);
      scheduleTimer = null;
    }
    function startClock(next) {
      stopClock();
      if (!session || session.finished || document.hidden) return;
      if (next === undefined) next = session.tracker.estimate(session.state).nextBoarding;
      if (!Number.isFinite(next?.boardingTime)) return;
      scheduleTimer = root.setInterval(renderTiming, 5000);
    }

    function showPosition(state, focus = false) {
      if (!marker) {
        const element = node("div", "guide-position");
        element.setAttribute("aria-label", "Текущее местоположение");
        marker = new root.maplibregl.Marker({ element, anchor: "center" }).setLngLat(state.position).addTo(map);
        session.markerPosition = state.position;
      } else if (session.markerPosition[0] !== state.position[0] || session.markerPosition[1] !== state.position[1]) {
        marker.setLngLat(state.position);
        session.markerPosition = state.position;
      }
      if (!focus && (!session.follow || state.state === "off-route")) return;
      const canvas = root.SloiMapCamera.syncCanvas(map);
      const area = mapArea(canvas);
      if (!area) return;
      const centerX = (area.left + area.right) / 2, centerY = (area.top + area.bottom) / 2;
      const point = map.project(state.position);
      if (!focus && session.centered && Math.hypot(point.x - centerX, point.y - centerY) < 14) return;
      const leg = session.route.legs[state.legIndex];
      const zoom = leg.mode === "walk" ? 16.8 : leg.mode === "bicycle" ? 16.2 : 15.3;
      // A second location fix or a panel resize may arrive mid-animation.
      // Keep the requested zoom, not the intermediate frame under the pin.
      if (!session.centered || focus) session.targetZoom = Math.max(map.getZoom(), zoom);
      map.easeTo({ center: state.position, offset: [centerX - canvas.clientWidth / 2, centerY - canvas.clientHeight / 2],
        zoom: session.targetZoom,
        duration: reduced() ? 0 : session.centered ? 360 : 520 }, { sloiGuidance: true });
      session.centered = true;
    }

    function stopWatch() {
      ++generation;
      if (watch != null) root.navigator.geolocation?.clearWatch?.(watch);
      watch = null;
    }
    function startWatch() {
      stopWatch();
      if (!session || session.finished || document.hidden) return;
      const token = generation;
      const current = () => !!session && generation === token && !document.hidden;
      const geo = root.navigator.geolocation;
      if (typeof geo?.watchPosition !== "function") {
        setFollowing(false); setMessage("Геолокация недоступна"); return;
      }
      setMessage("Определяю местоположение…");
      try {
        const id = geo.watchPosition(fix => {
          if (!current() || !fix?.coords) return;
          const now = Date.now();
          if (Number.isFinite(fix.timestamp) && now - fix.timestamp > 30000) return;
          const result = session.tracker.update(fix.coords, now);
          if (result.state === "uncertain") {
            session.timingUncertain = true; renderTiming(); setMessage("Низкая точность GPS"); return;
          }
          session.state = result;
          session.fixAt = Number.isFinite(fix.timestamp) ? Math.min(fix.timestamp, now) : now;
          session.timingUncertain = false;
          render(result); showPosition(result);
          if (!result.nextBoarding || result.nextBoarding.boardingTime === null) stopClock();
          else if (scheduleTimer === null) startClock(result.nextBoarding);
          if (result.state === "off-route") {
            setMessage("Вы вне маршрута", "replan", "От меня");
          } else if (result.state === "arrived") {
            session.finished = true; setMessage(); stopWatch(); stopClock(); setFollowing(false);
          } else setMessage();
        }, error => {
          if (!current()) return;
          session.timingUncertain = true; renderTiming();
          if (error.code === 1) {
            stopWatch(); setFollowing(false);
            const settings = !!root.AndroidHost?.openAppSettings;
            setMessage("Нет доступа к геопозиции", settings ? "settings" : "retry", settings ? "Настройки" : "Повторить");
          } else {
            let disabled = false;
            try { disabled = JSON.parse(root.AndroidHost?.getLocationState?.() || "{}").enabled === false; } catch (_) {}
            if (disabled && root.AndroidHost?.openLocationSettings) setMessage("Геолокация выключена", "gps", "Включить");
            else setMessage("Нет сигнала GPS", "retry", "Повторить");
          }
        }, { enableHighAccuracy: true, maximumAge: 4000, timeout: 18000 });
        if (current()) watch = id; else geo.clearWatch?.(id);
      } catch (_) { setFollowing(false); setMessage("Геолокация недоступна", "retry", "Повторить"); }
    }

    function collapse() {
      list.hidden = true; turn.setAttribute("aria-expanded", "false"); clearStop();
    }
    function showRun(route, tracker) {
      const current = session;
      current.route = route; current.tracker = tracker; current.state = null; current.finished = false;
      current.nextCue = route.mode === "transit" ? null : root.SloiRoadCues.createLookup(route.cues);
      current.fixAt = 0; current.timingUncertain = false;
      current.liveWait = null; current.currentStep = null;
      current.centered = false;
      marker?.remove(); marker = null;
      list.replaceChildren(); collapse();
      const transit = route.mode === "transit";
      turn.disabled = !transit;
      if (transit) {
        turn.setAttribute("aria-controls", list.id);
        turn.setAttribute("aria-label", "Участки и остановки маршрута");
      } else {
        turn.removeAttribute("aria-controls"); turn.removeAttribute("aria-expanded"); turn.removeAttribute("aria-label");
      }
      for (const [index, button] of [...runs.children].entries()) {
        button.setAttribute("aria-pressed", String(current.routes[index] === route));
      }
      render(); resize(); startWatch(); startClock();
    }
    function start(routes, route, destination, select) {
      const tracker = root.SloiRouteProgress.create(route);
      session = { routes, destination };
      setFollowing(true);
      guide.hidden = false; header.hidden = true; form.hidden = true;
      panel.classList.add("is-guiding"); panel.setAttribute("aria-label", "Навигация");
      panel.removeAttribute("aria-labelledby");
      document.body.classList.add("is-guiding");
      runs.replaceChildren(); runs.hidden = routes.length < 2;
      // Equivalent local runs often share the estimate already shown in
      // the footer. Keep room for their numbers and retain real departures.
      const estimate = duration(route.duration);
      const sharedEstimate = routes.every(item => item.local && duration(item.duration) === estimate);
      if (!runs.hidden) for (const alternative of routes) {
        const rides = alternative.legs.filter(leg => leg.mode === "transit");
        const button = node("button", "guide-run"); button.type = "button";
        const numbers = rides.map(leg => leg.routeNumber || leg.label).join(" → ");
        const departure = rides[0].boardingTime ?? alternative.departureTime;
        const times = Number.isFinite(departure) ? clock.format(departure) : duration(alternative.duration);
        button.append(icon(legIcon(rides[0])), node("strong", "", numbers));
        if (!sharedEstimate) button.append(node("span", "", times));
        button.setAttribute("aria-label", rides.map(leg => leg.label).join(" → ") + ", "
          + (Number.isFinite(departure) ? "Посадка в " : "") + times);
        button.addEventListener("click", () => {
          if (!session || session.route === alternative) return;
          const next = root.SloiRouteProgress.create(alternative);
          stopWatch(); select(alternative); showRun(alternative, next);
          button.scrollIntoView({ block: "nearest", inline: "nearest" });
        });
        runs.append(button);
      }
      observer.observe(panel);
      showRun(route, tracker);
      back.focus({ preventScroll: true });
      runs.querySelector('[aria-pressed="true"]')?.scrollIntoView({ block: "nearest", inline: "nearest" });
    }

    function stop() {
      if (!session) return;
      session = null; stopWatch(); stopClock(); observer.disconnect();
      marker?.remove(); marker = null; clearStop();
      document.body.classList.remove("is-guiding"); document.body.style.removeProperty("--guide-inset");
      panel.classList.remove("is-guiding"); panel.removeAttribute("aria-label");
      panel.setAttribute("aria-labelledby", "routing-title");
      guide.hidden = true; header.hidden = false; form.hidden = false;
      list.replaceChildren(); runs.replaceChildren();
    }
    function showAll() { untether(); collapse(); resize(); onFit(); }
    function goBack() { if (!list.hidden) collapse(); else onBack(); }
    function suspend() { stopWatch(); stopClock(); }
    function visibility() {
      if (!session) return;
      if (document.hidden) suspend();
      else { renderTiming(); startWatch(); startClock(); }
    }
    turn.addEventListener("click", () => {
      if (!session || turn.disabled) return;
      if (!list.hidden) { collapse(); return; }
      if (!list.childElementCount) list.append(buildLegList(session.route));
      list.hidden = false; turn.setAttribute("aria-expanded", "true");
      render();
    });
    recovery.addEventListener("click", () => {
      if (!session) return;
      switch (recovery.dataset.action) {
        case "settings": root.AndroidHost?.openAppSettings?.(); break;
        case "gps": root.AndroidHost?.openLocationSettings?.(); break;
        case "replan": onReplan(session.state.position); break;
        default: startWatch();
      }
    });
    locate.addEventListener("click", () => {
      if (!session) return;
      clearStop(); collapse(); setFollowing(true);
      if (session.state) showPosition(session.state, true);
      if (watch == null && !session.finished) startWatch();
    });
    back.addEventListener("click", onBack);
    full.addEventListener("click", showAll);
    close.addEventListener("click", onFinish);
    document.addEventListener("visibilitychange", visibility);
    root.addEventListener("pagehide", suspend);
    return { start, stop, isActive: () => !!session, back: goBack, untether,
      dispose() {
        stop(); observer.disconnect(); document.removeEventListener("visibilitychange", visibility);
        root.removeEventListener("pagehide", suspend); guide.remove();
      } };
  }
  root.SloiRouteNavigator = Object.freeze({ install });
})(window);
