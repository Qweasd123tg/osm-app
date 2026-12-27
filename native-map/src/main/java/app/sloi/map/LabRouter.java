package app.sloi.map;

import android.content.res.AssetManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** Online journey providers used by the production app, callable from a native worker. */
final class LabRouter {
    record Route(String title, String description, String geoJson, List<LabTimeline.Segment> timeline,
            java.util.Set<String> services, Bounds bounds,List<LabJourneyDetails.Leg> legs) {
        Route(String title,String description,String geoJson,List<LabTimeline.Segment> timeline,
              java.util.Set<String> services,Bounds bounds){
            this(title,description,geoJson,timeline,services,bounds,List.of());
        }
    }
    record Bounds(double west, double south, double east, double north) {}

    static Route route(String title, String description, JSONArray features) throws JSONException {
        return route(title,description,features,Double.NaN);
    }

    private static Route route(String title,String description,JSONArray features,double providerSeconds) throws JSONException {
        // Extract fit bounds and vehicle filters on the planner thread, once per itinerary.
        java.util.Set<String> services = new java.util.HashSet<>();
        double west = 180, east = -180, south = 90, north = -90;
        for (int i = 0; i < features.length(); i++) {
            JSONObject feature = features.getJSONObject(i);
            JSONObject p = feature.getJSONObject("properties");
            String number = p.optString("number");
            if (!number.isEmpty() && !"metro".equals(p.optString("mode")))
                services.add(p.getString("mode") + ":" + number);
            JSONArray points = feature.getJSONObject("geometry").getJSONArray("coordinates");
            for (int j = 0; j < points.length(); j++) {
                JSONArray pair = points.getJSONArray(j);
                double x = pair.getDouble(0), y = pair.getDouble(1);
                west = Math.min(x, west);
                east = Math.max(x, east);
                south = Math.min(y, south);
                north = Math.max(y, north);
            }
        }
        String json = collection(features);
        List<LabTimeline.Segment> timeline=LabTimeline.parse(json);
        double accounted=timeline.stream().mapToDouble(LabTimeline.Segment::seconds).sum();
        // Provider totals may include time with no named stage. Preserve the
        // known leg/wait durations and show only the positive residual separately.
        double residual=providerSeconds-accounted;
        if(!timeline.isEmpty()&&Double.isFinite(residual)&&residual>1){
            List<LabTimeline.Segment> complete=new ArrayList<>(timeline);
            complete.add(new LabTimeline.Segment("other","","",residual));
            timeline=List.copyOf(complete);
        }
        return new Route(title, description, json, timeline, services,
            new Bounds(west, south, east, north),LabJourneyDetails.fromFeatures(features));
    }
    record Point(double lon, double lat) {}
    record Candidate(Route route, double duration) {}

    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final int MAX_POINTS = 80_000;
    private static final int MAX_ALTERNATIVES = 60;
    private static final ZoneOffset MOSCOW = ZoneOffset.ofHours(3);
    private static final String PORTAL = "https://transport.orgp.spb.ru/transit-api-otp/routes";
    private static final String ROAD = "https://routing.openstreetmap.de";
    private static final String ALL_TYPES = "bus,tram,trolley,subway";
    private static long lastRoadRequest;

    private final OkHttpClient client = new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(true)
        .callTimeout(20, TimeUnit.SECONDS).build();
    private final AssetManager assets;
    private LabJourneyMetro metro;
    private volatile Operation active;

    LabRouter() { this(null); }
    LabRouter(AssetManager assets) { this.assets = assets; }

    private static final class Operation {
        private boolean cancelled;
        private Call call;

        synchronized void check() throws InterruptedIOException {
            if (cancelled || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Построение отменено");
        }

        synchronized void setCall(Call next) throws InterruptedIOException {
            check();
            call = next;
        }

        synchronized void clearCall() { call = null; }

        synchronized void cancel() {
            cancelled = true;
            if (call != null) call.cancel();
        }
    }

