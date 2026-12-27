package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Bounded, durable state for bundled extensions; never an arbitrary preference bridge. */
public final class ExtensionStateStore {
    public static final String MODULES_KEY = "sloi-modules-state";
    public static final String PRESETS_KEY = "sloi-transport-presets";
    public static final String PLACES_KEY = "sloi-saved-places";
    public static final String JOURNEYS_KEY = "sloi-saved-journeys";
    public static final String ROUTE_MODE_KEY = "sloi-route-mode";
    public static final String HISTORY_KEY = "sloi-search-history";
    public static final String LAYER_DISTANCES_KEY = "sloi-layer-distances";
    public static final String SKATE_KEY = "sloi-skate-segments";
    public static final String WIND_FORECAST_KEY = "sloi-wind-forecast";
    public static final int SKATE_MAX_BYTES = 512 * 1024;
    public static final int WIND_FORECAST_MAX_BYTES = 32 * 1024;
    public static final int HISTORY_MAX_BYTES = 64 * 1024;
    public static final int LAYER_DISTANCES_MAX_BYTES = 4096;
    public static final int JOURNEYS_MAX_BYTES = 192 * 1024;
    public static final int PLACES_MAX_BYTES = 256 * 1024;
    public static final int MODULES_MAX_BYTES = 512 * 1024;
    public static final int PRESETS_MAX_BYTES = 64 * 1024;
    private static final Pattern MAP_COLOR = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final Pattern LAYER_DISTANCE_ID = Pattern.compile("[a-z][a-z0-9-]{0,79}");
    private static final Pattern WIND_FORECAST_JSON_TOKEN = Pattern.compile(
            "[ \\t\\r\\n]++|\"(?:[^\"\\\\\\x00-\\x1f]++|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*+\""
            + "|-?(?:0|[1-9][0-9]*+)(?:\\.[0-9]++)?(?:[eE][+-]?[0-9]++)?(?![0-9.eE+-])"
            + "|null|[{}\\[\\]:]|,(?![ \\t\\r\\n]*+[}\\]])");
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    public interface Backend {
        String read(String key);
        /** Returns true only after the value has been committed to disk. */
        boolean write(String key, String value);
    }

    private final Backend backend;
    // Android can keep several activities (and bridges) in one process.
    private static final Object WRITE_LOCK = new Object();

    public ExtensionStateStore(Backend backend) {
        if (backend == null) throw new IllegalArgumentException("Хранилище не задано");
        this.backend = backend;
    }

    public synchronized String read(String key) {
        try {
            limit(key);
            String value = backend.read(key);
            if (value == null) return null;
            validate(key, value);
            return value;
        } catch (RuntimeException error) { return null; }
    }

    public synchronized boolean write(String key, String value) {
        try {
            validate(key, value);
            synchronized (WRITE_LOCK) {
                return backend.write(key, value);
            }
        } catch (RuntimeException error) { return false; }
    }

    /** 1 = persisted, 0 = stale snapshot, -1 = invalid or write failure. */
    public int compareAndSet(String key, String expected, String value) {
        try {
            validate(key, value);
            synchronized (WRITE_LOCK) {
                if (!java.util.Objects.equals(backend.read(key), expected)) return 0;
                return backend.write(key, value) ? 1 : -1;
            }
        } catch (RuntimeException error) { return -1; }
    }

    private static int limit(String key) {
        if (MODULES_KEY.equals(key)) return MODULES_MAX_BYTES;
        if (PRESETS_KEY.equals(key)) return PRESETS_MAX_BYTES;
        if (PLACES_KEY.equals(key)) return PLACES_MAX_BYTES;
        if (JOURNEYS_KEY.equals(key)) return JOURNEYS_MAX_BYTES;
        if (ROUTE_MODE_KEY.equals(key)) return 7;
        if (HISTORY_KEY.equals(key)) return HISTORY_MAX_BYTES;
        if (LAYER_DISTANCES_KEY.equals(key)) return LAYER_DISTANCES_MAX_BYTES;
        if (SKATE_KEY.equals(key)) return SKATE_MAX_BYTES;
        if (WIND_FORECAST_KEY.equals(key)) return WIND_FORECAST_MAX_BYTES;
        throw new IllegalArgumentException("Неизвестное хранилище расширений");
    }

