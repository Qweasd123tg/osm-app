package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static app.sloi.map.NativeSkateStore.Result.CONFLICT;
import static app.sloi.map.NativeSkateStore.Result.FAILED;
import static app.sloi.map.NativeSkateStore.Result.SAVED;
import static org.junit.Assert.*;

public final class NativeSkateStoreTest {
    private static final class Memory implements ExtensionStateStore.Backend {
        String raw;
        String concurrentValue;
        int readsBeforeChange = -1;
        boolean writable = true;
        int writes;

        Memory(String raw) { this.raw = raw; }

        void changeDuringFirstCas(String value) {
            // persist first reads the snapshot, then compareAndSet sees the change.
            readsBeforeChange = 1;
            concurrentValue = value;
        }

        @Override public String read(String key) {
            assertEquals(ExtensionStateStore.SKATE_KEY, key);
            if (readsBeforeChange == 0) raw = concurrentValue;
            if (readsBeforeChange >= 0) readsBeforeChange--;
            return raw;
        }

        @Override public boolean write(String key, String value) {
            assertEquals(ExtensionStateStore.SKATE_KEY, key);
            if (!writable) return false;
            raw = value;
            writes++;
            return true;
        }
    }

    private static JSONObject segment(String id, String note) throws Exception {
        return new JSONObject()
            .put("id", id).put("kind", "sidewalk").put("quality", "smooth")
            .put("points", new JSONArray("[[30,59],[30.01,59.01]]"))
            .put("note", note).put("updatedAt", 42L);
    }

    private static String state(JSONObject... segments) throws Exception {
        JSONArray array = new JSONArray();
        for (JSONObject segment : segments) array.put(segment);
        return new JSONObject().put("version", 1).put("segments", array).toString();
    }

    private static JSONArray rows(Memory memory) throws Exception {
        ExtensionStateStore.validate(ExtensionStateStore.SKATE_KEY, memory.raw);
        return new JSONObject(memory.raw).getJSONArray("segments");
    }

    @Test public void insertsEditsAndDeletesCompatibleV1Records() throws Exception {
        Memory memory = new Memory(null);
        NativeSkateStore store = new NativeSkateStore(new ExtensionStateStore(memory));
        JSONObject a = segment("a", "Первый участок");
        JSONObject b = segment("b", "");
        assertEquals(SAVED, store.persist(null, a));
        assertEquals(SAVED, store.persist(null, b));
        assertEquals(CONFLICT, store.persist(null, a));
        assertEquals(2, rows(memory).length());

        JSONObject a2 = segment("a", "После дождя").put("quality", "rough");
        assertEquals(SAVED, store.persist(a, a2));
        assertEquals("rough", rows(memory).getJSONObject(0).getString("quality"));
        assertEquals("b", rows(memory).getJSONObject(1).getString("id"));
        assertEquals(SAVED, store.persist(a2, null));
        assertEquals("b", rows(memory).getJSONObject(0).getString("id"));
        assertEquals(CONFLICT, store.persist(a2, null));
        assertEquals(4, memory.writes);
    }

    @Test public void recordComparisonUsesValuesAndIgnoresObjectKeyOrder() throws Exception {
        JSONObject a = segment("a", "before").put("extra", new JSONObject("{\"b\":2,\"a\":[1,2]}"));
        Memory memory = new Memory(state(a));
        NativeSkateStore store = new NativeSkateStore(new ExtensionStateStore(memory));
        JSONObject reordered = new JSONObject("""
            {"extra":{"a":[1.0,2.0],"b":2.0},"updatedAt":42,"note":"before",
            "points":[[30.0,59.0],[30.01,59.01]],"quality":"smooth","kind":"sidewalk","id":"a"}
            """);
        assertEquals(SAVED, store.persist(reordered, segment("a", "after")));

        JSONObject reverseGeometry = segment("a", "after")
            .put("points", new JSONArray("[[30.01,59.01],[30,59]]"));
        assertEquals(CONFLICT, store.persist(reverseGeometry, null));
        assertEquals("after", rows(memory).getJSONObject(0).getString("note"));
    }