    private static final class HttpError extends IOException {
        final int status;
        HttpError(int status) {
            super(status == 429 ? "Сервис маршрутов занят. Повторите чуть позже."
                : "Маршруты недоступны: HTTP " + status);
            this.status = status;
        }
    }

    void cancel() {
        Operation operation = active;
        if (operation != null) operation.cancel();
    }

    List<Route> plan(String mode, double lonA, double latA, double lonB, double latB) throws IOException {
        return plan(mode, lonA, latA, lonB, latB, true);
    }

    List<Route> planSample(double lonA, double latA, double lonB, double latB) throws IOException {
        return plan("transit", lonA, latA, lonB, latB, false);
    }

    private List<Route> plan(String mode, double lonA, double latA, double lonB, double latB, boolean supplemental)
            throws IOException {
        return plan(mode, lonA, latA, lonB, latB, supplemental, ALL_TYPES, null);
    }

    List<Route> plan(String mode, double lonA, double latA, double lonB, double latB,
            boolean supplemental, String types, Instant departure)
            throws IOException {
        Point from = new Point(lonA, latA), to = new Point(lonB, latB);
        if (!coordinate(from) || !coordinate(to) || from.equals(to))
            throw new IOException("Выберите разные точки начала и конца маршрута");
        Operation operation = new Operation();
        synchronized (this) {
            cancel();
            active = operation;
        }
        try {
            List<Route> result = switch (mode) {
                case "walk", "bike" -> road(mode, from, to, operation);
                case "transit" -> transit(from, to, operation, supplemental, types, departure);
                default -> throw new IOException("Этот способ передвижения недоступен");
            };
            operation.check();
            return result;
        } catch (JSONException invalid) {
            operation.check();
            throw new IOException("Сервис вернул повреждённый маршрут", invalid);
        } finally {
            synchronized (this) {
                if (active == operation) active = null;
            }
        }
    }

    private JSONObject read(HttpUrl url, Operation operation, int timeoutSeconds) throws IOException, JSONException {
        operation.check();
        Call call = client.newCall(new Request.Builder().url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Sloi/0.2 (+https://github.com/Qweasd123tg/osm-app)").build());
        call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS);
        operation.setCall(call);
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new HttpError(response.code());
            ResponseBody body = response.body();
            if (body == null) throw new IOException("Сервис маршрутов не передал данные");
            if (body.contentLength() > MAX_BYTES) throw new IOException("Маршрут слишком большой");
            try (InputStream input = body.byteStream()) {
                ByteArrayOutputStream result = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) {
                    operation.check();
                    if (count > MAX_BYTES - result.size()) throw new IOException("Маршрут слишком большой");
                    result.write(buffer, 0, count);
                }
                operation.check();
                return new JSONObject(result.toString(StandardCharsets.UTF_8.name()));
            }
        } catch (IOException failure) {
            operation.check();
            throw failure;
        } finally {
            operation.clearCall();
        }
    }

    // The public FOSSGIS service permits one request per second.
    private static void roadSlot(Operation operation) throws IOException {
        while (true) {
            operation.check();
            long wait;
            synchronized (LabRouter.class) {
                long now = TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
                wait = 1050 - (now - lastRoadRequest);
                if (lastRoadRequest == 0 || wait <= 0) {
                    lastRoadRequest = now;
                    return;
                }
            }
            try { Thread.sleep(Math.min(wait, 100)); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("Построение отменено");
            }
        }
    }

    private List<Route> road(String mode, Point from, Point to, Operation operation) throws IOException, JSONException {
        roadSlot(operation);
        String profile = mode.equals("walk") ? "foot" : "bike";
        HttpUrl url = HttpUrl.get(ROAD + "/routed-" + profile + "/route/v1/" + profile + "/"
            + from.lon + "," + from.lat + ";" + to.lon + "," + to.lat).newBuilder()
            .addQueryParameter("overview", "full").addQueryParameter("geometries", "geojson")
            .addQueryParameter("steps", "false").addQueryParameter("alternatives", "true").build();
        List<Route> result = parseRoad(read(url, operation, 20), mode);
        if (result.isEmpty()) throw new IOException("Между этими точками маршрут не найден");
        return result;
    }