    /** Native bounds/structure check. Domain rules remain with each JS module. */
    public static void validate(String key, String value) {
        int maxBytes = limit(key);
        if (value == null || value.length() > maxBytes
                || value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException("Превышен размер состояния расширений");
        }
        // Keep the legacy WebView wire formats so existing history can be
        // imported once. The route preference never contains points or GPS.
        if (ROUTE_MODE_KEY.equals(key)) {
            if (!Arrays.asList("walk", "bicycle", "transit").contains(value)) {
                throw new IllegalArgumentException("Неизвестный способ передвижения");
            }
            return;
        }
        try {
            int windFields = WIND_FORECAST_KEY.equals(key) ? countWindForecastFields(value) : 0;
            JSONTokener parser = new JSONTokener(value);
            Object parsed = parser.nextValue();
            if (parser.nextClean() != 0) throw new IllegalArgumentException();
            if (HISTORY_KEY.equals(key)) {
                if (!(parsed instanceof JSONArray)) throw new IllegalArgumentException();
                validateHistory((JSONArray) parsed);
                return;
            }
            if (!(parsed instanceof JSONObject)) throw new IllegalArgumentException();
            JSONObject root = (JSONObject) parsed;
            Object version = root.opt("version");
            if (!(version instanceof Number) || ((Number) version).doubleValue() != 1) throw new IllegalArgumentException();
            if (MODULES_KEY.equals(key)) validateModules(root);
            else if (PLACES_KEY.equals(key)) validatePlaces(root);
            else if (JOURNEYS_KEY.equals(key)) validateJourneys(root);
            else if (LAYER_DISTANCES_KEY.equals(key)) validateLayerDistances(root);
            else if (SKATE_KEY.equals(key)) validateSkate(root);
            else if (WIND_FORECAST_KEY.equals(key)) validateWindForecast(root, windFields);
            else validatePresets(root);
        } catch (Exception error) {
            throw new IllegalArgumentException("Повреждено состояние расширений", error);
        }
    }

