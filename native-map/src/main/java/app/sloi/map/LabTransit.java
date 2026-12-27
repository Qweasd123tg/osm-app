package app.sloi.map;

import okhttp3.CacheControl;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Municipal vehicle positions and route shapes, with the same endpoints and freshness rules as the web client. */
final class LabTransit {
    record Vehicle(String id, String routeId, String type, String number, String fleet, String plate,
                   double lon, double lat, double bearing, long observedAt,
                   long receivedAt, boolean confirmed, int direction) {
        Vehicle(String id,String routeId,String type,String number,String fleet,String plate,
                double lon,double lat,double bearing,long observedAt) {
            this(id,routeId,type,number,fleet,plate,lon,lat,bearing,observedAt,observedAt,true,0);
        }
    }
    record Stop(String name, double lon, double lat, String id) {
        Stop(String name, double lon, double lat) { this(name, lon, lat, ""); }
        String displayName() { return LabTransit.displayName(name); }
    }

    static String numberCaption(String name) {
        for(String mode:List.of("Автобус ","Троллейбус ","Трамвай ")){
            if(name.startsWith(mode) && name.length()>mode.length())return name.substring(mode.length()).trim();
        }
        return name;
    }

    // Match stop-routes.js without changing the raw name used for stop lookups.
    static String displayName(String raw) {
        String text = raw == null ? "" : raw.trim().replaceAll("\\s+"," ");
        text = text.replaceFirst("(?iu)^конечная станция\\s+[\"«]?(.+?)[\"»]?(\\s*\\(.*\\))?$", "$1$2");
        if (!text.matches(".*[а-яё].*")) {
            java.util.regex.Matcher words = java.util.regex.Pattern.compile("[А-ЯЁ]+").matcher(text);
            StringBuffer out = new StringBuffer();
            while (words.find()) {
                String word = words.group();
                boolean dot = words.end() < text.length() && text.charAt(words.end()) == '.';
                boolean shortName = dot && word.matches("УЛ|ПР|ПЛ|ПЕР|НАБ|Ш|ПРОСП|СТ|Д|КОРП|ПОС|ИМ");
                if ("ЦПКИО".equals(word)) word = "ЦПКиО";
                else if (words.start()>0 && (shortName || word.matches("И|НА|У|К|ПО|ДО|НЕТ|ВЫСАДКА|ПОСАДКА|ВЫСАДКИ|ПОСАДКИ|УГОЛ|УЛИЦА|ПЛОЩАДЬ|ПРОСПЕКТ|СТАНЦИЯ|МЕТРО")))
                    word = word.toLowerCase(java.util.Locale.ROOT);
                else if (shortName || (dot && word.matches("АЛ|БОЛ")) || word.length() >= 4)
                    word = word.substring(0,1) + word.substring(1).toLowerCase(java.util.Locale.ROOT);
                words.appendReplacement(out,word);
            }
            text = words.appendTail(out).toString();
        }
        return text.replaceFirst("(?iu)^(?:ст\\.|станция)\\s+метро\\s+[\"«]([^\"»]+)[\"»]?", "Метро «$1»")
            .replaceAll("\"([^\"]+)(?:\"|$)", "«$1»");
    }
    record Direction(int id, String terminal, String geoJson, List<Stop> stops) {}
    record Line(String name, String geoJson, List<Stop> stops, List<Direction> directions, String type, String number, boolean circular) {
        Line(String name,String geoJson,List<Stop> stops,List<Direction> directions) {
            this(name,geoJson,stops,directions,"bus","",false);
        }
        Line(String name,String geoJson,List<Stop> stops) {
            this(name,geoJson,stops,Collections.emptyList());
        }
    }

