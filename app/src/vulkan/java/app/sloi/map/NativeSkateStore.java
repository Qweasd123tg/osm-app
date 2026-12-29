package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.math.BigDecimal;
import java.util.Iterator;
import java.util.UUID;

/** Edits one saved surface assessment against the record opened in the editor. */
final class NativeSkateStore {
    enum Result { SAVED, CONFLICT, FAILED }

    private static final String KEY = ExtensionStateStore.SKATE_KEY;
    private final ExtensionStateStore storage;

    NativeSkateStore(ExtensionStateStore storage) {
        this.storage = storage;
    }

    Result persist(JSONObject expected, JSONObject replacement) {
        if (expected == null && replacement == null) return Result.FAILED;
        try {
            // Validate and detach the editor's objects before attempting any write.
            expected = checked(expected, false);
            replacement = checked(replacement, true);
            String id = (expected == null ? replacement : expected).getString("id");
            if (replacement != null && !id.equals(replacement.getString("id"))) return Result.FAILED;

            for (int attempt = 0; attempt < 3; attempt++) {
                String snapshot = storage.read(KEY);
                JSONObject document = snapshot == null ? document(new JSONArray()) : new JSONObject(snapshot);
                JSONArray segments = document.getJSONArray("segments");
                JSONArray next = new JSONArray();
                boolean found = false;
                for (int i = 0; i < segments.length(); i++) {
                    JSONObject item = segments.getJSONObject(i);
                    if (id.equals(item.getString("id"))) {
                        found = true;
                        if (expected == null || !sameValue(expected, item)) return Result.CONFLICT;
                        if (replacement != null) next.put(replacement);
                    } else {
                        next.put(item);
                    }
                }
                if (!found && expected != null) return Result.CONFLICT;
                if (!found) next.put(replacement);
                document.put("segments", next);

                // CAS also validates the complete state, including byte and record limits.
                int saved = storage.compareAndSet(KEY, snapshot, document.toString());
                if (saved == 1) return Result.SAVED;
                if (saved < 0) return Result.FAILED;
            }
        } catch (Exception invalid) {
            return Result.FAILED;
        }
        return Result.FAILED;
    }

    Result saveCopy(JSONObject replacement) {
        if (replacement == null) return Result.FAILED;
        try {
            JSONObject copy = new JSONObject(replacement.toString());
            copy.put("id", UUID.randomUUID().toString());
            copy.put("updatedAt", System.currentTimeMillis());
            return persist(null, copy);
        } catch (Exception invalid) {
            return Result.FAILED;
        }
    }

    private static JSONObject document(JSONArray segments) throws JSONException {
        return new JSONObject().put("version", 1).put("segments", segments);
    }

    private static JSONObject checked(JSONObject record, boolean writing) throws JSONException {
        if (record == null) return null;
        JSONObject copy = new JSONObject(record.toString());
        ExtensionStateStore.validate(KEY, document(new JSONArray().put(copy)).toString());
        // Keep the v1 extension's geometry rule on native writes as well.
        // Existing records can still be repaired or removed if they predate it.
        if (writing) {
            JSONArray points = copy.getJSONArray("points");
            for (int i = 1; i < points.length(); i++) {
                JSONArray a = points.getJSONArray(i - 1), b = points.getJSONArray(i);
                double deltaLongitude = Math.abs(a.getDouble(0) - b.getDouble(0));
                if ((deltaLongitude == 0 || deltaLongitude == 360) && a.getDouble(1) == b.getDouble(1)) {
                    throw new IllegalArgumentException("Повторяющаяся точка участка");
                }
            }
        }
        return copy;
    }

    private static boolean sameValue(Object a, Object b) throws JSONException {
        if (a instanceof JSONObject left && b instanceof JSONObject right) {
            if (left.length() != right.length()) return false;
            for (Iterator<String> keys = left.keys(); keys.hasNext();) {
                String key = keys.next();
                if (!right.has(key) || !sameValue(left.get(key), right.get(key))) return false;
            }
            return true;
        }
        if (a instanceof JSONArray left && b instanceof JSONArray right) {
            if (left.length() != right.length()) return false;
            for (int i = 0; i < left.length(); i++) {
                if (!sameValue(left.get(i), right.get(i))) return false;
            }
            return true;
        }
        if (a instanceof Number left && b instanceof Number right) {
            return new BigDecimal(left.toString()).compareTo(new BigDecimal(right.toString())) == 0;
        }
        return a.equals(b);
    }
}
