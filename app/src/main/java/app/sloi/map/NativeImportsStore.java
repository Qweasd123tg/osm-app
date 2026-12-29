package app.sloi.map;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Locale;
import java.util.UUID;

/** A shared, bounded catalogue of normalized user GeoJSON. Nothing in a layer is executable. */
final class NativeImportsStore {
    static final int MAX_BYTES = 2 * 1024 * 1024, TOTAL_BYTES = 8 * 1024 * 1024;
    static final int MAX_LAYERS = 5;
    private static final Object LOCK = new Object();
    private final AtomicFile storage;

    NativeImportsStore(Context context) {
        this(context.getFilesDir());
    }

    NativeImportsStore(File filesDir) {
        storage = new AtomicFile(new File(filesDir, "native-layer-library.json"));
    }

    String list() throws IOException {
        synchronized (LOCK) { return load().toString(); }
    }

    String put(String record) throws IOException { return put(record, false); }

    String put(String record, boolean settings) throws IOException {
        return write(record, settings ? Edit.SETTINGS : Edit.INSTALL, 0);
    }

    String updatePackage(String record, int expectedRevision) throws IOException {
        return write(record, Edit.UPDATE_PACKAGE, expectedRevision);
    }

    enum Edit { INSTALL, SETTINGS, UPDATE_PACKAGE }

    private String write(String record, Edit edit, int expectedRevision) throws IOException {
        JSONObject normalized = normalize(parse(record, MAX_BYTES + 4096));
        synchronized (LOCK) {
            try {
                JSONObject state = load();
                JSONObject entry = applyEdit(state.getJSONArray("entries"), normalized, edit, expectedRevision);
                save(state);
                return entry.toString();
            } catch (JSONException invalid) { throw new IOException("Не удалось сохранить слой", invalid); }
        }
    }

    // Check again under LOCK, not just when showing the confirmation dialog. A stale
    // settings panel must not roll back an update or recreate a deleted package.
    static JSONObject applyEdit(JSONArray entries, JSONObject incoming, Edit edit, int expectedRevision)
            throws IOException, JSONException {
        String id = incoming.getString("id");
        int index = find(entries, id);
        JSONObject next = incoming;
        if (index < 0) {
            if (edit != Edit.INSTALL) throw new IOException("Слой уже удалён");
            if (entries.length() >= MAX_LAYERS) throw new IOException("Можно сохранить не больше пяти слоёв");
        } else {
            JSONObject installed = entries.getJSONObject(index);
            switch (edit) {
                case INSTALL -> {
                    if (installed.has("extension") || incoming.has("extension"))
                        throw new IOException("Такой слой уже установлен");
                }
                case SETTINGS -> {
                    if (revision(installed) != revision(incoming) || installed.has("extension") != incoming.has("extension"))
                        throw new IOException("Слой изменился. Откройте его заново");
                    copyDisplay(incoming, installed);
                    next = installed;
                }
                case UPDATE_PACKAGE -> {
                    int revision = checkUpdate(installed, incoming);
                    if (revision != expectedRevision) throw new IOException("Слой изменился. Выберите файл заново");
                    copyDisplay(installed, next);
                }
            }
        }
        entries.put(index < 0 ? entries.length() : index, next);
        return next;
    }

    static int revision(JSONObject record) {
        JSONObject metadata = record.optJSONObject("extension");
        return metadata == null ? 0 : metadata.optInt("revision", 0);
    }

    static int checkUpdate(JSONObject installed, JSONObject incoming) throws IOException {
        if (!installed.has("extension") || !incoming.has("extension") || !installed.optString("id").equals(incoming.optString("id")))
            throw new IOException("Выберите пакет с тем же идентификатором");
        int current = revision(installed);
        if (revision(incoming) == 0) throw new IOException("Такой слой уже установлен. Для обновления нужна ревизия пакета");
        if (revision(incoming) <= current) throw new IOException("Уже установлена ревизия " + current + ". Выберите более новую");
        return current;
    }

