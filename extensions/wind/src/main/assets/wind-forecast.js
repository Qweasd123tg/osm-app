(function (root) {
  "use strict";

  const key = "sloi-wind-forecast";
  const fields = "wind_speed_10m,wind_direction_10m,wind_gusts_10m";
  const seconds = () => Math.floor(Date.now() / 1000);
  const between = (value, min, max) => Number.isFinite(value) && value >= min && value <= max;
  const valid = row => row && Number.isSafeInteger(row.time) && between(row.speed, 0, 140) &&
    between(row.from, 0, 360) && (row.gust === null || between(row.gust, 0, 180));

  // Weather models resolve a district, not a doorway. Use a ~3 km cell and
  // a small overlap so a drag near a cell edge doesn't repeatedly hit the API.
  function region(lng, lat) {
    if (!Number.isFinite(lng) || !between(lat, -85.1, 85.1)) return null;
    const y = Math.round(lat * 40) / 40;
    const factor = Math.max(4, Math.round(40 * Math.cos(y * Math.PI / 180)));
    const x = Math.round(lng * factor) / factor;
    return { lng: ((Math.round(x * 1000) % 360000 + 540000) % 360000 - 180000) / 1000, lat: y };
  }
  function near(a, b) {
    const dx = ((a.lng - b.lng + 540) % 360 - 180) * Math.cos(b.lat * Math.PI / 180);
    return Math.hypot(dx, a.lat - b.lat) < 0.032;
  }
  function url(area) {
    return "https://api.open-meteo.com/v1/forecast?latitude=" + area.lat.toFixed(3)
      + "&longitude=" + area.lng.toFixed(3) + "&current=" + fields + "&hourly=" + fields
      + "&wind_speed_unit=ms&timeformat=unixtime&forecast_hours=25&timezone=auto";
  }

  function parse(data, area, now = seconds()) {
    function units(input) {
      return input?.time === "unixtime" && input.wind_speed_10m === "m/s" && input.wind_direction_10m === "°";
    }
    function reading(time, speed, from, gust) {
      const row = { time, speed, from: speed === 0 ? 0 : from, gust: between(gust, 0, 180) ? gust : null };
      return valid(row) ? row : null;
    }
    const c = data?.current, h = data?.hourly;
    const current = c && units(data.current_units) && reading(c.time, c.wind_speed_10m, c.wind_direction_10m,
      data.current_units.wind_gusts_10m === "m/s" ? c.wind_gusts_10m : null);
    if (!current || !between(current.time, now - 3600, now + 300)) throw new Error("Нет свежих данных о ветре");
    const hourly = [];
    if (units(data.hourly_units) && Array.isArray(h?.time)) {
      for (const [i, t] of h.time.slice(0, 25).entries()) {
        if (t < now - 3600 || t > now + 25 * 3600 || t <= (hourly.at(-1)?.time || 0)) continue;
        const row = reading(t, h.wind_speed_10m?.[i], h.wind_direction_10m?.[i],
          data.hourly_units.wind_gusts_10m === "m/s" ? h.wind_gusts_10m?.[i] : null);
        if (row) hourly.push(row);
      }
    }
    const offset = Number.isInteger(data.utc_offset_seconds) && between(data.utc_offset_seconds, -43200, 50400)
      ? data.utc_offset_seconds : 0;
    const timezone = typeof data.timezone === "string" ? data.timezone.slice(0, 64) : "";
    return { ...area, saved: now, current, hourly, offset, timezone };
  }

  // All times on the wire and in storage are UTC epoch seconds. Interval
  // boundaries, including midnight, are independent of the phone's time zone.
  function at(entry, now = seconds()) {
    if (!entry || now < entry.saved - 300 || now >= entry.saved + 86400) return null;
    if (between(now - entry.current.time, -300, 899)) return entry.current;
    return entry.hourly.find(row => between(now - row.time, 0, 3599)) || null;
  }
  function hours(entry, now = seconds()) {
    const current = at(entry, now);
    return current ? [current, ...entry.hourly.filter(row => row.time > Math.max(now, current.time))] : [];
  }
  const formats = new WeakMap();
  function clock(entry, time) {
    if (entry.timezone) {
      try {
        if (!formats.has(entry)) formats.set(entry, new Intl.DateTimeFormat("ru-RU", {
          timeZone: entry.timezone, hour: "2-digit", minute: "2-digit", hourCycle: "h23",
        }));
        return formats.get(entry).format(time * 1000);
      } catch (_) { /* Fall back to the forecast offset on older WebViews. */ }
    }
    return new Date((time + entry.offset) * 1000).toISOString().slice(11, 16);
  }
  function store(storage) {
    let entries = [];
    function persist() {
      try { storage?.setItem(key, JSON.stringify({ version: 1, entries })); }
      catch (_) { /* A full disk must not prevent the current forecast from working. */ }
    }
    function prune(now) {
      const kept = entries.filter(item => item.saved + 86400 > now && item.saved <= now + 300);
      if (kept.length !== entries.length) { entries = kept; persist(); }
    }
    try {
      const text = storage?.getItem(key);
      const data = text && text.length <= 32768 && JSON.parse(text);
      if (data?.version === 1 && Array.isArray(data.entries)) entries = data.entries.slice(0, 6).filter(entry =>
        entry && between(entry.lat, -85.1, 85.1) && between(entry.lng, -180, 180) &&
        Number.isSafeInteger(entry.saved) && valid(entry.current) && between(entry.offset, -43200, 50400) &&
        Array.isArray(entry.hourly) && entry.hourly.length <= 25 && entry.hourly.every(valid));
      prune(seconds());
    } catch (_) { /* A weather cache can always be refetched. */ }
    return {
      find(point, now = seconds()) {
        prune(now);
        return entries.find(item => near(point, item) && at(item, now)) || null;
      },
      save(item) {
        entries = [item, ...entries.filter(old => !near(old, item) && old.saved + 86400 > seconds())].slice(0, 6);
        persist();
      },
    };
  }
  async function request(area, signal) {
    const response = await root.fetch(url(area), {
      mode: "cors", credentials: "omit", cache: "no-store", referrerPolicy: "no-referrer", signal,
    });
    if (!response.ok) throw new Error("Нет ответа от Open-Meteo");
    return parse(await response.json(), area);
  }

  root.SloiWindForecast = Object.freeze({ seconds, region, near, url, parse, request, at, hours, clock, store });
})(typeof window !== "undefined" ? window : globalThis);
