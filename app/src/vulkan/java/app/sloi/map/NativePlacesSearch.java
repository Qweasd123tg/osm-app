package app.sloi.map;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import static app.sloi.map.NativePlacesStore.*;

final class NativePlacesSearch {
    static final String PORTAL = "https://transport.orgp.spb.ru";
    private final Context context;
    private volatile PlaceSearchService addresses = new PlaceSearchService();
    private volatile TransitPackStore transit;
    private final OkHttpClient http = new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(10, TimeUnit.SECONDS).build();
    private List<Hit> landmarks;
    private volatile Call active;
    private volatile boolean closed;
    private long generation;

    record Hit(String title, String subtitle, double latitude, double longitude,
               String kind, String id, String type, String number) {
        static Hit place(String name, String subtitle, double lat, double lon, String kind, String id) {
            return new Hit(name, subtitle, lat, lon, kind, id, "", "");
        }
        static Hit route(String name, String subtitle, String id, String type, String number) {
            return new Hit(name, subtitle, 0, 0, "transport", id, type, number);
        }
        boolean route() { return "transport".equals(kind); }
        JSONObject history(String query) {
            JSONObject result = object("query", clip(query, 160), "title", clip(title, 160),
                "kind", route() ? "transport" : "place");
            if (route()) {
                if (id.matches("[0-9]{1,12}")) {
                    put(result, "transportType", type);
                    put(result, "routeId", id);
                    put(result, "number", clip(number, 12));
                } else return object("query", clip(query, 160), "title", clip(title, 160), "kind", "query");
            } else {
                put(result, "latitude", latitude);
                put(result, "longitude", longitude);
                if ("metro_station".equals(kind) || "bus_stop".equals(kind)) {
                    put(result, "placeKind", kind);
                    put(result, "placeId", clip(id, 160));
                }
            }
            return result;
        }
    }

