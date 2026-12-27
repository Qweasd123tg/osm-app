package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** Same forecast cache wire format and validity windows as the bundled extension. */
final class NativeOutdoorWeather {
    record Area(double lng, double lat) {}
    static final String FIELDS = "wind_speed_10m,wind_direction_10m,wind_gusts_10m";

    static Area region(double lng, double lat) {
        if (!Double.isFinite(lng) || !Double.isFinite(lat) || Math.abs(lat) > 85.1) return null;
        double y = Math.round(lat * 40) / 40.0;
        long factor = Math.max(4, Math.round(40 * Math.cos(Math.toRadians(y))));
        double x = Math.round((double) Math.round(lng * factor) / factor * 1000) / 1000.0;
        x -= 360 * Math.floor((x + 180) / 360);
        return new Area(x, y);
    }

    static boolean near(Area a, Area b) {
        double dx = a.lng - b.lng;
        dx -= 360 * Math.floor((dx + 180) / 360);
        return Math.hypot(dx * Math.cos(Math.toRadians(b.lat)), a.lat - b.lat) < .032;
    }

    static String url(Area area) {
        return String.format(Locale.US,
            "https://api.open-meteo.com/v1/forecast?latitude=%.3f&longitude=%.3f&current=%s&hourly=%s"
                + "&wind_speed_unit=ms&timeformat=unixtime&forecast_hours=25&timezone=auto",
            area.lat, area.lng, FIELDS, FIELDS);
    }

    private static boolean units(JSONObject data) {
        return data != null && "unixtime".equals(data.optString("time"))
            && "m/s".equals(data.optString("wind_speed_10m")) && "°".equals(data.optString("wind_direction_10m"));
    }

    static JSONObject parse(JSONObject data, Area area, long now) throws JSONException {
        JSONObject c = data.optJSONObject("current"), cu = data.optJSONObject("current_units");
        JSONObject current = c != null && units(cu)
            ? reading(c.opt("time"), c.opt("wind_speed_10m"), c.opt("wind_direction_10m"),
                "m/s".equals(cu.optString("wind_gusts_10m")) ? c.opt("wind_gusts_10m") : null) : null;
        if (current == null || !between(current.optLong("time"), now - 3600, now + 300))
            throw new JSONException("Нет свежих данных о ветре");
        JSONArray hourly = new JSONArray();
        JSONObject h = data.optJSONObject("hourly"), hu = data.optJSONObject("hourly_units");
        if (h != null && units(hu)) {
            JSONArray times = h.optJSONArray("time");
            JSONArray speeds = h.optJSONArray("wind_speed_10m"), directions = h.optJSONArray("wind_direction_10m");
            JSONArray gusts = h.optJSONArray("wind_gusts_10m");
            long previous = 0;
            if (times != null && speeds != null && directions != null) {
                for (int i = 0; i < Math.min(25, times.length()); i++) {
                    long time = times.optLong(i, -1);
                    if (time <= previous || !between(time, now - 3600, now + 25 * 3600)) continue;
                    JSONObject row = reading(times.opt(i), speeds.opt(i), directions.opt(i),
                        gusts != null && "m/s".equals(hu.optString("wind_gusts_10m")) ? gusts.opt(i) : null);
                    if (row != null) {
                        hourly.put(row);
                        previous = time;
                    }
                }
            }
        }
        int offset = data.optInt("utc_offset_seconds", 0);
        if (!between(offset, -43200, 50400)) offset = 0;
        String zone = data.optString("timezone", "");
        if (zone.length() > 64) zone = zone.substring(0, 64);
        return new JSONObject().put("lat", area.lat).put("lng", area.lng).put("saved", now)
            .put("offset", offset).put("timezone", zone).put("current", current).put("hourly", hourly);
    }

    private static JSONObject reading(Object time, Object speed, Object from, Object gust) throws JSONException {
        if (!(time instanceof Number t) || !(speed instanceof Number s) || !(from instanceof Number f)
                || t.doubleValue() != t.longValue() || t.longValue() < 0 || !between(s.doubleValue(), 0, 140)
                || !between(f.doubleValue(), 0, 360)) return null;
        return new JSONObject().put("time", t.longValue()).put("speed", s.doubleValue())
            .put("from", s.doubleValue() == 0 ? 0 : f.doubleValue())
            .put("gust", gust instanceof Number g && between(g.doubleValue(), 0, 180) ? g.doubleValue() : JSONObject.NULL);
    }

    static boolean validAge(JSONObject entry, long now) {
        return entry != null && now >= entry.optLong("saved") - 300 && now < entry.optLong("saved") + 86400;
    }

    static JSONObject at(JSONObject entry, long now) {
        if (!validAge(entry, now)) return null;
        JSONObject current = entry.optJSONObject("current");
        if (current != null && between(now - current.optLong("time"), -300, 899)) return current;
        JSONArray hourly = entry.optJSONArray("hourly");
        JSONObject latest = null;
        if (hourly != null) for (int i = 0; i < hourly.length(); i++) {
            JSONObject row = hourly.optJSONObject(i);
            if (row != null && between(now - row.optLong("time"), 0, 3599)
                    && (latest == null || row.optLong("time") > latest.optLong("time"))) latest = row;
        }
        return latest;
    }

    static JSONObject find(String cache, Area area, long now) {
        if (cache == null || area == null) return null;
        try {
            JSONArray entries = new JSONObject(cache).getJSONArray("entries");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                if (near(new Area(entry.getDouble("lng"), entry.getDouble("lat")), area) && at(entry, now) != null)
                    return entry;
            }
        } catch (JSONException ignored) { }
        return null;
    }

    static String append(String cache, JSONObject entry, long now) throws JSONException {
        JSONArray result = new JSONArray().put(entry);
        if (cache != null) {
            JSONArray old = new JSONObject(cache).getJSONArray("entries");
            Area area = new Area(entry.getDouble("lng"), entry.getDouble("lat"));
            for (int i = 0; i < old.length() && result.length() < 6; i++) {
                JSONObject item = old.getJSONObject(i);
                if (validAge(item, now) && !near(area, new Area(item.getDouble("lng"), item.getDouble("lat"))))
                    result.put(item);
            }
        }
        return new JSONObject().put("version", 1).put("entries", result).toString();
    }

    private static boolean between(double n, double low, double high) {
        return Double.isFinite(n) && n >= low && n <= high;
    }
}