    private static void validateModules(JSONObject root) {
        Object value = root.opt("modules");
        if (!(value instanceof JSONObject)) throw new IllegalArgumentException();
        JSONObject modules = (JSONObject) value;
        if (modules.length() > 128) throw new IllegalArgumentException();
        for (java.util.Iterator<String> ids = modules.keys(); ids.hasNext();) {
            String id = ids.next();
            if (!id.matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException();
            Object entry = modules.opt(id);
            if (!(entry instanceof JSONObject)) throw new IllegalArgumentException();
            JSONObject module = (JSONObject) entry;
            if (!(module.opt("enabled") instanceof Boolean) || !(module.opt("settings") instanceof JSONObject)) throw new IllegalArgumentException();
            JSONObject settings = (JSONObject) module.opt("settings");
            for (java.util.Iterator<String> names = settings.keys(); names.hasNext();) {
                String setting = names.next();
                Object item = settings.opt(setting);
                if (item != JSONObject.NULL && !(item instanceof String) && !(item instanceof Number) && !(item instanceof Boolean)) throw new IllegalArgumentException();
            }
        }
    }

    private static void validateSkate(JSONObject root) {
        JSONArray segments = boundedArray(root, "segments", 256);
        HashSet<String> ids = new HashSet<>();
        for (int i = 0; i < segments.length(); i++) {
            JSONObject segment = segments.optJSONObject(i);
            validateId(segment, ids, 64);
            if (!Arrays.asList("sidewalk", "road").contains(segment.opt("kind"))
                    || !Arrays.asList("smooth", "rough", "bad").contains(segment.opt("quality"))
                    || !(segment.opt("updatedAt") instanceof Number)
                    || !(segment.optDouble("updatedAt") >= 0 && segment.optDouble("updatedAt") <= 9007199254740991L)
                    || segment.optDouble("updatedAt") != Math.rint(segment.optDouble("updatedAt"))) {
                throw new IllegalArgumentException();
            }
            validateText(segment, "note", 180, true);
            JSONArray points = boundedArray(segment, "points", 128);
            if (points.length() < 2) throw new IllegalArgumentException();
            for (int j = 0; j < points.length(); j++) {
                JSONArray point = points.optJSONArray(j);
                if (point == null || point.length() != 2 || !(point.opt(0) instanceof Number)
                        || !(point.opt(1) instanceof Number) || !(Math.abs(point.optDouble(0)) <= 180)
                        || !(Math.abs(point.optDouble(1)) <= 85)) throw new IllegalArgumentException();
            }
        }
    }

    private static void validateLayerDistances(JSONObject root) {
        JSONObject ranges = root.optJSONObject("ranges");
        if (root.length() != 2 || ranges == null || ranges.length() > 32) throw new IllegalArgumentException();
        for (java.util.Iterator<String> ids = ranges.keys(); ids.hasNext();) {
            String id = ids.next();
            Object value = ranges.opt(id);
            if (!LAYER_DISTANCE_ID.matcher(id).matches() || !(value instanceof Number)) throw new IllegalArgumentException();
            double distance = ((Number) value).doubleValue();
            if (distance < -1 || distance > 100000 || distance != Math.rint(distance)) throw new IllegalArgumentException();
        }
    }

    // Android's JSONTokener accepts non-JSON tokens. Bound nesting before it parses recursively.
    private static int countWindForecastFields(String value) {
        Matcher tokens = WIND_FORECAST_JSON_TOKEN.matcher(value);
        int position = 0;
        int depth = 0;
        int fields = 0;
        while (position < value.length()) {
            tokens.region(position, value.length());
            if (!tokens.lookingAt()) throw new IllegalArgumentException();
            switch (value.charAt(position)) {
                case '{', '[' -> {
                    if (++depth > 5) throw new IllegalArgumentException();
                }
                case '}', ']' -> depth--;
                case ':' -> fields++;
            }
            position = tokens.end();
        }
        return fields;
    }

    private static void validateWindForecast(JSONObject root, int fields) {
        if (root.length() != 2) throw new IllegalArgumentException();
        JSONArray entries = boundedArray(root, "entries", 6);
        int parsedFields = root.length();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) throw new IllegalArgumentException();
            boolean hasTimezone = entry.has("timezone");
            if (entry.length() != (hasTimezone ? 7 : 6)) throw new IllegalArgumentException();
            if (hasTimezone) validateText(entry, "timezone", 64, true);
            validateWindNumber(entry.opt("lng"), -180, 180);
            validateWindNumber(entry.opt("lat"), -85.1, 85.1);
            validateWindInteger(entry.opt("offset"), -43200, 50400);
            validateWindInteger(entry.opt("saved"), 0, MAX_SAFE_INTEGER);
            validateWindReading(entry.optJSONObject("current"));
            JSONArray hourly = boundedArray(entry, "hourly", 25);
            for (int j = 0; j < hourly.length(); j++) validateWindReading(hourly.optJSONObject(j));
            parsedFields += entry.length() + 4 * (1 + hourly.length());
        }
        // Duplicate keys can be collapsed by JSONTokener.
        if (parsedFields != fields) throw new IllegalArgumentException();
    }

    private static void validateWindReading(JSONObject reading) {
        if (reading == null || reading.length() != 4) throw new IllegalArgumentException();
        validateWindInteger(reading.opt("time"), 0, MAX_SAFE_INTEGER);
        validateWindNumber(reading.opt("speed"), 0, 140);
        validateWindNumber(reading.opt("from"), 0, 360);
        Object gust = reading.opt("gust");
        if (gust != JSONObject.NULL) validateWindNumber(gust, 0, 180);
    }

    private static double validateWindNumber(Object value, double minimum, double maximum) {
        if (!(value instanceof Number)) throw new IllegalArgumentException();
        double number = ((Number) value).doubleValue();
        if (!(number >= minimum && number <= maximum)) throw new IllegalArgumentException();
        return number;
    }

    private static void validateWindInteger(Object value, long minimum, long maximum) {
        double number = validateWindNumber(value, minimum, maximum);
        if (number != Math.rint(number)) throw new IllegalArgumentException();
    }

    private static JSONArray boundedArray(JSONObject root, String key, int limit) {
        JSONArray items = root.optJSONArray(key);
        if (items == null || items.length() > limit) throw new IllegalArgumentException();
        return items;
    }

    private static void validateId(JSONObject item, HashSet<String> ids, int limit) {
        if (item == null || !(item.opt("id") instanceof String)
                || item.optString("id").length() > limit || !item.optString("id").matches("[a-zA-Z0-9_-]+") || !ids.add(item.optString("id"))) {
            throw new IllegalArgumentException();
        }
    }

    private static void validateText(JSONObject item, String key, int limit, boolean allowEmpty) {
        Object value = item.opt(key);
        if (!(value instanceof String) || ((String) value).length() > limit
                || (!allowEmpty && ((String) value).trim().isEmpty())) throw new IllegalArgumentException();
    }

    private static void validateCoordinates(JSONObject point) {
        if (point == null || !(point.opt("latitude") instanceof Number) || !(Math.abs(point.optDouble("latitude")) <= 85)
                || !(point.opt("longitude") instanceof Number) || !(Math.abs(point.optDouble("longitude")) <= 180)) {
            throw new IllegalArgumentException();
        }
    }

    private static void validateHistory(JSONArray entries) {
        if (entries.length() > 30) throw new IllegalArgumentException();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            if (entry == null) throw new IllegalArgumentException();
            validateText(entry, "query", 160, false);
            validateText(entry, "title", 160, false);
            String kind = entry.optString("kind");
            int fields = 3;
            if ("place".equals(kind)) {
                validateCoordinates(entry);
                fields += 2;
                if (entry.has("placeKind")) {
                    if (!Arrays.asList("metro_station", "bus_stop").contains(entry.opt("placeKind"))) {
                        throw new IllegalArgumentException();
                    }
                    fields++;
                    if (entry.has("placeId")) {
                        validateText(entry, "placeId", 160, true);
                        fields++;
                    }
                }
            } else if ("transport".equals(kind)) {
                if (entry.has("transportType")) {
                    if (!Arrays.asList("bus", "tram", "trolley").contains(entry.opt("transportType"))) {
                        throw new IllegalArgumentException();
                    }
                    fields++;
                }
                if (entry.has("routeId")) {
                    validateText(entry, "routeId", 12, false);
                    validateText(entry, "number", 12, false);
                    if (!entry.optString("routeId").matches("[0-9]+")) throw new IllegalArgumentException();
                    fields += 2;
                    if (entry.has("stopId")) {
                        validateText(entry, "stopId", 16, false);
                        if (!entry.optString("stopId").matches("[1-9][0-9]*")) throw new IllegalArgumentException();
                        fields++;
                    }
                    if (entry.has("direction")) {
                        Object direction = entry.opt("direction");
                        if (!(direction instanceof Number) || !Arrays.asList(1.0, 2.0).contains(((Number) direction).doubleValue())) {
                            throw new IllegalArgumentException();
                        }
                        fields++;
                    }
                }
            } else if (!"query".equals(kind)) throw new IllegalArgumentException();
            if (entry.length() != fields) throw new IllegalArgumentException();
        }
    }

    private static void validatePlaces(JSONObject root) {
        // Older v1 collections can omit categories, pins and map settings.
        if (root.has("mapEnabled") && !(root.opt("mapEnabled") instanceof Boolean)) throw new IllegalArgumentException();
        if (root.has("uncategorized")) validatePlaceMapPreferences(root.optJSONObject("uncategorized"));
        HashSet<String> categories = new HashSet<>();
        if (root.has("categories")) {
            JSONArray groups = boundedArray(root, "categories", 200);
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                validateId(group, categories, 48);
                validateText(group, "name", 48, false);
                validatePlaceMapPreferences(group);
            }
        }
        JSONArray places = boundedArray(root, "places", 200);
        HashSet<String> ids = new HashSet<>();
        HashSet<String> roles = new HashSet<>();
        for (int i = 0; i < places.length(); i++) {
            JSONObject place = places.optJSONObject(i);
            validateId(place, ids, 48);
            validateText(place, "name", 80, false);
            validateText(place, "address", 240, true);
            validateCoordinates(place);
            if (place.has("marker")) validateMarker(place.optJSONObject("marker"));
            if (place.has("pinned") && !(place.opt("pinned") instanceof Boolean)) throw new IllegalArgumentException();
            if (place.has("categoryId")) {
                Object category = place.opt("categoryId");
                if (!"".equals(category) && !categories.contains(category)) throw new IllegalArgumentException();
            }
            String role = place.optString("role");
            if (!"favorite".equals(role) && (!("home".equals(role) || "work".equals(role)) || !roles.add(role))) {
                throw new IllegalArgumentException();
            }
        }
    }

    private static void validateMarker(JSONObject marker) {
        if (marker == null || marker.length() > 3) throw new IllegalArgumentException();
        for (java.util.Iterator<String> keys = marker.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = marker.opt(key);
            if (!(value instanceof String)) throw new IllegalArgumentException();
            String text = (String) value;
            switch (key) {
                case "color":
                    if (!MAP_COLOR.matcher(text).matches()) throw new IllegalArgumentException();
                    break;
                case "icon":
                    if (!Arrays.asList("home", "work", "favorite", "star", "pin", "restaurant", "local_cafe",
                            "shopping_cart", "school", "park", "local_hospital", "sports_soccer", "train",
                            "bus", "bicycle", "hotel", "local_gas_station").contains(text)) throw new IllegalArgumentException();
                    break;
                case "text":
                    if (text.isEmpty() || text.length() > 128
                            || text.matches("(?s).*[\\p{Cc}\\p{Cs}\\u202a-\\u202e\\u2066-\\u2069\\u200b\\ufeff].*"))
                        throw new IllegalArgumentException();
                    break;
                default: throw new IllegalArgumentException();
            }
        }
    }

    private static void validatePlaceMapPreferences(JSONObject settings) {
        if (settings == null) throw new IllegalArgumentException();
        if (settings.has("visible") && !(settings.opt("visible") instanceof Boolean)) throw new IllegalArgumentException();
        if (settings.has("color")) {
            Object color = settings.opt("color");
            if (!(color instanceof String) || !MAP_COLOR.matcher((String) color).matches()) throw new IllegalArgumentException();
        }
    }

    private static void validateEndpoint(JSONObject point) {
        validateCoordinates(point);
        validateText(point, "name", 160, false);
        if (point.length() != 3) throw new IllegalArgumentException();
    }

    private static void validateJourneys(JSONObject root) {
        // Save requests only. Geometry, a previous GPS fix and schedule results
        // are not part of the bookmark; null means a fresh start location.
        JSONArray journeys = root.optJSONArray("journeys");
        if (journeys == null || root.length() != 2) throw new IllegalArgumentException();
        HashSet<String> ids = new HashSet<>();
        for (int i = 0; i < journeys.length(); i++) {
            JSONObject item = journeys.optJSONObject(i);
            validateId(item, ids, 64);
            validateText(item, "name", 100, false);
            // Categories live in a separate snapshot. JS clears dangling links.
            if (item.length() != (item.has("marker") ? 9 : 8) || !(item.opt("pinned") instanceof Boolean)
                    || !(item.opt("categoryId") instanceof String)
                    || !item.optString("categoryId").matches("[a-zA-Z0-9_-]{0,64}")
                    || !Arrays.asList("walk", "bicycle", "transit").contains(item.opt("mode"))) {
                throw new IllegalArgumentException();
            }
            if (item.has("marker")) validateMarker(item.optJSONObject("marker"));
            if (item.opt("from") != JSONObject.NULL) validateEndpoint(item.optJSONObject("from"));
            validateEndpoint(item.optJSONObject("to"));
            JSONObject preferences = item.optJSONObject("preferences");
            // Original v1 bookmarks omit localOnly. Only a transit request may
            // carry that additional preference, never a timetable or geometry.
            if (preferences == null || !(preferences.opt("directOnly") instanceof Boolean)
                    || !Arrays.asList("recommended", "walk", "transfers", "duration").contains(preferences.opt("sort"))) {
                throw new IllegalArgumentException();
            }
            boolean hasLocalMode = preferences.has("localOnly");
            if (preferences.length() != (hasLocalMode ? 4 : 3)
                    || (hasLocalMode && (!"transit".equals(item.opt("mode"))
                    || !(preferences.opt("localOnly") instanceof Boolean)))) {
                throw new IllegalArgumentException();
            }
            JSONArray types = boundedArray(preferences, "transportTypes", 4);
            if (types.length() == 0) throw new IllegalArgumentException();
            HashSet<String> selected = new HashSet<>();
            for (int j = 0; j < types.length(); j++) {
                Object type = types.opt(j);
                if (!Arrays.asList("bus", "tram", "trolley", "subway").contains(type)
                        || !selected.add((String) type)) throw new IllegalArgumentException();
            }
        }
    }

    private static void validatePresets(JSONObject root) {
        Object value = root.opt("presets");
        if (!(value instanceof JSONArray) || ((JSONArray) value).length() > 20 || !root.has("activeId")) throw new IllegalArgumentException();
        Object active = root.opt("activeId");
        if (active != JSONObject.NULL && !(active instanceof String)) throw new IllegalArgumentException();
        JSONArray presets = (JSONArray) value;
        for (int index = 0; index < presets.length(); index++) {
            Object entry = presets.opt(index);
            if (!(entry instanceof JSONObject)) throw new IllegalArgumentException();
            JSONObject preset = (JSONObject) entry;
            if (!(preset.opt("id") instanceof String) || !(preset.opt("name") instanceof String)
                    || !(preset.opt("routes") instanceof JSONArray)) throw new IllegalArgumentException();
            int count = ((JSONArray) preset.opt("routes")).length();
            if (count < 1 || count > 20) throw new IllegalArgumentException();
        }
    }
}