    private static void copyDisplay(JSONObject from, JSONObject to) throws JSONException {
        to.put("color", from.getString("color")).put("enabled", from.getBoolean("enabled"))
            .put("opacity", from.getDouble("opacity"));
        JSONObject source = from.optJSONObject("extension"), target = to.optJSONObject("extension");
        if (source == null || target == null) return;
        target.put("minZoom", source.getInt("minZoom"));
        JSONObject a = source.optJSONObject("filter"), b = target.optJSONObject("filter");
        if (a == null || b == null || !a.getString("property").equals(b.getString("property"))) return;
        Object x = a.get("value"), y = b.get("value");
        if (x.equals(y) || x instanceof Number n && y instanceof Number m && n.doubleValue() == m.doubleValue())
            target.put("filterEnabled", source.getBoolean("filterEnabled"));
    }

    boolean display(String json) throws IOException {
        JSONObject settings = parse(json, 4096);
        synchronized (LOCK) {
            try {
                JSONObject state = load();
                if (!state.optBoolean("migrated")) return false;
                boolean changed = false;
                JSONArray entries = state.getJSONArray("entries");
                for (int i = 0; i < entries.length(); i++) {
                    JSONObject row = entries.getJSONObject(i), control = settings.optJSONObject(row.getString("id"));
                    if (control == null) continue;
                    Object enabled = control.opt("enabled"), opacity = control.opt("opacity");
                    if (!(enabled instanceof Boolean) || !(opacity instanceof Number number)
                        || !Double.isFinite(number.doubleValue()) || number.doubleValue() < 0 || number.doubleValue() > 1) continue;
                    if (row.optBoolean("enabled") != (Boolean)enabled || row.optDouble("opacity") != number.doubleValue()) {
                        row.put("enabled", enabled).put("opacity", number.doubleValue());
                        changed = true;
                    }
                }
                if (changed) save(state);
                return true;
            } catch (JSONException failure) { throw new IOException("Не удалось изменить показ слоёв", failure); }
        }
    }

    void delete(String id) throws IOException {
        if (!validId(id)) throw new IOException("Некорректный идентификатор слоя");
        synchronized (LOCK) {
            try {
                JSONObject state = load();
                JSONArray entries = state.getJSONArray("entries");
                int row = find(entries, id);
                if (row >= 0) { entries.remove(row); save(state); }
            } catch (JSONException invalid) { throw new IOException("Не удалось удалить слой", invalid); }
        }
    }

    /** Atomically import existing IndexedDB entries once. Native additions take precedence for matching ids. */
    boolean migrate(String input) throws IOException {
        synchronized (LOCK) {
            JSONObject state = load();
            if (state.optBoolean("migrated")) return true;
            try {
                JSONArray existing = state.getJSONArray("entries");
                JSONArray legacy = parse(input, TOTAL_BYTES + 4096).getJSONArray("entries");
                if (legacy.length() > MAX_LAYERS) throw new IOException("Слишком много сохранённых слоёв");
                for (int i = 0; i < legacy.length(); i++) {
                    JSONObject entry = normalize(legacy.getJSONObject(i));
                    if (find(existing, entry.getString("id")) >= 0) continue;
                    if (existing.length() >= MAX_LAYERS) throw new IOException("Библиотека переполнена. Освободите место для переноса");
                    existing.put(entry);
                }
                state.put("migrated", true);
                save(state);
                return true;
            } catch (JSONException invalid) { throw new IOException("Не удалось перенести сохранённые слои", invalid); }
        }
    }

    private JSONObject load() throws IOException {
        try {
            JSONObject raw;
            try (FileInputStream stream = storage.openRead()) {
                raw = parse(readText(stream, TOTAL_BYTES + 4096), TOTAL_BYTES + 4096);
            } catch (FileNotFoundException absent) {
                if (storage.getBaseFile().exists()) throw absent;
                return new JSONObject().put("migrated", false).put("entries", new JSONArray());
            }
            JSONArray entries = raw.getJSONArray("entries");
            if (entries.length() > MAX_LAYERS) throw invalid();
            return raw;
        } catch (JSONException invalid) { throw new IOException("Повреждена библиотека слоёв", invalid); }
    }

