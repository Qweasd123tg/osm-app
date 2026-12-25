package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Locale;

/** The municipal feed's identity, clock and proximity rules, shared by the background poller. */
final class VehicleWatchFeed {
    static final int RADIUS_METRES = 300;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ROWS = 5000;
    private static final int PAGE_LIMIT = 1000;
    private static final long MAX_AGE_MS = 5 * 60_000L;
    private static final long ALERT_AGE_MS = 60_000L;
    private static final long MOSCOW_OFFSET_MS = 3 * 3_600_000L;
    private static final double WEST = 29.3, EAST = 31.4, SOUTH = 59.45, NORTH = 60.45;
    private static final String ENDPOINT = "https://transport.orgp.spb.ru/api/visary/geometry/vehicle";

    record Request(String vehicleId, String routeId, String type, String number, String name,
                   double longitude, double latitude) {
        static Request parse(JSONObject data) throws JSONException {
            if (data == null || data.toString().length() > 2048) throw new JSONException("Неверные данные наблюдения");
            String id = requiredText(data.opt("vehicleId"), 64);
            String route = text(data.opt("routeId"));
            if (!route.isEmpty() && !route.matches("[1-9]\\d{0,15}")) throw new JSONException("Неверный маршрут");
            String type = data.optString("type");
            if (!type.equals("bus") && !type.equals("tram") && !type.equals("trolley")) throw new JSONException("Неверный вид транспорта");
            String number = requiredText(data.opt("number"), 12);
            String name = requiredText(data.opt("name"), 120);
            JSONArray coordinates = data.getJSONArray("coordinates");
            double lon = coordinates.getDouble(0), lat = coordinates.getDouble(1);
            if (coordinates.length() != 2 || !(lon >= WEST && lon <= EAST && lat >= SOUTH && lat <= NORTH))
                throw new JSONException("Точка за пределами зоны транспорта Петербурга");
            return new Request(id, route, type, number, name, lon, lat);
        }

        JSONObject json() {
            try {
                return new JSONObject().put("vehicleId", vehicleId).put("routeId", routeId)
                    .put("type", type).put("number", number).put("name", name)
                    .put("coordinates", new JSONArray().put(longitude).put(latitude));
            } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
        }

        String title() {
            String label = switch (type) {
                case "tram" -> "Трамвай";
                case "trolley" -> "Троллейбус";
                default -> "Автобус";
            };
            return label + " " + number;
        }
    }

    record Position(long observedAt, long age, double distance, boolean matching) {
        boolean near(long previousObservation) {
            return matching && observedAt > previousObservation && age <= ALERT_AGE_MS && distance <= RADIUS_METRES;
        }
    }

    private record Box(double west, double south, double east, double north) {
        Box[] quarters() {
            double x = (west + east) / 2, y = (south + north) / 2;
            return new Box[] {new Box(west, south, x, y), new Box(x, south, east, y),
                new Box(west, y, x, north), new Box(x, y, east, north)};
        }

        String bbox() { return String.format(Locale.ROOT, "%.5f,%.5f,%.5f,%.5f", east, north, west, south); }
    }

    private record Page(JSONArray data, long referenceTime, int bytes) {}

    static Position poll(Request watch) throws IOException, JSONException {
        // A small target-centric area, independent of the map viewport. A margin
        // beyond the alert radius accounts for coordinate rounding.
        double dy = 350 / 111_195.0, dx = dy / Math.cos(Math.toRadians(watch.latitude));
        Box box = new Box(Math.max(WEST, watch.longitude - dx), Math.max(SOUTH, watch.latitude - dy),
            Math.min(EAST, watch.longitude + dx), Math.min(NORTH, watch.latitude + dy));
        long deadline = System.nanoTime() + 8_000_000_000L;
        Page page = fetch(watch.type, box, deadline, MAX_BYTES);
        Position newest = latest(watch, page.data, page.referenceTime);
        if (page.data.length() < PAGE_LIMIT) return newest;

        // A saturated response can exclude the selected machine. Refine the
        // entire tiny area before deciding and carry the newest matching fix.
        int remaining = MAX_BYTES - page.bytes;
        for (Box quarter : box.quarters()) {
            Page part = fetch(watch.type, quarter, deadline, remaining);
            if (part.data.length() >= PAGE_LIMIT) throw new IOException("Неполные данные транспорта");
            remaining -= part.bytes;
            newest = merge(newest, latest(watch, part.data, part.referenceTime));
        }
        return newest;
    }