    private static final String ORIGIN = "https://transport.orgp.spb.ru";
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final int MAX_ROWS = 5000, PAGE_LIMIT = 1000;
    private static final long MAX_AGE_MS = 5 * 60_000L, MOSCOW_OFFSET_MS = 3 * 3_600_000L;
    private static final long ROUTE_TTL_MS = 5 * 60_000L;
    private static final double WEST = 29.3, EAST = 31.4, SOUTH = 59.45, NORTH = 60.45;
    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\p{Z}]+");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1f\\x7f]");
    private static final Pattern ROUTE_ID = Pattern.compile("[1-9]\\d{0,15}");

    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .connectTimeout(8, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .build();

    private final Object lock = new Object();
    private Call active;
    private long generation;
    // Only the owning worker accesses this small cache.
    private final Map<String, CachedLine> lines = new LinkedHashMap<>(4, .75f, true);

    record Bounds(double west, double south, double east, double north) {
        static Bounds coverage(double west, double south, double east, double north) {
            if (!Double.isFinite(west) || !Double.isFinite(east) || !Double.isFinite(south)
                    || !Double.isFinite(north) || west >= east || south >= north) return null;
            south = Math.max(SOUTH, south);
            north = Math.min(NORTH, north);
            if (south >= north) return null;
            if (east - west >= 360) return new Bounds(WEST, south, EAST, north);
            double world = 360 * Math.floor((west + 180) / 360);
            west -= world;
            east -= world;
            double left = EAST, right = WEST;
            for (int i = 0; i < 2; i++) {
                double start = Math.max(WEST, west - i * 360), end = Math.min(EAST, east - i * 360);
                if (start >= end) continue;
                left = Math.min(left, start);
                right = Math.max(right, end);
            }
            return left < right ? new Bounds(left, south, right, north) : null;
        }

        boolean contains(double lon, double lat) {
            return lon >= west && lon <= east && lat >= south && lat <= north;
        }

        String bbox() {
            return String.format(Locale.ROOT, "%.5f,%.5f,%.5f,%.5f", east, north, west, south);
        }

        List<Bounds> quarters() {
            double x = (west + east) / 2, y = (south + north) / 2;
            return Arrays.asList(new Bounds(west, south, x, y), new Bounds(x, south, east, y),
                new Bounds(west, y, x, north), new Bounds(x, y, east, north));
        }
    }

    private record Page(Object value, long referenceTime, long receivedAt, int bytes) {}
    private record CachedLine(Line line, long timestamp) {}
    private record Point(double lon, double lat) {
        JSONArray json() throws JSONException { return new JSONArray().put(lon).put(lat); }
    }

    List<Vehicle> vehicles(double west, double south, double east, double north) throws IOException {
        Bounds box = Bounds.coverage(west, south, east, north);
        if (box == null) return Collections.emptyList();
        long ticket = start(), deadline = deadline(8);
        Page first = vehiclePage(box, ticket, deadline, MAX_BYTES);
        Map<String, Long> timestamps = new HashMap<>();
        Map<String, Vehicle> result = new LinkedHashMap<>();
        JSONArray data = vehicleRows(first);
        merge(result, parseVehicles(data, box, first.referenceTime, timestamps, first.receivedAt));
        if (data.length() == PAGE_LIMIT) {
            // Refine a truncated viewport sequentially, sharing the same deadline and byte budget.
            // A failed secondary page does not erase the first valid reply.
            int bytes = MAX_BYTES - first.bytes;
            for (Bounds area : box.quarters()) {
                check(ticket);
                if (deadline <= System.nanoTime() || bytes <= 0) break;
                try {
                    Page page = vehiclePage(area, ticket, deadline, bytes);
                    bytes -= page.bytes;
                    merge(result, parseVehicles(vehicleRows(page), area, page.referenceTime, timestamps, page.receivedAt));
                } catch (IOException error) {
                    check(ticket);
                    break;
                }
            }
        }
        check(ticket);
        return Collections.unmodifiableList(new ArrayList<>(result.values()));
    }

    private static JSONArray vehicleRows(Page page) throws IOException {
        if (!(page.value instanceof JSONArray rows) || rows.length() > MAX_ROWS)
            throw new IOException("Источник транспорта вернул несовместимый список");
        return rows;
    }

    private Page vehiclePage(Bounds area, long ticket, long deadline, int limit) throws IOException {
        HttpUrl url = HttpUrl.get(ORIGIN + "/api/visary/geometry/vehicle").newBuilder()
            .addQueryParameter("transport", "bus,tram,trolley")
            .addQueryParameter("bbox", area.bbox()).build();
        return request(url, ticket, deadline, limit);
    }

    Line line(String routeId) throws IOException {
        if (routeId == null || !ROUTE_ID.matcher(routeId).matches())
            throw new IOException("Маршрут не указан");
        long ticket = start();
        long now = System.nanoTime();
        CachedLine cached = lines.get(routeId);
        if (cached != null && now - cached.timestamp < TimeUnit.MILLISECONDS.toNanos(ROUTE_TTL_MS)) {
            check(ticket);
            return cached.line;
        }
        HttpUrl url = HttpUrl.get(ORIGIN + "/api/visary/stop/byRoute").newBuilder()
            .addQueryParameter("routeId", routeId).build();
        Page page = request(url, ticket, deadline(16), MAX_BYTES);
        if (!(page.value instanceof JSONObject object))
            throw new IOException("Маршрут недоступен");
        Line result = parseLine(object, routeId);
        check(ticket);
        lines.put(routeId, new CachedLine(result, System.nanoTime()));
        if (lines.size() > 4) lines.remove(lines.keySet().iterator().next());
        return result;
    }

    private static long deadline(int seconds) {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
    }

    private long start() {
        synchronized (lock) {
            if (active != null) active.cancel();
            return ++generation;
        }
    }

    void cancel() {
        synchronized (lock) {
            ++generation;
            if (active != null) active.cancel();
        }
    }

    private void check(long ticket) throws IOException {
        synchronized (lock) {
            if (generation != ticket || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Загрузка транспорта отменена");
        }
    }

    private Page request(HttpUrl url, long ticket, long deadline, int byteLimit) throws IOException {
        Call call = CLIENT.newCall(new Request.Builder().url(url)
            .cacheControl(CacheControl.FORCE_NETWORK).header("Accept", "application/json").build());
        synchronized (lock) {
            check(ticket);
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new InterruptedIOException("Источник транспорта не ответил вовремя");
            call.timeout().timeout(remaining, TimeUnit.NANOSECONDS);
            active = call;
        }
        try (Response response = call.execute()) {
            check(ticket);
            if (!response.isSuccessful() || response.code() == 204)
                throw new IOException("Источник транспорта: HTTP " + response.code());
            ResponseBody body = response.body();
            if (body == null || body.contentLength() > byteLimit)
                throw new IOException("Ответ транспорта превышает лимит");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream input = body.byteStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    check(ticket);
                    if (count > byteLimit - bytes.size())
                        throw new IOException("Ответ транспорта превышает лимит");
                    bytes.write(buffer, 0, count);
                }
            }
            check(ticket);
            long now = System.currentTimeMillis();
            Date serverDate = response.headers().getDate("Date");
            long reference = serverDate != null && Math.abs(serverDate.getTime() - now) < 10 * 60_000L
                ? serverDate.getTime() : now;
            String raw = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
            JSONTokener tokenizer = new JSONTokener(raw);
            Object value = tokenizer.nextValue();
            if (tokenizer.nextClean() != 0) throw new JSONException("Trailing data");
            return new Page(value, reference, now, bytes.size());
        } catch (JSONException invalid) {
            throw new IOException("Источник транспорта вернул повреждённый JSON", invalid);
        } finally {
            synchronized (lock) {
                if (active == call) active = null;
            }
        }
    }

    static List<Vehicle> parseVehicles(JSONArray rows, Bounds box, long referenceTime,
                                       Map<String, Long> timestamps) throws IOException {
        return parseVehicles(rows, box, referenceTime, timestamps, referenceTime);
    }

    private static List<Vehicle> parseVehicles(JSONArray rows, Bounds box, long referenceTime,
                                                Map<String,Long> timestamps, long receivedAt) throws IOException {
        if (rows.length() > MAX_ROWS) throw new IOException("Несовместимый список транспорта");
        // Some portal responses place Moscow wall time in a field marked UTC.
        // Infer a correction for the response only from rows which are actually recent.
        int utc = 0, local = 0;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            long time = timestamp(row.opt("DateTime"), timestamps);
            if (time == Long.MIN_VALUE) continue;
            if (fresh(referenceTime - time)) utc++;
            else if (fresh(referenceTime - time + MOSCOW_OFFSET_MS)) local++;
        }
        long offset = local > utc ? MOSCOW_OFFSET_MS : 0;
        Map<String, Vehicle> result = new LinkedHashMap<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row == null) continue;
            String type = row.optString("TransportType");
            if (color(type) == null) continue;
            long time = timestamp(row.opt("DateTime"), timestamps);
            if (time == Long.MIN_VALUE || !fresh(referenceTime - (time - offset))) continue;
            String id = text(row.opt("VehicleId"), 64), number = text(row.opt("RouteShortName"), 12);
            JSONObject location = row.optJSONObject("Location");
            if (id.isEmpty() || number.isEmpty() || location == null) continue;
            double lon = numeric(location.opt("Longitude")), lat = numeric(location.opt("Latitude"));
            if (!box.contains(lon, lat)) continue;
            String route = text(row.opt("RouteId"), 128);
            if (!ROUTE_ID.matcher(route).matches()) route = "";
            String fleet = vehicleNumber(row.opt("VehicleLabel")), plate = vehicleNumber(row.opt("LicencePlate"));
            if (fleet.isEmpty() && !type.equals("bus") && plate.matches("\\d+")) fleet = plate;
            if (plate.equalsIgnoreCase(fleet)) plate = "";
            double heading = numeric(row.opt("Direction"));
            if (!(heading >= 0 && heading < 360)) heading = Double.NaN;
            // RouteDirection is zero-based and independent from the GPS bearing.
            double routeDirection = numeric(row.opt("RouteDirection"));
            int direction = routeDirection == 0 ? 1 : routeDirection == 1 ? 2 : 0;
            Vehicle vehicle = new Vehicle(type + ":" + id, route, type, number, fleet, plate, lon, lat, heading,
                time - offset, receivedAt, offset == 0, direction);
            result.merge(vehicle.id, vehicle, LabTransit::newest);
        }
        return Collections.unmodifiableList(new ArrayList<>(result.values()));
    }

    private static void merge(Map<String, Vehicle> result, List<Vehicle> rows) {
        for (Vehicle row : rows) result.merge(row.id, row, LabTransit::newest);
    }

    private static Vehicle newest(Vehicle a, Vehicle b) {
        return b.observedAt > a.observedAt ? b : a;
    }

    private static boolean fresh(long age) { return age >= -60_000L && age <= MAX_AGE_MS; }

    private static long timestamp(Object value, Map<String, Long> timestamps) {
        if (!(value instanceof String string) || string.length() > 40) return Long.MIN_VALUE;
        return timestamps.computeIfAbsent(string, LabTransit::parseTime);
    }

    private static long parseTime(String string) {
        try { return OffsetDateTime.parse(string).toInstant().toEpochMilli(); }
        catch (RuntimeException ignored) {
            try { return LocalDateTime.parse(string).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
            catch (RuntimeException invalid) { return Long.MIN_VALUE; }
        }
    }

    private static String text(Object value, int limit) {
        if (!(value instanceof String || value instanceof Number)) return "";
        String normalized = value.toString().trim();
        // Numeric IDs and most route names need no regular-expression pass.
        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            if (ch <= ' ' || ch > '~') {
                normalized = WHITESPACE.matcher(normalized).replaceAll(" ").trim();
                break;
            }
        }
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit);
    }

    private static String vehicleNumber(Object value) {
        String normalized = text(value, 33);
        return normalized.length() <= 32 && !CONTROL.matcher(normalized).find() ? normalized : "";
    }

    private static double numeric(Object value) {
        if (value instanceof Number number) return number.doubleValue();
        if (value instanceof String string && !string.trim().isEmpty()) {
            try { return Double.parseDouble(string.trim()); }
            catch (NumberFormatException ignored) {}
        }
        return Double.NaN;
    }

    static String color(String type) {
        return switch (type) {
            case "bus" -> "#1a73f0";
            case "tram" -> "#eb5a2b";
            case "trolley" -> "#c48900";
            default -> null;
        };
    }

    private static String title(String type, String number) {
        String label = switch (type) {
            case "tram" -> "Трамвай";
            case "trolley" -> "Троллейбус";
            default -> "Автобус";
        };
        return label + " " + number;
    }

    static Line parseLine(JSONObject payload, String requestedId) throws IOException {
        String id = text(payload.opt("RouteId"), 128), type = payload.optString("TransportType");
        String number = text(payload.opt("Number"), 12), color = color(type);
        JSONArray directions = payload.optJSONArray("Directions");
        if (!id.equals(requestedId) || color == null || number.isEmpty() || directions == null)
            throw new IOException("Источник транспорта вернул другой маршрут");
        Map<String, Stop> stops = new LinkedHashMap<>();
        JSONArray features = new JSONArray();
        List<Direction> paths = new ArrayList<>();
        String name = title(type, number);
        try {
            for (int d = 0; d < directions.length(); d++) {
                JSONObject direction = directions.optJSONObject(d);
                if (direction == null) continue;
                double directionId = numeric(direction.opt("Direction"));
                if (directionId != 1 && directionId != 2) continue;
                JSONArray rawItems = direction.optJSONArray("Items");
                if (rawItems == null) continue;
                List<JSONObject> items = new ArrayList<>();
                for (int i = 0; i < rawItems.length(); i++) {
                    JSONObject item = rawItems.optJSONObject(i);
                    if (item != null && Double.isFinite(numeric(item.opt("Order")))) items.add(item);
                }
                items.sort(Comparator.comparingDouble(item -> numeric(item.opt("Order"))));
                List<Stop> directionStops = new ArrayList<>();
                JSONArray directionFeatures = new JSONArray();
                List<Point> part = null;
                Set<Point> handoffs = new HashSet<>();
                JSONObject previous = null;
                for (JSONObject item : items) {
                    appendStop(directionStops,addStop(stops, item, "StartStop"));
                    appendStop(directionStops,addStop(stops, item, "FinishStop"));
                    List<Point> shape = shape(item.opt("Shape"));
                    boolean joined = part != null && shape != null
                        && (part.get(part.size() - 1).equals(shape.get(0))
                            || handoff(previous, item, part.get(part.size() - 1), shape.get(0)));
                    if (joined) {
                        Point end = part.get(part.size() - 1);
                        if (handoff(previous, item, end, shape.get(0))) handoffs.add(end);
                        int first = end.equals(shape.get(1)) ? 2 : 1;
                        part.addAll(shape.subList(first, shape.size()));
                    } else {
                        addPart(directionFeatures, part, handoffs, name, color, (int) directionId);
                        handoffs.clear();
                        part = shape;
                    }
                    previous = item;
                }
                addPart(directionFeatures, part, handoffs, name, color, (int) directionId);
                if(directionFeatures.length()>0) {
                    for(int f=0;f<directionFeatures.length();f++) features.put(directionFeatures.getJSONObject(f));
                    String terminal=directionStops.isEmpty()?"":directionStops.get(directionStops.size()-1).name();
                    paths.add(new Direction((int)directionId,terminal,collection(directionFeatures),
                        Collections.unmodifiableList(directionStops)));
                }
            }
            if (features.length() == 0) throw new IOException("Геометрия маршрута недоступна");
            paths.sort(Comparator.comparingInt(Direction::id));
            return new Line(name, collection(features), Collections.unmodifiableList(new ArrayList<>(stops.values())),
                Collections.unmodifiableList(paths),type,number,payload.optBoolean("Circular",false));
        } catch (JSONException invalid) {
            throw new IOException("Геометрия маршрута повреждена", invalid);
        }
    }

    private static Point point(Object longitude, Object latitude) {
        double lon = numeric(longitude), lat = numeric(latitude);
        return Math.abs(lon) <= 180 && Math.abs(lat) <= 85 ? new Point(lon, lat) : null;
    }

    private static Point stopPoint(JSONObject item, String prefix) {
        return point(item.opt(prefix + "Longitude"), item.opt(prefix + "Latitude"));
    }

    private static String collection(JSONArray features)throws JSONException {
        return new JSONObject().put("type","FeatureCollection").put("features",features).toString();
    }

    /** Keep repeated visits to a stop on a loop, discarding only adjoining duplicates. */
    private static void appendStop(List<Stop> stops,Stop stop) {
        if(stop!=null && (stops.isEmpty() || !stop.equals(stops.get(stops.size()-1))))stops.add(stop);
    }

    private static Stop addStop(Map<String, Stop> stops, JSONObject item, String prefix) {
        Point position = stopPoint(item, prefix);
        if (position == null) return null;
        String id = text(item.opt(prefix + "Id"), 128);
        String name = text(item.opt(prefix + "Name"), 240);
        if (name.isEmpty()) name = "Остановка";
        Stop stop=new Stop(name,position.lon,position.lat,id);
        String key=id.isEmpty()?position.lon+","+position.lat:id;
        Stop previous=stops.putIfAbsent(key,stop);
        return previous==null?stop:previous;
    }

    private static List<Point> shape(Object raw) {
        if (!(raw instanceof String string) || string.trim().isEmpty()) return null;
        List<Point> points = new ArrayList<>();
        for (String pair : string.split(",", -1)) {
            String[] values = pair.trim().split("\\s+");
            if (values.length != 2) return null;
            Point point = point(values[0], values[1]);
            if (point == null) return null;
            if (points.isEmpty() || !points.get(points.size() - 1).equals(point)) points.add(point);
        }
        if (points.size() < 2) return null;
        // Preserve segment endpoints while dropping nearby sub-metre sampling noise.
        List<Point> clean = new ArrayList<>(points.size());
        clean.add(points.get(0));
        for (int i = 1; i < points.size() - 1; i++) {
            Point previous = clean.get(clean.size() - 1), p = points.get(i), next = points.get(i + 1);
            double scale = longitudeScale(p);
            double x = (p.lon - previous.lon) * scale, y = (p.lat - previous.lat) * 111195;
            double dx = (next.lon - previous.lon) * scale, dy = (next.lat - previous.lat) * 111195;
            double squared = dx * dx + dy * dy;
            double fraction = squared > 0 ? Math.max(0, Math.min(1, (x * dx + y * dy) / squared)) : 0;
            if (squared > 0 && Math.min(Math.hypot(x, y), Math.hypot(dx - x, dy - y)) <= 2
                    && Math.hypot(x - fraction * dx, y - fraction * dy) <= 1) {
                clean.add(next);
                i++;
            } else clean.add(p);
        }
        Point last = points.get(points.size() - 1);
        if (!clean.get(clean.size() - 1).equals(last)) clean.add(last);
        return clean;
    }

    private static double longitudeScale(Point point) {
        return 111195 * Math.cos(Math.toRadians(point.lat));
    }

    private static double metres(Point a, Point b) {
        return Math.hypot((a.lon - b.lon) * longitudeScale(a), (a.lat - b.lat) * 111195);
    }

    private static boolean handoff(JSONObject a, JSONObject b, Point end, Point start) {
        String id = text(a.opt("FinishStopId"), 128);
        if (id.isEmpty() || !id.equals(text(b.opt("StartStopId"), 128))) return false;
        Point finish = stopPoint(a, "FinishStop"), next = stopPoint(b, "StartStop");
        if (finish == null || next == null) return false;
        if (end.equals(start) && end.equals(finish) && end.equals(next)) return true;
        // On an identified stop handoff, snap independently rounded positions within 80 cm.
        return numeric(b.opt("Order")) == numeric(a.opt("Order")) + 1
            && metres(end, start) <= .8 && metres(finish, next) <= .8
            && metres(end, finish) <= .8 && metres(start, next) <= .8
            && metres(end, next) <= .8 && metres(start, finish) <= .8;
    }

    private static void addPart(JSONArray features, List<Point> part, Set<Point> handoffs,
                                String name, String color, int direction) throws JSONException {
        if (part == null || part.size() < 2) return;
        JSONArray coordinates = new JSONArray();
        for (Point point : cleanStopConnectors(part, handoffs)) coordinates.put(point.json());
        features.put(new JSONObject().put("type", "Feature")
            .put("properties", new JSONObject().put("color", color).put("name", name).put("direction", direction).put("mode", "line"))
            .put("geometry", new JSONObject().put("type", "LineString").put("coordinates", coordinates)));
    }

    private record Vector(double x, double y) {
        double length() { return Math.hypot(x, y); }
        double cos(Vector other) { return (x * other.x + y * other.y) / (length() * other.length()); }
    }

    private static Vector vector(Point a, Point b, double scale) {
        return new Vector((b.lon - a.lon) * scale, (b.lat - a.lat) * 111195);
    }

    private record Branch(int index, Vector chord, Vector road) {}

    /** Remove narrow out-and-back connectors only at identified inter-stop joins. */
    private static List<Point> cleanStopConnectors(List<Point> points, Set<Point> handoffs) {
        if (handoffs.isEmpty() || points.size() < 5) return points;
        List<Point> result = new ArrayList<>();
        int keptFrom = 0;
        for (int i = 2; i < points.size() - 2; i++) {
            Point platform = points.get(i);
            if (!handoffs.contains(platform)) continue;
            double scale = longitudeScale(platform);
            Vector incoming = vector(platform, points.get(i - 1), scale);
            Vector outgoing = vector(platform, points.get(i + 1), scale);
            if (incoming.length() >= .15 && outgoing.length() >= .15 && incoming.cos(outgoing) < -.95) continue;
            List<Branch> inbound = branches(points, handoffs, i, keptFrom, -1, scale);
            if (inbound.isEmpty()) continue;
            List<Branch> outbound = branches(points, handoffs, i, keptFrom, 1, scale);
            Branch start = null, end = null;
            for (Branch a : inbound) for (Branch b : outbound) {
                double shorter = Math.min(a.chord.length(), b.chord.length());
                if (metres(points.get(a.index), points.get(b.index)) > Math.min(2.5, .4 * shorter)
                        || a.chord.cos(b.chord) < .9 || a.road.cos(b.road) < .75) continue;
                if (start == null || b.index - a.index < end.index - start.index) {
                    start = a;
                    end = b;
                }
            }
            if (start == null) continue;
            for (int j = keptFrom; j <= start.index; j++) appendDistinct(result, points.get(j));
            keptFrom = end.index;
            i = end.index;
        }
        for (int i = keptFrom; i < points.size(); i++) appendDistinct(result, points.get(i));
        return result.size() < 2 ? points : result;
    }

    private static void appendDistinct(List<Point> result, Point point) {
        if (result.isEmpty() || !result.get(result.size() - 1).equals(point)) result.add(point);
    }

    private static List<Branch> branches(List<Point> points, Set<Point> handoffs, int index,
                                          int earliest, int step, double scale) {
        List<Branch> candidates = new ArrayList<>();
        List<Vector> samples = new ArrayList<>();
        Point platform = points.get(index), previous = platform;
        double travelled = 0;
        for (int d = 1; d <= 8; d++) {
            int i = index + step * d;
            if (i < Math.max(1, earliest) || i >= points.size() - 1) break;
            Point point = points.get(i);
            travelled += vector(previous, point, scale).length();
            if (travelled > 20) break;
            previous = point;
            Vector chord = vector(platform, point, scale);
            double length = chord.length();
            if (length >= .5 && straightBranch(samples, chord, length)) {
                Vector road = step < 0 ? vector(points.get(i - 1), point, scale)
                    : vector(point, points.get(i + 1), scale);
                if (Math.abs(road.cos(chord)) <= .65) candidates.add(new Branch(i, chord, road));
            }
            if (length > 1.4 && handoffs.contains(point)) break;
            samples.add(chord);
        }
        return candidates;
    }

    private static boolean straightBranch(List<Vector> samples, Vector chord, double length) {
        double previous = 0;
        for (Vector point : samples) {
            if (previous == 0 && point.length() <= .25) continue;
            double along = (point.x * chord.x + point.y * chord.y) / length;
            double sideways = Math.abs(point.x * chord.y - point.y * chord.x) / length;
            if (along < previous || along > length || sideways > .75) return false;
            previous = along;
        }
        return true;
    }
}
