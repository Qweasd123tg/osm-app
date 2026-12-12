package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;

/** Bounded, durable state for bundled extensions; never an arbitrary preference bridge. */
public final class ExtensionStateStore {
    public static final String MODULES_KEY = "sloi-modules-state";
    public static final String PRESETS_KEY = "sloi-transport-presets";
    public static final String PLACES_KEY = "sloi-saved-places";
    public static final String JOURNEYS_KEY = "sloi-saved-journeys";
    public static final int JOURNEYS_MAX_BYTES = 192 * 1024;
    public static final int PLACES_MAX_BYTES = 256 * 1024;
    public static final int MODULES_MAX_BYTES = 512 * 1024;
    public static final int PRESETS_MAX_BYTES = 64 * 1024;

    public interface Backend {
        String read(String key);
        /** Returns true only after the value has been committed to disk. */
        boolean write(String key, String value);
    }

    private final Backend backend;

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
            return backend.write(key, value);
        } catch (RuntimeException error) { return false; }
    }

    private static int limit(String key) {
        if (MODULES_KEY.equals(key)) return MODULES_MAX_BYTES;
        if (PRESETS_KEY.equals(key)) return PRESETS_MAX_BYTES;
        if (PLACES_KEY.equals(key)) return PLACES_MAX_BYTES;
        if (JOURNEYS_KEY.equals(key)) return JOURNEYS_MAX_BYTES;
        throw new IllegalArgumentException("Неизвестное хранилище расширений");
    }

    /** Native bounds/structure check. Domain rules remain with each JS module. */
    public static void validate(String key, String value) {
        int maxBytes = limit(key);
        if (value == null || value.length() > maxBytes
                || value.getBytes(StandardCharsets.UTF_8).length > maxBytes) {
            throw new IllegalArgumentException("Превышен размер состояния расширений");
        }
        try {
            JSONTokener parser = new JSONTokener(value);
            Object parsed = parser.nextValue();
            if (!(parsed instanceof JSONObject) || parser.nextClean() != 0) throw new IllegalArgumentException();
            JSONObject root = (JSONObject) parsed;
            Object version = root.opt("version");
            if (!(version instanceof Number) || ((Number) version).doubleValue() != 1) throw new IllegalArgumentException();
            if (MODULES_KEY.equals(key)) validateModules(root);
            else if (PLACES_KEY.equals(key)) validatePlaces(root);
            else if (JOURNEYS_KEY.equals(key)) validateJourneys(root);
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

    private static void validatePlaces(JSONObject root) {
        // Older v1 collections have no categories, category references or pins.
        HashSet<String> categories = new HashSet<>();
        if (root.has("categories")) {
            JSONArray groups = boundedArray(root, "categories", 200);
            for (int i = 0; i < groups.length(); i++) {
                JSONObject group = groups.optJSONObject(i);
                validateId(group, categories, 48);
                validateText(group, "name", 48, false);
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
            if (item.length() != 8 || !(item.opt("pinned") instanceof Boolean)
                    || !(item.opt("categoryId") instanceof String)
                    || !item.optString("categoryId").matches("[a-zA-Z0-9_-]{0,64}")
                    || !Arrays.asList("walk", "bicycle", "transit").contains(item.opt("mode"))) {
                throw new IllegalArgumentException();
            }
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
