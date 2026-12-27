package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;

/** Main-thread map state only. A search anchor can outlive a marker, never an alert. */
final class NativeWatchMarker {
    final VehicleWatchFeed.Request request;
    private double lon, lat;
    private JSONObject marker;
    private long observed = Long.MIN_VALUE;
    private long accepted;

    NativeWatchMarker(VehicleWatchFeed.Request request, LabTransit.Vehicle seed, long now) {
        this.request = request;
        lon = request.longitude();
        lat = request.latitude();
        if (sameVehicle(seed) && valid(seed.lon(), seed.lat())) {
            lon = seed.lon();
            lat = seed.lat();
            accept(seed, now);
        }
    }

    boolean matches(VehicleWatchFeed.Request other) {
        return other != null && request.vehicleId().equals(other.vehicleId())
            && request.routeId().equals(other.routeId()) && request.type().equals(other.type())
            && request.number().equalsIgnoreCase(other.number()) && request.name().equals(other.name())
            && request.longitude() == other.longitude() && request.latitude() == other.latitude();
    }

    private boolean sameVehicle(LabTransit.Vehicle v) {
        return v != null && request.vehicleId().equals(NativeGuidance.rawId(v))
            && request.type().equals(v.type()) && request.number().equalsIgnoreCase(v.number())
            && (request.routeId().isEmpty() || request.routeId().equals(v.routeId()));
    }

    private static boolean valid(double x, double y) {
        return Math.abs(x) <= 180 && Math.abs(y) <= 85;
    }

    boolean accept(LabTransit.Vehicle v, long now) {
        if (!sameVehicle(v) || v.observedAt() <= observed || v.observedAt() > now + 60_000L
                || v.receivedAt() <= now - 40_000L || v.receivedAt() > now + 60_000L) return false;
        var fix = new VehicleWatchFeed.Position(v.observedAt(), Math.max(0, v.receivedAt() - v.observedAt()),
            Double.NaN, true, v.lon(), v.lat(), v.fleet(), v.plate());
        return accept(fix.mapPosition(request.withNumbers(fix), Math.min(now, v.receivedAt())), now);
    }

    boolean accept(JSONObject fix, long now) {
        if (fix == null || !request.vehicleId().equals(fix.optString("vehicleId"))
                || !request.routeId().equals(fix.optString("routeId"))
                || !request.type().equals(fix.optString("type"))
                || !request.number().equalsIgnoreCase(fix.optString("number"))) return false;
        long time = fix.optLong("observedAt", Long.MIN_VALUE);
        if (time <= observed || time <= now - 60_000L || time > now + 60_000L || fix.optLong("expiresAt") <= now) return false;
        JSONArray point = fix.optJSONArray("coordinates");
        if (point == null || !valid(point.optDouble(0), point.optDouble(1))) return false;
        lon = point.optDouble(0);
        lat = point.optDouble(1);
        observed = time;
        accepted = now;
        marker = fix;
        return true;
    }

    JSONObject fresh(long now) {
        return marker != null && now >= accepted && now - accepted < 40_000L
            && observed > now - 60_000L && marker.optLong("expiresAt") > now ? marker : null;
    }

    boolean needsLookup(long now) { return fresh(now) == null || now - accepted >= 12_000L; }
    double longitude() { return lon; }
    double latitude() { return lat; }
}