    private static Page fetch(String type, Box box, long deadline, int byteLimit) throws IOException, JSONException {
        HttpURLConnection connection = (HttpURLConnection) new URL(ENDPOINT + "?transport=" + type + "&bbox=" + box.bbox()).openConnection();
        try {
            if (byteLimit <= 0) throw new IOException("Ответ транспорта превышает 2 МиБ");
            connection.setConnectTimeout(remainingMillis(deadline));
            connection.setReadTimeout(remainingMillis(deadline));
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) throw new IOException("Источник транспорта недоступен");
            if (connection.getContentLengthLong() > byteLimit) throw new IOException("Ответ транспорта превышает 2 МиБ");
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] buffer = new byte[8192];
                while (true) {
                    connection.setReadTimeout(remainingMillis(deadline));
                    int count = input.read(buffer);
                    if (count == -1) break;
                    if (count > byteLimit - output.size()) throw new IOException("Ответ транспорта превышает 2 МиБ");
                    output.write(buffer, 0, count);
                }
            }
            long receivedAt = System.currentTimeMillis();
            long serverDate = connection.getHeaderFieldDate("Date", 0);
            long referenceTime = Math.abs(serverDate - receivedAt) < 10 * 60_000L ? serverDate : receivedAt;
            JSONArray data = new JSONArray(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(output.toByteArray())).toString());
            if (data.length() > MAX_ROWS) throw new IOException("Несовместимый список транспорта");
            return new Page(data, referenceTime, output.size());
        } finally {
            connection.disconnect();
        }
    }

    private static int remainingMillis(long deadline) throws InterruptedIOException {
        long remaining = (deadline - System.nanoTime()) / 1_000_000L;
        if (Thread.currentThread().isInterrupted() || remaining <= 0) throw new InterruptedIOException("Опрос транспорта завершён");
        return (int) remaining;
    }

    static Position latest(Request watch, JSONArray data, long referenceTime) {
        int utc = 0, local = 0;
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.optJSONObject(i);
            if (row == null) continue;
            long time = timestamp(row.opt("DateTime"));
            if (time == Long.MIN_VALUE) continue;
            if (fresh(referenceTime - time)) utc++;
            else if (fresh(referenceTime - time + MOSCOW_OFFSET_MS)) local++;
        }
        long offset = local > utc ? MOSCOW_OFFSET_MS : 0;
        Position newest = null;
        for (int i = 0; i < data.length(); i++) {
            JSONObject row = data.optJSONObject(i);
            if (row == null || !watch.type.equals(row.optString("TransportType"))
                || !watch.vehicleId.equals(text(row.opt("VehicleId")))) continue;
            long time = timestamp(row.opt("DateTime"));
            if (time == Long.MIN_VALUE) continue;
            long observed = time - offset, age = referenceTime - observed;
            if (!fresh(age)) continue;
            JSONObject location = row.optJSONObject("Location");
            double lon = location == null ? Double.NaN : location.optDouble("Longitude");
            double lat = location == null ? Double.NaN : location.optDouble("Latitude");
            if (!(Math.abs(lon) <= 180 && Math.abs(lat) <= 85)) continue;
            boolean matches = (watch.routeId.isEmpty() || watch.routeId.equals(text(row.opt("RouteId"))))
                && watch.number.equalsIgnoreCase(text(row.opt("RouteShortName")));
            Position position = new Position(observed, age, metres(watch.longitude, watch.latitude, lon, lat), matches);
            newest = merge(newest, position);
        }
        return newest;
    }

    private static Position merge(Position a, Position b) {
        if (a == null) return b;
        if (b == null || a.observedAt > b.observedAt) return a;
        if (b.observedAt > a.observedAt) return b;
        // Conflicting equal timestamps cannot establish that a machine is near.
        return new Position(a.observedAt, Math.max(a.age, b.age), Math.max(a.distance, b.distance), a.matching && b.matching);
    }

    private static boolean fresh(long age) { return age >= -60_000L && age <= MAX_AGE_MS; }

    private static long timestamp(Object value) {
        if (!(value instanceof String string) || string.length() > 40) return Long.MIN_VALUE;
        try { return OffsetDateTime.parse(string).toInstant().toEpochMilli(); }
        catch (RuntimeException ignored) {
            try { return LocalDateTime.parse(string).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
            catch (RuntimeException invalid) { return Long.MIN_VALUE; }
        }
    }

    private static String text(Object value) {
        return value instanceof String || value instanceof Number ? value.toString().trim().replaceAll("[\\s\\p{Z}]+", " ") : "";
    }

    private static String requiredText(Object value, int max) throws JSONException {
        if (!(value instanceof String string) || string.matches("(?s).*[\\x00-\\x1f\\x7f].*"))
            throw new JSONException("Неверные данные наблюдения");
        String normalized = text(value);
        if (normalized.isEmpty() || normalized.length() > max) throw new JSONException("Неверные данные наблюдения");
        return normalized;
    }

    private static double metres(double lon1, double lat1, double lon2, double lat2) {
        double dLat = Math.toRadians(lat2 - lat1), dLon = Math.toRadians(lon2 - lon1);
        double h = Math.pow(Math.sin(dLat / 2), 2) + Math.cos(Math.toRadians(lat1))
            * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(dLon / 2), 2);
        return 12_742_000 * Math.asin(Math.sqrt(Math.min(1, h)));
    }
}