    static List<Route> parseRoad(JSONObject json, String mode) throws JSONException, IOException {
        String code = json.optString("code");
        if ("NoRoute".equals(code) || "NoSegment".equals(code)) return Collections.emptyList();
        if (!"Ok".equals(code)) throw new IOException("Сервис не смог построить маршрут");
        JSONArray routes = json.getJSONArray("routes");
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < Math.min(5, routes.length()); i++) {
            JSONObject item = routes.getJSONObject(i);
            double seconds = nonnegative(item, "duration"), meters = nonnegative(item, "distance");
            JSONObject geometry = item.getJSONObject("geometry");
            if (!"LineString".equals(geometry.optString("type"))) throw invalidGeometry();
            List<Point> points = points(geometry.getJSONArray("coordinates"), false);
            JSONObject road=feature(mode,"","",points,color(mode,""),seconds);
            road.getJSONObject("properties").put("distance",meters);
            JSONArray features = new JSONArray().put(road);
            String label = mode.equals("walk") ? "Пешком" : "На велосипеде";
            candidates.add(new Candidate(route(title(seconds, meters),
                label + " · " + duration(seconds) + "\nOSRM / FOSSGIS · © OpenStreetMap", features), seconds));
        }
        return ordered(candidates);
    }

    private List<Route> transit(Point from, Point to, Operation operation, boolean supplemental, String types,
            Instant departure) throws IOException, JSONException {
        Instant requestedAt = (departure == null ? Instant.now() : departure).truncatedTo(ChronoUnit.SECONDS);
        String startTime = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(requestedAt.atOffset(MOSCOW));
        Map<String, Candidate> alternatives = new LinkedHashMap<>();
        IOException firstError = null;
        int failures = 0;
        List<String> groups = new ArrayList<>();
        groups.add(types);
        if (supplemental && types.contains(",")) Collections.addAll(groups, types.split(","));
        String[] subsets = groups.toArray(new String[0]);
        for (int i = 0; i < subsets.length; i++) {
            operation.check();
            if (alternatives.size() >= MAX_ALTERNATIVES) break;
            HttpUrl url = HttpUrl.get(PORTAL).newBuilder()
                .addQueryParameter("fromLat", Double.toString(from.lat))
                .addQueryParameter("fromLon", Double.toString(from.lon))
                .addQueryParameter("toLat", Double.toString(to.lat))
                .addQueryParameter("toLon", Double.toString(to.lon))
                .addQueryParameter("transports", subsets[i])
                .addQueryParameter("startTime", startTime).build();
            try {
                JSONObject json = read(url, operation, i == 0 ? 20 : 9);
                if (!json.optBoolean("success")) throw new IOException("Городской портал не вернул расписание");
                JSONArray rows = json.getJSONArray("result");
                parseTransit(rows, requestedAt, loadMetro(), alternatives, subsets[i], operation);
                failures = 0;
            } catch (IOException | JSONException error) {
                operation.check();
                if (firstError == null) firstError = new IOException(error.getMessage(), error);
                if (error instanceof HttpError && ((HttpError) error).status == 429) break;
                if (++failures >= 2 || i == 0) break;
            }
        }
        if (alternatives.isEmpty()) {
            if (firstError != null) throw firstError;
            throw new IOException("На это время поездка общественным транспортом не найдена");
        }
        return ordered(new ArrayList<>(alternatives.values()));
    }

    private synchronized LabJourneyMetro loadMetro() {
        if (metro == null && assets != null) {
            try (InputStream input = assets.open("modules/metro-spb.json")) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                for (int count; (count = input.read(buffer)) != -1;) {
                    if (count > MAX_BYTES - data.size()) return null;
                    data.write(buffer, 0, count);
                }
                metro = new LabJourneyMetro(new JSONObject(data.toString(StandardCharsets.UTF_8.name())));
            } catch (IOException | JSONException unavailable) {
                // Keep the portal's supplied path if the optional geometry cannot be loaded.
                return null;
            }
        }
        return metro;
    }

    private static void parseTransit(JSONArray rows, Instant requestedAt, LabJourneyMetro metro,
            Map<String, Candidate> alternatives, String allowed, Operation operation) throws IOException {
        IOException invalid = null;
        int parsed = 0;
        for (int i = 0; i < rows.length() && i < 100; i++) {
            operation.check();
            if (alternatives.size() >= MAX_ALTERNATIVES) break;
            try {
                Candidate candidate = parseTrip(rows.getJSONObject(i), requestedAt, metro, allowed);
                parsed++;
                if (candidate == null) continue;
                Route r = candidate.route;
                String key = r.title + "\n" + r.description + "\n" + r.geoJson;
                alternatives.putIfAbsent(key, candidate);
            } catch (JSONException | IOException malformed) {
                invalid = new IOException("Сервис вернул некорректную поездку", malformed);
            }
        }
        if (parsed == 0 && invalid != null) throw invalid;
    }

    static Candidate parseTrip(JSONObject item, Instant requestedAt, LabJourneyMetro metro, String allowed)
            throws IOException, JSONException {
        double seconds = nonnegative(item, "sumTime"), meters = nonnegative(item, "sumDistance");
        JSONArray stages = item.getJSONArray("stages");
        if (stages.length() == 0 || stages.length() > 100) throw invalidGeometry();

        double initialWait = 0;
        boolean initialKnown=false;
        long start = timestamp(item.optString("startTime"));
        if (start != -1) {
            double delay = (start - requestedAt.toEpochMilli()) / 1000.0;
            if (delay >= 0 && delay < 86400) {initialWait = delay;initialKnown=true;}
        }

        // The portal includes waits after stages in its total duration.
        double accounted=0;
        for(int i=0;i<stages.length();i++){
            JSONObject stage=stages.getJSONObject(i);
            accounted+=nonnegative(stage,"time");
            double wait=stage.optDouble("waitTime",0);
            if(Double.isFinite(wait)&&wait>0&&wait<=seconds)accounted+=wait;
        }
        boolean complete=initialKnown&&Math.abs(accounted-seconds)<=1;
        double elapsed=0;
        boolean waitKnown=initialKnown;
        JSONArray features = new JSONArray();
        List<String> segments = new ArrayList<>();
        double pendingWait = initialWait;
        int boardings = 0, rawCount = 0, count = 0;
        for (int i = 0; i < stages.length(); i++) {
            JSONObject stage = stages.getJSONObject(i);
            String raw = stage.optString("type");
            String mode = switch (raw) {
                case "walk", "subwaytransfer", "transfer", "pathwaytransfer" -> "walk";
                case "trolleybus" -> "trolley";
                case "subway" -> "metro";
                default -> raw;
            };
            String canonical = mode.equals("metro") ? "subway" : mode;
            boolean walking = mode.equals("walk");
            double waitBefore = walking ? 0 : pendingWait;
            boolean boardingWaitKnown=waitKnown;
            if (!walking) {
                if (!("bus".equals(mode) || "tram".equals(mode) || "trolley".equals(mode) || "metro".equals(mode))) {
                    return null;
                }
                if (!("," + allowed + ",").contains("," + canonical + ",")) return null;
                boardings++;
                if (pendingWait > 0) segments.add("Ожидание " + duration(pendingWait));
                pendingWait = 0;
                waitKnown=complete;
            }
            double stageSeconds = nonnegative(stage, "time");
            double stageMetres=nonnegative(stage, "distance");
            String number = shortText(stage, "routeNumber");
            if (walking) number = "";
            String routeId = shortText(stage, "routeID");
            List<Point> points = points(stage.getJSONArray("path"), true);
            if ((rawCount += points.size()) > MAX_POINTS) throw invalidGeometry();
            // The portal includes short out-and-back connectors to platform points.
            // Preserve boarding/alighting endpoints and clean only intermediate stops.
            if (mode.equals("bus") || mode.equals("tram") || mode.equals("trolley")) {
                JSONArray stops = stage.optJSONArray("stops");
                List<Point> platforms = new ArrayList<>();
                if (stops != null) {
                    for (int j = 0; j < Math.min(stops.length(), 500); j++) {
                        JSONObject stop = stops.optJSONObject(j);
                        if (stop == null) continue;
                        Point platform = new Point(stop.optDouble("stopLongitude", Double.NaN),
                            stop.optDouble("stopLatitude", Double.NaN));
                        if (coordinate(platform)) platforms.add(platform);
                    }
                }
                if (platforms.size() > 2) points = LabStopSpurs.clean(points, platforms.subList(1, platforms.size() - 1));
            }
            String legColor = color(mode, number);
            if (mode.equals("metro") && metro != null) {
                LabJourneyMetro.Detail detail = metro.detail(number, routeId, points, stage.optJSONArray("stops"),
                    stage.getDouble("distance"));
                if (detail != null && count + detail.points().size() <= MAX_POINTS) {
                    points = detail.points();
                    legColor = detail.color();
                }
            }
            if ((count += points.size()) > MAX_POINTS) throw invalidGeometry();
            JSONObject leg = feature(mode, number, routeId, points, legColor, stageSeconds);
            JSONObject properties=leg.getJSONObject("properties").put("distance",stageMetres);
            // Zero is distinguishable from missing timetable data.
            if(!walking&&boardingWaitKnown)properties.put("waitBefore",waitBefore);
            if(!walking&&complete)properties.put("boardingTime",start+Math.round(elapsed*1000));
            if(!walking)properties.put("stops",LabJourneyDetails.portalStops(stage.optJSONArray("stops")));
            features.put(leg);
            String label = switch (mode) {
                case "bus" -> "Автобус";
                case "tram" -> "Трамвай";
                case "trolley" -> "Троллейбус";
                case "metro" -> "Метро";
                default -> raw.equals("walk") ? "Пешком" : "Переход";
            };
            if (!number.isEmpty()) label += " " + number;
            properties.put("label",label);
            if (stageSeconds > 0) segments.add(label + (walking ? " " : " · ") + duration(stageSeconds));
            double wait = stage.optDouble("waitTime", 0);
            elapsed+=stageSeconds;
            if(Double.isFinite(wait)&&wait>0&&wait<=seconds){
                pendingWait+=wait;
                waitKnown=true;
                elapsed+=wait;
            }
        }
        if (boardings == 0) return null;
        long arrival=timestamp(item.optString("endTime"));
        if(start>=0&&arrival>=start&&arrival-start<=7*24*3600_000L)
            features.getJSONObject(features.length()-1).getJSONObject("properties").put("arrivalTime",arrival);
        String description = String.join(" → ", segments) + "\nПо расписанию · возможны отклонения";
        return new Candidate(route(title(seconds + initialWait, meters),description,features,seconds + initialWait),
            seconds + initialWait);
    }

    private static List<Route> ordered(List<Candidate> candidates) {
        candidates.sort(Comparator.comparingDouble(Candidate::duration));
        List<Route> routes = new ArrayList<>(candidates.size());
        for (Candidate candidate : candidates) routes.add(candidate.route);
        return Collections.unmodifiableList(routes);
    }

    private static long timestamp(String text) {
        try {
            if (text.endsWith("Z") || text.matches(".*[+-]\\d{2}:?\\d{2}$")) {
                String normalized = text.replaceFirst("([+-]\\d{2})(\\d{2})$", "$1:$2");
                return OffsetDateTime.parse(normalized).toInstant().toEpochMilli();
            }
            return LocalDateTime.parse(text).toInstant(MOSCOW).toEpochMilli();
        } catch (RuntimeException invalid) {
            return -1;
        }
    }

    private static String title(double seconds, double meters) {
        return duration(seconds) + " · " + (meters < 1000 ? Math.round(meters) + " м"
            : String.format(Locale.forLanguageTag("ru-RU"), "%.1f км", meters / 1000.0));
    }

    private static String duration(double seconds) {
        long minute = Math.max(seconds > 0 ? 1 : 0, Math.round(seconds / 60));
        return minute < 60 ? minute + " мин" : minute / 60 + " ч " + minute % 60 + " мин";
    }

    private static String shortText(JSONObject item, String key) {
        if (item.isNull(key)) return "";
        String value = item.optString(key, "").replaceAll("[\\p{Cntrl}]", "").trim();
        return value.substring(0, Math.min(value.length(), 40));
    }

    private static double nonnegative(JSONObject object, String field) throws JSONException, IOException {
        double value = object.getDouble(field);
        if (!Double.isFinite(value) || value < 0 || value > 100_000_000) {
            throw new IOException("Сервис вернул некорректное время или расстояние");
        }
        return value;
    }

    static boolean coordinate(Point point) {
        return Double.isFinite(point.lon) && Double.isFinite(point.lat)
            && Math.abs(point.lon) <= 180 && Math.abs(point.lat) <= 85;
    }

    private static IOException invalidGeometry() { return new IOException("Сервис вернул некорректную геометрию маршрута"); }

    static List<Point> points(JSONArray coordinates, boolean portal) throws JSONException, IOException {
        if (coordinates.length() < 2 || coordinates.length() > MAX_POINTS) throw invalidGeometry();
        List<Point> points = new ArrayList<>(coordinates.length());
        for (int i = 0; i < coordinates.length(); i++) {
            Point point;
            if (portal) {
                JSONObject pair = coordinates.getJSONObject(i);
                point = new Point(pair.getDouble("longitude"), pair.getDouble("latitude"));
            } else {
                JSONArray pair = coordinates.getJSONArray(i);
                if (pair.length() != 2) throw invalidGeometry();
                point = new Point(pair.getDouble(0), pair.getDouble(1));
            }
            if (!coordinate(point)) throw invalidGeometry();
            points.add(point);
        }
        return points;
    }

    static String color(String mode, String number) {
        return switch (mode) {
            case "walk" -> "#23b34b";
            case "bike" -> "#168a85";
            case "tram" -> "#eb5a2b";
            case "trolley" -> "#e9a300";
            case "metro" -> switch (number) {
                case "1" -> "#d9534f";
                case "2" -> "#223af0";
                case "3" -> "#5cb85c";
                case "4" -> "#f0ad4e";
                case "5" -> "#6f5499";
                case "6" -> "#8b5a35";
                default -> "#9b4db2";
            };
            default -> "#1a73f0";
        };
    }

    private static JSONObject feature(String mode, String number, String id, List<Point> points, String color, double seconds)
            throws JSONException {
        JSONArray path = new JSONArray();
        for (Point point : points) path.put(new JSONArray().put(point.lon).put(point.lat));
        return new JSONObject().put("type", "Feature")
            .put("properties", new JSONObject().put("mode", mode).put("color", color)
                .put("number", number).put("routeId", id).put("duration", seconds))
            .put("geometry", new JSONObject().put("type", "LineString").put("coordinates", path));
    }

    private static String collection(JSONArray features) throws JSONException {
        return new JSONObject().put("type", "FeatureCollection").put("features", features).toString();
    }
}