    @Test public void retriesUnrelatedConcurrentWritesAndProtectsStaleEdits() throws Exception {
        JSONObject a = segment("a", "original");
        JSONObject a2 = segment("a", "our edit");
        JSONObject b = segment("b", "other window");
        Memory memory = new Memory(state(a));
        NativeSkateStore store = new NativeSkateStore(new ExtensionStateStore(memory));
        memory.changeDuringFirstCas(state(a, b));
        assertEquals(SAVED, store.persist(a, a2));
        assertEquals("our edit", rows(memory).getJSONObject(0).getString("note"));
        assertEquals("other window", rows(memory).getJSONObject(1).getString("note"));
        assertEquals(1, memory.writes);

        JSONObject newer = segment("a", "newer");
        memory.changeDuringFirstCas(state(newer, b));
        assertEquals(CONFLICT, store.persist(a2, segment("a", "stale")));
        assertEquals("newer", rows(memory).getJSONObject(0).getString("note"));
        assertEquals(CONFLICT, store.persist(a2, null));

        memory.changeDuringFirstCas(state(b));
        assertEquals(CONFLICT, store.persist(newer, segment("a", "another stale edit")));
        assertEquals(1, rows(memory).length());
        assertEquals("b", rows(memory).getJSONObject(0).getString("id"));
        assertEquals(1, memory.writes);
    }

    @Test public void copyRetainsOriginalAndDoesNotMutateEditorsDraft() throws Exception {
        JSONObject original = segment("a", "original");
        JSONObject draft = segment("a", "copy");
        Memory memory = new Memory(state(original));
        NativeSkateStore store = new NativeSkateStore(new ExtensionStateStore(memory));
        long before = System.currentTimeMillis();
        assertEquals(SAVED, store.saveCopy(draft));
        JSONArray saved = rows(memory);
        assertEquals(2, saved.length());
        assertEquals("original", saved.getJSONObject(0).getString("note"));
        JSONObject copy = saved.getJSONObject(1);
        assertEquals("copy", copy.getString("note"));
        assertEquals(draft.getJSONArray("points").toString(), copy.getJSONArray("points").toString());
        assertNotEquals("a", copy.getString("id"));
        assertTrue(copy.getLong("updatedAt") >= before);
        assertEquals("a", draft.getString("id"));
        assertEquals(42L, draft.getLong("updatedAt"));
    }

    @Test public void invalidStateAndWritesNeverEraseExistingRecords() throws Exception {
        JSONObject a = segment("a", "before");
        Memory memory = new Memory(state(a));
        NativeSkateStore store = new NativeSkateStore(new ExtensionStateStore(memory));
        String previous = memory.raw;
        assertEquals(FAILED, store.persist(null, null));
        assertEquals(FAILED, store.persist(a, segment("changed_id", "")));
        assertEquals(FAILED, store.persist(null, segment("bad id", "")));
        assertEquals(FAILED, store.persist(a, segment("a", "").put("quality", "unknown")));
        assertEquals(FAILED, store.persist(a, segment("a", "x".repeat(181))));
        assertEquals(FAILED, store.persist(a, segment("a", "").put("points", new JSONArray("[[180,59],[-180,59]]"))));
        assertEquals(FAILED, store.persist(a, segment("a", "").put("points", new JSONArray("[[30,59],[30,86]]"))));
        assertEquals(FAILED, store.saveCopy(null));
        memory.writable = false;
        assertEquals(FAILED, store.persist(a, null));
        assertEquals(previous, memory.raw);
        assertEquals(0, memory.writes);

        memory.writable = true;
        memory.raw = state(a, a);  // Duplicate record IDs are invalid.
        String invalid = memory.raw;
        assertEquals(FAILED, store.persist(null, segment("b", "new")));
        assertEquals(invalid, memory.raw);
        assertEquals(0, memory.writes);
        memory.raw = "corrupt";
        assertEquals(FAILED, store.saveCopy(a));
        assertEquals("corrupt", memory.raw);
    }

    @Test public void rejectsRecordAndByteLimitWithoutLosingState() throws Exception {
        JSONObject[] filled = new JSONObject[256];
        for (int i = 0; i < filled.length; i++) filled[i] = segment("segment-" + i, "");
        Memory memory = new Memory(state(filled));
        NativeSkateStore store = new NativeSkateStore(new ExtensionStateStore(memory));
        String previous = memory.raw;
        assertEquals(FAILED, store.persist(null, segment("too_many", "")));
        assertEquals(FAILED, store.saveCopy(filled[0]));
        assertEquals(previous, memory.raw);
        assertEquals(0, memory.writes);

        // Extra fields are permitted in v1. Ensure UTF-8 bytes are still bounded.
        memory.raw = state(filled[0]);
        previous = memory.raw;
        JSONObject large = segment("large", "").put("extra", "я".repeat(ExtensionStateStore.SKATE_MAX_BYTES / 2));
        assertEquals(FAILED, store.persist(null, large));
        assertEquals(previous, memory.raw);
    }
}