    private void save(JSONObject state) throws IOException {
        byte[] data = state.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > TOTAL_BYTES) throw new IOException("Общий лимит библиотеки — 8 МиБ");
        FileOutputStream stream = storage.startWrite();
        try {
            stream.write(data);
            storage.finishWrite(stream);
        } catch (IOException failure) {
            storage.failWrite(stream);
            throw failure;
        }
    }

    private static int find(JSONArray entries, String id) {
        for (int i = 0; i < entries.length(); i++) {
            JSONObject row = entries.optJSONObject(i);
            if (row != null && id.equals(row.optString("id"))) return i;
        }
        return -1;
    }

    private static boolean validId(String id) { return id != null && id.matches("custom-[a-z0-9-]{1,60}"); }

    static JSONObject parse(String text, int limit) throws IOException {
        if (text == null || text.length() > limit || text.getBytes(StandardCharsets.UTF_8).length > limit)
            throw new IOException("Слишком большой файл JSON");
        // JSONTokener builds nested objects recursively. Bound nesting before parsing
        // even if the deep payload occurs in a property that would later be ignored.
        int depth = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == quote) quote = 0;
            } else if (c == '"') quote = c;
            else if (c == '\'' || c == '/' || c == '#') throw invalid();
            else if (c == '{' || c == '[') { if (++depth > 16) throw new IOException("Слишком вложенный JSON"); }
            else if (c == '}' || c == ']') { if (--depth < 0) throw invalid(); }
        }
        if (depth != 0 || quote != 0) throw invalid();
        try {
            JSONTokener tokenizer = new JSONTokener(text.startsWith("\uFEFF") ? text.substring(1) : text);
            Object value = tokenizer.nextValue();
            if (!(value instanceof JSONObject object) || tokenizer.nextClean() != 0) throw invalid();
            return object;
        } catch (JSONException malformed) { throw new IOException("Ошибка синтаксиса JSON", malformed); }
    }

    static String readText(InputStream input, int length) throws IOException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = input.read(buffer)) != -1) {
            if (result.size() + read > length) throw new IOException("Слишком большой файл JSON");
            result.write(buffer, 0, read);
        }
        return result.toString(StandardCharsets.UTF_8.name());
    }

    static JSONObject importFile(String filename, String text) throws IOException {
        JSONObject raw = parse(text, MAX_BYTES);
        try {
            JSONObject record = new JSONObject().put("color", "#7856bd").put("enabled", true).put("opacity", .7);
            if ("SloiDataExtension".equals(raw.optString("type")) || filename.toLowerCase(Locale.ROOT).endsWith(".sloi.json")) {
                if (!"SloiDataExtension".equals(raw.optString("type")) || !(raw.opt("version") instanceof Number version)
                    || version.doubleValue() != 1) throw invalid();
                String packageId = raw.getString("id");
                JSONObject style = raw.optJSONObject("style");
                JSONObject filter = raw.optJSONObject("filter");
                if (raw.has("style") && style == null || raw.has("filter") && filter == null) throw invalid();
                JSONObject metadata = new JSONObject().put("id", packageId).put("description", raw.opt("description"))
                    .put("attribution", raw.get("attribution")).put("license", raw.opt("license"))
                    .put("revision", raw.opt("revision"))
                    .put("minZoom", style == null || style.isNull("minZoom") ? 13 : style.get("minZoom"))
                    .put("filterEnabled", filter == null || filter.isNull("enabled") ? false : filter.get("enabled"));
                if (filter != null) metadata.put("filter", filter);
                record.put("id", "custom-extension-" + packageId).put("name", raw.get("name"))
                    .put("data", raw.getJSONObject("data")).put("extension", metadata).put("opacity", .95);
                if (style != null) record.put("color", style.optString("color", "#7856bd"));
            } else {
                String name = filename.replaceFirst("(?i)\\.(geojson|json)$", "").trim();
                if (name.isEmpty()) name = "Мой слой";
                record.put("id", "custom-" + UUID.randomUUID()).put("name", name.substring(0, Math.min(name.length(), 60)))
                    .put("data", raw);
            }
            return normalize(record);
        } catch (JSONException invalid) { throw new IOException("Некорректный пакет данных", invalid); }
    }

    static JSONObject normalize(JSONObject record) throws IOException {
        try {
            String id = record.getString("id"), name = text(record.get("name"), 60, true);
            String color = record.getString("color").toLowerCase(Locale.ROOT);
            if (!validId(id) || !color.matches("#[0-9a-f]{6}")) throw invalid();
            JSONObject data = record.getJSONObject("data");
            JSONArray source;
            if ("FeatureCollection".equals(data.optString("type"))) source = data.getJSONArray("features");
            else if ("Feature".equals(data.optString("type"))) source = new JSONArray().put(data);
            else source = new JSONArray().put(new JSONObject().put("type", "Feature").put("geometry", data));
            if (source.length() == 0 || source.length() > 5000) throw invalid();
            JSONArray features = new JSONArray();
            Counter counter = new Counter();
            for (int i = 0; i < source.length(); i++) {
                JSONObject feature = source.getJSONObject(i);
                if (!"Feature".equals(feature.optString("type"))) throw invalid();
                JSONObject safe = new JSONObject().put("type", "Feature")
                    .put("geometry", geometry(feature.getJSONObject("geometry"), counter))
                    .put("properties", properties(feature.optJSONObject("properties")));
                Object featureId = feature.opt("id");
                if (featureId instanceof String value && value.length() <= 128 || numeric(featureId)) safe.put("id", featureId);
                features.put(safe);
            }
            JSONObject normalized = new JSONObject().put("id", id).put("name", name).put("color", color)
                .put("data", new JSONObject().put("type", "FeatureCollection").put("features", features))
                .put("bounds", new JSONArray().put(new JSONArray().put(counter.west).put(counter.south))
                    .put(new JSONArray().put(counter.east).put(counter.north)))
                .put("featureCount", features.length()).put("enabled", record.optBoolean("enabled", true))
                .put("opacity", Math.max(0, Math.min(1, record.optDouble("opacity", .7))));
            if (record.has("extension")) normalized.put("extension", extension(id, record.getJSONObject("extension")));
            if (normalized.toString().getBytes(StandardCharsets.UTF_8).length > MAX_BYTES + 4096)
                throw new IOException("Локальный слой превышает размер 2 МиБ");
            return normalized;
        } catch (JSONException malformed) { throw new IOException("Некорректный GeoJSON", malformed); }
    }

    private static JSONObject extension(String storageId, JSONObject payload) throws JSONException, IOException {
        String id = payload.getString("id");
        if (!id.matches("[a-z](?:[a-z0-9-]{0,42}[a-z0-9])?") || !storageId.equals("custom-extension-" + id)) throw invalid();
        Object zoom = payload.opt("minZoom"), enabled = payload.opt("filterEnabled");
        if (!(zoom instanceof Number number) || number.doubleValue() != number.intValue() || number.intValue() < 0 || number.intValue() > 19
            || !(enabled instanceof Boolean)) throw invalid();
        String license = text(payload.has("license") ? payload.get("license") : "", 120, false);
        if (payload.has("revision") && license.isEmpty()) throw new IOException("Для пакета с ревизией укажите лицензию");
        JSONObject result = new JSONObject().put("id", id).put("attribution", text(payload.get("attribution"), 180, true))
            .put("description", text(payload.has("description") ? payload.get("description") : "", 400, false))
            .put("license", license)
            .put("minZoom", number.intValue()).put("filterEnabled", enabled);
        if (payload.has("revision")) {
            if (!(payload.opt("revision") instanceof Number revision) || revision.intValue() < 1
                    || revision.doubleValue() != revision.intValue()) throw new IOException("Ревизия должна быть целым числом от 1 до 2147483647");
            result.put("revision", revision.intValue());
        }
        if (payload.has("filter")) {
            JSONObject filter = payload.getJSONObject("filter");
            String property = filter.getString("property");
            Object value = filter.opt("value");
            if (!property.matches("[\\p{L}][\\p{L}\\p{N}_.:-]{0,63}") || "constructor".equals(property)
                || "prototype".equals(property) || !simple(value, 200)) throw invalid();
            result.put("filter", new JSONObject().put("property", property).put("value", value)
                .put("label", text(filter.get("label"), 80, true)));
        } else if (Boolean.TRUE.equals(enabled)) throw invalid();
        return result;
    }

    private static String text(Object source, int limit, boolean required) throws IOException {
        if (!(source instanceof String value)) throw invalid();
        String cleaned = value.trim().replaceAll("\\s+", " ");
        if (cleaned.length() > limit || required && cleaned.isEmpty()) throw invalid();
        return cleaned;
    }

    private static boolean numeric(Object value) {
        return value instanceof Number n && Double.isFinite(n.doubleValue()) && Math.abs(n.doubleValue()) <= 1e12;
    }

    private static boolean simple(Object value, int limit) {
        return value instanceof String text && text.length() <= limit || value instanceof Boolean || numeric(value);
    }

    private static JSONObject properties(JSONObject raw) throws JSONException {
        JSONObject result = new JSONObject();
        if (raw == null) return result;
        Iterator<String> keys = raw.keys();
        while (keys.hasNext() && result.length() < 64) {
            String key = keys.next();
            if (key.isEmpty() || key.length() > 64 || key.matches(".*[\\p{Cntrl}].*")
                || "__proto__".equals(key) || "constructor".equals(key) || "prototype".equals(key)) continue;
            Object value = raw.opt(key);
            if (value instanceof String text) {
                int limit = "name".equals(key) ? 200 : 512;
                result.put(key, text.substring(0, Math.min(text.length(), limit)));
            } else if (numeric(value) || value instanceof Boolean) result.put(key, value);
        }
        return result;
    }

    private static class Counter {
        int points;
        double west = 180, south = 90, east = -180, north = -90;
    }

    private static JSONObject geometry(JSONObject geometry, Counter counter) throws JSONException, IOException {
        String type = geometry.getString("type");
        JSONArray coords = geometry.getJSONArray("coordinates"), safe;
        switch (type) {
            case "Point" -> safe = point(coords, counter);
            case "MultiPoint" -> safe = line(coords, counter, 1, false);
            case "LineString" -> safe = line(coords, counter, 2, false);
            case "MultiLineString" -> {
                requireNonEmpty(coords);
                safe = new JSONArray();
                for (int j = 0; j < coords.length(); j++) safe.put(line(coords.getJSONArray(j), counter, 2, false));
            }
            case "Polygon" -> safe = polygon(coords, counter);
            case "MultiPolygon" -> {
                requireNonEmpty(coords);
                safe = new JSONArray();
                for (int j = 0; j < coords.length(); j++) safe.put(polygon(coords.getJSONArray(j), counter));
            }
            default -> throw invalid();
        }
        return new JSONObject().put("type", type).put("coordinates", safe);
    }

    private static void requireNonEmpty(JSONArray coords) throws IOException {
        if (coords.length() == 0) throw invalid();
    }

    private static JSONArray polygon(JSONArray rings, Counter counter) throws JSONException, IOException {
        requireNonEmpty(rings);
        JSONArray result = new JSONArray();
        for (int i = 0; i < rings.length(); i++) result.put(line(rings.getJSONArray(i), counter, 4, true));
        return result;
    }

    private static JSONArray line(JSONArray coordinates, Counter counter, int minimum, boolean ring) throws JSONException, IOException {
        if (coordinates.length() < minimum) throw invalid();
        JSONArray result = new JSONArray();
        for (int i = 0; i < coordinates.length(); i++) result.put(point(coordinates.getJSONArray(i), counter));
        if (ring) {
            JSONArray first = result.getJSONArray(0), last = result.getJSONArray(result.length() - 1);
            if (first.getDouble(0) != last.getDouble(0) || first.getDouble(1) != last.getDouble(1)) throw invalid();
        }
        return result;
    }

    private static JSONArray point(JSONArray value, Counter counter) throws JSONException, IOException {
        if (value.length() < 2 || !(value.get(0) instanceof Number) || !(value.get(1) instanceof Number)) throw invalid();
        double lon = value.getDouble(0), lat = value.getDouble(1);
        if (!(lon >= -180 && lon <= 180 && lat >= -85 && lat <= 85) || ++counter.points > 50_000) throw invalid();
        counter.west = Math.min(counter.west, lon); counter.east = Math.max(counter.east, lon);
        counter.south = Math.min(counter.south, lat); counter.north = Math.max(counter.north, lat);
        return new JSONArray().put(lon).put(lat);
    }

    private static IOException invalid() { return new IOException("Некорректные данные слоя"); }
}