    NativePlacesSearch(Context context) { this.context = context.getApplicationContext(); }
    void offline(OfflinePlaceStore places, TransitPackStore routes) {
        cancel();
        PlaceSearchService previous = addresses;
        addresses = places == null ? new PlaceSearchService() :
            new PlaceSearchService(places::search, places::covers, () -> true);
        transit = routes;
        previous.close();
    }
    synchronized void cancel() {
        generation++;
        addresses.cancel();
        if (active != null) active.cancel();
    }
    void close() {
        closed = true;
        cancel();
        addresses.close();
    }
    private synchronized void check(long version) throws IOException {
        if (closed || version != generation || Thread.currentThread().isInterrupted()) throw new IOException("Поиск отменён");
    }
    private static String read(InputStream in, int limit) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream buffer = new ByteArrayOutputStream()) {
            byte[] piece = new byte[8192];
            int n;
            while ((n = stream.read(piece)) != -1) {
                if (buffer.size() + n > limit) throw new IOException("Ответ поиска слишком большой");
                buffer.write(piece, 0, n);
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }
    static Hit coordinate(String query) {
        Matcher match = Pattern.compile("^\\s*([-+]?\\d{1,3}(?:[.,]\\d+)?)\\s*[,; ]\\s*([-+]?\\d{1,3}(?:[.,]\\d+)?)\\s*$").matcher(query);
        if (!match.matches()) return null;
        double lat = Double.parseDouble(match.group(1).replace(',', '.'));
        double lon = Double.parseDouble(match.group(2).replace(',', '.'));
        if (Math.abs(lat) > 85 || Math.abs(lon) > 180) return null;
        return Hit.place("Точка на карте", coordinateLabel(lat, lon), lat, lon, "place", "");
    }
    static String coordinateLabel(double latitude, double longitude) {
        return String.format(Locale.ROOT, "%.6f, %.6f", latitude, longitude);
    }
    private static String fold(String text) {
        return text.toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }
    private static String number(String input) {
        return java.text.Normalizer.normalize(input, java.text.Normalizer.Form.NFKC)
            .replaceAll("\\s+", "").toUpperCase(Locale.ROOT)
            .replace('A', 'А').replace('B', 'В').replace('C', 'С').replace('E', 'Е')
            .replace('H', 'Н').replace('K', 'К').replace('M', 'М').replace('O', 'О')
            .replace('P', 'Р').replace('T', 'Т').replace('X', 'Х').replace('Y', 'У');
    }
    record RouteQuery(String number, String type) {}
    // An endpoint or bookmark picker uses the address catalogue even when
    // its query happens to look like a public transport line number.
    static RouteQuery routeQuery(String text, boolean includeRoutes) {
        return includeRoutes ? routeQuery(text) : null;
    }

    static RouteQuery routeQuery(String text) {
        Matcher query = Pattern.compile("(?iu)^(?:(автобус|трамвай|троллейбус|авт|тб|bus|tram|trolley|маршрут)\\s*[: ]*)?№?\\s*([\\p{L}0-9./-]{1,10})$").matcher(text.trim());
        if (!query.matches()) return null;
        String value = number(query.group(2));
        if (!value.matches("(?:[А-ЯЁ]{1,2}-)?[0-9]{1,4}(?:[./-]?[А-ЯЁ0-9]{1,4})?\\.?|А\\.?")) return null;
        String prefix = query.group(1) == null ? "" : query.group(1).toLowerCase(Locale.ROOT);
        String type = switch (prefix) {
            case "автобус", "авт", "bus" -> "bus";
            case "трамвай", "tram" -> "tram";
            case "троллейбус", "тб", "trolley" -> "trolley";
            default -> "";
        };
        return new RouteQuery(value, type);
    }
    static String vehicleLabel(String type) {
        return switch (type) {
            case "tram" -> "Трамвай";
            case "trolley" -> "Троллейбус";
            default -> "Автобус";
        };
    }
    private static boolean vehicleType(String type) {
        return "bus".equals(type) || "tram".equals(type) || "trolley".equals(type);
    }
    private static boolean matches(RouteQuery query, String type, String num) {
        return vehicleType(type) && (query.type().isEmpty() || query.type().equals(type))
            && number(num).startsWith(query.number());
    }
    static List<Hit> recentRoutes(RouteQuery query,List<JSONObject> history) {
        if(query==null)return List.of();
        List<Hit> recent=new ArrayList<>();
        Set<String> shown=new HashSet<>();
        for(JSONObject row:history){
            String id=row.optString("routeId"),type=row.optString("transportType"),num=row.optString("number");
            if(!"transport".equals(row.optString("kind")) || !id.matches("[1-9][0-9]{0,15}")
                    || !matches(query,type,num) || !shown.add(type+":"+id))continue;
            recent.add(Hit.route(vehicleLabel(type)+" "+num,"Из истории",id,type,num));
        }
        return rankRoutes(recent,query);
    }

    /** Keep recent matching lines available when a partial catalogue omits
     * them, without duplicating a line supplied by the active source. */
    static List<Hit> mergeRecentRoutes(RouteQuery query,List<Hit> found,List<Hit> recent) {
        if(query==null)return found;
        List<Hit> merged=new ArrayList<>(found);
        Set<String> seen=new HashSet<>();
        for(Hit hit:found)seen.add(hit.type()+":"+hit.id());
        for(Hit hit:recent)if(seen.add(hit.type()+":"+hit.id()))merged.add(hit);
        return rankRoutes(merged,query);
    }

    private List<Hit> localRoutes(RouteQuery query) throws Exception {
        TransitPackStore pack = transit;
        if (pack == null) return Collections.emptyList();
        JSONObject record = pack.record();
        if (record == null) return Collections.emptyList();
        InputStream stream = pack.open(record.getString("version") + "/index.json");
        if (stream == null) return Collections.emptyList();
        JSONObject document = new JSONObject(read(stream, 16 * 1024 * 1024));
        JSONArray routes = document.getJSONArray("routes");
        List<Hit> result = new ArrayList<>();
        for (JSONObject route : rows(routes)) {
            String type = route.optString("type"), num = route.optString("number"), id = route.optString("id");
            if (id.matches("[1-9][0-9]{0,15}") && matches(query, type, num)) {
                result.add(Hit.route(vehicleLabel(type) + " " + num, "Пакет транспорта · Санкт-Петербург", id, type, num));
            }
        }
        return result;
    }
    private List<Hit> routes(RouteQuery query, long version) throws Exception {
        List<Hit> result;
        try { result = localRoutes(query); } catch (Exception ignored) { result = Collections.emptyList(); }
        if (!result.isEmpty()) return rankRoutes(result, query);
        boolean letter = query.number().equals("А") || query.number().equals("А.");
        if (letter && !query.type().isEmpty() && !"tram".equals(query.type())) return Collections.emptyList();
        HttpUrl url = HttpUrl.get(PORTAL + (letter ? "/api/visary/operator/route" : "/api/visary/content/search"));
        Request.Builder builder;
        if (letter) {
            builder = new Request.Builder().url(url).post(new okhttp3.FormBody.Builder().add("skip","0")
                .add("take","50").add("transportTypes","tram").add("routeShortName",query.number()).add("desc","false").build());
        } else builder = new Request.Builder().url(url.newBuilder().addQueryParameter("text", query.number()).build());
        Call call = http.newCall(builder.header("Accept", "application/json").build());
        synchronized (this) { check(version); active = call; }
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) throw new IOException("Поиск маршрутов недоступен");
            Object data = new org.json.JSONTokener(read(body.byteStream(), 2 * 1024 * 1024)).nextValue();
            JSONArray entries = data instanceof JSONArray ? (JSONArray) data :
                data instanceof JSONObject ? ((JSONObject) data).optJSONArray("Items") : null;
            result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (JSONObject row : rows(entries)) {
                String id = row.optString("Id"), num = row.optString(letter ? "ShortName" : "Title");
                if (!id.matches("[1-9][0-9]{0,15}")) continue;
                JSONObject detail = row;
                if (!letter) {
                    if (!"route".equals(row.optString("Entity"))) continue;
                    try { detail = new JSONObject(row.getString("Data")); } catch (Exception malformed) { continue; }
                }
                String type = detail.optString("TransportType");
                if (matches(query,type,num) && seen.add(type + ":" + id))
                    result.add(Hit.route(vehicleLabel(type) + " " + num, clip(detail.optString("LongName","Санкт-Петербург").replace("\"\"\"","\"").replace("\"\"","\""),160),id,type,num));
            }
            return rankRoutes(result, query);
        } finally {
            synchronized (this) { if (active == call) active = null; }
        }
    }
    private static List<Hit> rankRoutes(List<Hit> input, RouteQuery query) {
        List<Hit> result = new ArrayList<>(input);
        result.sort(Comparator.comparing((Hit hit) -> !number(hit.number).equals(query.number))
            .thenComparingInt(hit -> hit.number.length()).thenComparing(hit -> number(hit.number)));
        return new ArrayList<>(result.subList(0, Math.min(result.size(), 12)));
    }
    private List<Hit> landmarks() throws Exception {
        if (landmarks != null) return landmarks;
        List<Hit> result = new ArrayList<>();
        JSONObject metro = new JSONObject(read(context.getAssets().open("modules/metro-spb.json"), 1024 * 1024));
        for (JSONObject line : rows(metro.optJSONArray("lines"))) for (JSONObject station : rows(line.optJSONArray("stations"))) {
            JSONArray xy = station.optJSONArray("coordinates");
            if (xy != null && xy.length() == 2) result.add(Hit.place(station.optString("name"),
                "Метро · " + line.optString("name"), xy.getDouble(1), xy.getDouble(0), "metro_station", station.optString("id")));
        }
        JSONObject stops = new JSONObject(read(context.getAssets().open("modules/bus-stops-spb.json"), 1024 * 1024));
        JSONArray entries = stops.getJSONArray("stops");
        for (int i = 0; i < entries.length(); i++) {
            JSONArray stop = entries.optJSONArray(i);
            if (stop != null && stop.length() == 4) result.add(Hit.place(stop.getString(1), "Остановка · Санкт-Петербург",
                stop.getDouble(3), stop.getDouble(2), "bus_stop", stop.getString(0)));
        }
        landmarks = result;
        return result;
    }
    /** Distances refer to the station marker, not a walking route or the user's position. */
    static String stationOffset(double lat,double lon,double stationLat,double stationLon) {
        double north=(lat-stationLat)*111320;
        double east=(lon-stationLon)*111320*Math.cos(Math.toRadians(stationLat));
        double metres=Math.hypot(east,north);
        if(!Double.isFinite(metres)||metres>1200)return "";
        if(metres<10)return "Рядом с метро";
        String direction=switch(Math.floorMod((int)Math.round(Math.atan2(east,north)*4/Math.PI),8)){
            case 0 -> "к северу"; case 1 -> "к северо-востоку"; case 2 -> "к востоку";
            case 3 -> "к юго-востоку"; case 4 -> "к югу"; case 5 -> "к юго-западу";
            case 6 -> "к западу"; default -> "к северо-западу";
        };
        return Math.round(metres/5)*5+" м "+direction+" от метро";
    }

    private List<Hit> local(String query, double latitude, double longitude) throws Exception {
        String folded = fold(query);
        boolean stop = folded.matches("^(?:остановка|ост) .*");
        boolean metro = folded.matches("^(?:станция метро|ст м|метро|м) .*");
        String q = folded.replaceFirst("^(?:станция метро|ст м|метро|м|остановка|ост) ", "");
        if (q.length() < 2 || !q.matches(".*\\p{L}.*")) return Collections.emptyList();
        boolean nearby = longitude > 28.5 && longitude < 32.5 && latitude > 58.5 && latitude < 61.5;
        if (!nearby && !stop && !metro) return Collections.emptyList();
        String[] tokens = q.split(" ");
        List<Hit> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Hit hit : landmarks()) {
            if (metro && !"metro_station".equals(hit.kind) || stop && !"bus_stop".equals(hit.kind)) continue;
            String title = fold(hit.title);
            boolean match = Arrays.stream(tokens).allMatch(token -> Arrays.stream(title.split(" ")).anyMatch(word -> word.startsWith(token)));
            if (match) result.add(hit);
        }
        Hit exactMetro=result.stream().filter(hit->"metro_station".equals(hit.kind)&&fold(hit.title).equals(q))
            .min(Comparator.comparingDouble(hit->Math.hypot(hit.latitude-latitude,(hit.longitude-longitude)*.5))).orElse(null);
        double referenceLat=exactMetro==null?latitude:exactMetro.latitude;
        double referenceLon=exactMetro==null?longitude:exactMetro.longitude;
        result.sort(Comparator.comparing((Hit hit) -> !fold(hit.title).equals(q))
            .thenComparing(hit -> !fold(hit.title).startsWith(q))
            .thenComparing(hit -> !"metro_station".equals(hit.kind))
            .thenComparingDouble(hit -> Math.hypot(hit.latitude - referenceLat, (hit.longitude - referenceLon) * .5)));
        List<Hit> ranked = new ArrayList<>();
        for (Hit hit : result) {
            // Adjacent platforms can share a name and even the same 0.001°
            // bucket. Preserve distinct coordinates while removing identical
            // catalogue entries.
            String key = fold(hit.title) + hit.kind + Math.round(hit.latitude * 1_000_000)
                + ":" + Math.round(hit.longitude * 1_000_000);
            if (seen.add(key)) ranked.add(hit);
            if (ranked.size() == 8) break;
        }
        // Several street platforms often share the station name. Keep every coordinate
        // selectable and distinguish the platforms by their position around the station.
        Hit anchor=ranked.stream().filter(hit->"metro_station".equals(hit.kind)&&fold(hit.title).equals(q))
            .findFirst().orElse(null);
        if(anchor!=null)for(int i=0;i<ranked.size();i++){
            Hit stopHit=ranked.get(i);
            if(!stopHit.kind.equals("bus_stop")||!fold(stopHit.title).contains(q))continue;
            String offset=stationOffset(stopHit.latitude,stopHit.longitude,anchor.latitude,anchor.longitude);
            if(!offset.isEmpty())ranked.set(i,Hit.place(stopHit.title,offset,stopHit.latitude,stopHit.longitude,stopHit.kind,stopHit.id));
        }
        return ranked;
    }
    static boolean prioritiseTransit(String query,List<Hit> matches) {
        String q=fold(query);
        return routeQuery(query)!=null || q.matches("^(?:станция метро|ст м|метро|м|остановка|ост) .*")
            || matches.stream().anyMatch(hit->("metro_station".equals(hit.kind()) || "bus_stop".equals(hit.kind()))
                && fold(hit.title()).equals(q));
    }

    List<Hit> search(String query,double latitude,double longitude,double zoom) throws Exception {
        return query(query,latitude,longitude,zoom,true,generation(),null).hits();
    }

    synchronized long generation() { return generation; }

    record Answer(List<Hit> hits, boolean partial) {}

    Answer query(String query,double latitude,double longitude,double zoom,
                 boolean includeRoutes,long version,java.util.function.Consumer<List<Hit>> interim) throws Exception {
        check(version);
        Hit coordinates = coordinate(query);
        if (coordinates != null) return new Answer(Collections.singletonList(coordinates),false);
        RouteQuery route = routeQuery(query,includeRoutes);
        if (route != null) return new Answer(routes(route, version),false);
        List<Hit> result = new ArrayList<>();
        try { result.addAll(local(query, latitude, longitude)); } catch (Exception ignored) {}
        check(version);
        if (!result.isEmpty() && fold(query).matches("^(?:станция метро|ст м|метро|м|остановка|ост) .*"))
            return new Answer(result,false);
        // An exact local transport hit is actionable without a successful network request.
        // Only publish early when these rows will keep their position in the final list.
        if (interim != null && !result.isEmpty() && prioritiseTransit(query,result))
            interim.accept(List.copyOf(result));
        try {
            String json = addresses.search(query, 6, latitude, longitude, zoom);
            check(version);
            for (JSONObject row : rows(new JSONArray(json))) {
                String name = row.optString("name");
                double lat = row.optDouble("latitude"), lon = row.optDouble("longitude");
                if (!name.isEmpty() && Math.abs(lat) <= 85 && Math.abs(lon) <= 180)
                    result.add(Hit.place(name, row.optString("display_name"), lat, lon, "place", ""));
            }
        } catch (Exception problem) {
            check(version);
            if (result.isEmpty()) throw problem;
            return new Answer(result,true);
        }
        return new Answer(result,false);
    }
}
