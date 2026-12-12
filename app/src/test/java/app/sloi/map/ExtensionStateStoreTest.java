package app.sloi.map;

import org.junit.Test;
import java.util.HashMap;
import java.util.Map;
import java.util.StringJoiner;
import static org.junit.Assert.*;

public final class ExtensionStateStoreTest {
    private static final String MODULES = "{\"version\":1,\"modules\":{\"spb-live\":{\"enabled\":true,\"settings\":{\"routes\":\"[]\",\"bus\":false,\"opacity\":0.8,\"extra\":null}}}}";
    private static final String PRESETS = "{\"version\":1,\"presets\":[{\"id\":\"commute\",\"name\":\"На работу\",\"routes\":[{\"type\":\"bus\",\"number\":\"49\",\"color\":\"#123456\"}]}],\"activeId\":\"commute\"}";

    private static final class Memory implements ExtensionStateStore.Backend {
        final Map<String, String> values = new HashMap<>();
        int reads, writes;
        boolean commit = true, fail;
        @Override public String read(String key) {
            reads++;
            if (fail) throw new IllegalStateException("unavailable");
            return values.get(key);
        }
        @Override public boolean write(String key, String value) {
            writes++;
            if (fail) throw new IllegalStateException("unavailable");
            if (!commit) return false;
            values.put(key, value);
            return true;
        }
    }

    @Test public void routeModeStoresOnlyTheSelectedProfile() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.ROUTE_MODE_KEY;
        for (String mode : new String[] {"walk", "bicycle", "transit"}) {
            assertTrue(store.write(key, mode));
            assertEquals(mode, new ExtensionStateStore(memory).read(key));
        }
        for (String invalid : new String[] {null, "", "car", "TRANSIT", "walk ", "30,59", "{\"mode\":\"walk\"}"}) {
            assertFalse(store.write(key, invalid));
        }
        assertEquals("transit", store.read(key));
        assertEquals(3, memory.writes);
    }

    @Test public void layerDistancesRestoreIntegerRangesAndRejectMalformedSnapshots() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.LAYER_DISTANCES_KEY;
        String prefix = "{\"version\":1,\"ranges\":{";
        StringJoiner ranges = new StringJoiner(",");
        for (int i = 0; i < 32; i++) ranges.add("\"layer-" + i + "\":12000");
        assertTrue(store.write(key, prefix + "}}"));
        assertTrue(store.write(key, prefix + ranges + "}}"));
        String id = "a" + repeat("0", 79);
        String settings = prefix + "\"bookmarks\":-1,\"stops\":0,\"" + id + "\":100000}}";
        assertTrue(store.write(key, settings));
        for (String invalid : new String[] {
            "{\"version\":1}", "{\"version\":1,\"ranges\":[]}", "{\"version\":1,\"ranges\":null}",
            settings.replace("\"version\":1", "\"version\":2"), settings.replace("\"ranges\"", "\"extra\""),
            settings.replace("\"ranges\"", "\"extra\":true,\"ranges\""),
            prefix + ranges + ",\"other\":0}}", settings.replace(id, id + "0"),
            settings.replace("stops", "1stops"), settings.replace("stops", "Stops"),
            settings.replace("stops", "street_lights"), settings.replace("stops", "stops/near"),
            settings.replace("-1", "-2"), settings.replace("100000", "100001"),
            settings.replace("-1", "-0.5"), settings.replace("-1", "\"-1\""),
            settings.replace("-1", "false"), settings.replace("-1", "null")
        }) assertFalse(invalid, store.write(key, invalid));
        assertEquals(3, memory.writes);
        assertEquals(settings, new ExtensionStateStore(memory).read(key));

        String exact = settings + repeat(" ", ExtensionStateStore.LAYER_DISTANCES_MAX_BYTES - settings.length());
        assertTrue(store.write(key, exact));
        assertFalse(store.write(key, exact + " "));
        assertEquals(exact, store.read(key));
        memory.values.put(key, settings.replace("-1", "-2"));
        assertNull(store.read(key));
    }

    @Test public void searchHistoryRestoresAllKindsAndCommitsAnEmptyList() {
        Memory memory = new Memory();
        String key = ExtensionStateStore.HISTORY_KEY;
        String history = """
                [{"kind":"query","title":"Парк","query":"Парк"},
                 {"kind":"place","title":"Дом","query":"Невский","longitude":30.35,"latitude":59.92},
                 {"kind":"place","title":"Садовая","query":"Сад","longitude":30,"latitude":60,"placeKind":"metro_station","placeId":"node:44"},
                 {"kind":"place","title":"Сквер","query":"Скв","longitude":30,"latitude":60,"placeKind":"bus_stop","placeId":""},
                 {"kind":"transport","title":"Трамвай 45","query":"45","transportType":"tram"},
                 {"kind":"transport","title":"Автобус 26","query":"26","transportType":"bus","number":"26","routeId":"26","direction":2,"stopId":"9"}]
                """.trim();
        assertTrue(new ExtensionStateStore(memory).write(key, history));
        assertEquals(history, new ExtensionStateStore(memory).read(key));
        assertTrue(new ExtensionStateStore(memory).write(key, "[]"));
        assertEquals("[]", new ExtensionStateStore(memory).read(key));
    }

    @Test public void historyRejectsCorruptEntriesAndKeepsThePreviousSnapshot() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.HISTORY_KEY;
        String entry = "{\"kind\":\"place\",\"title\":\"Дом\",\"query\":\"дом\",\"latitude\":59,\"longitude\":30}";
        String full = "[" + repeat(entry + ",", 29) + entry + "]";
        assertTrue(store.write(key, full));
        String route = """
                [{"kind":"transport","title":"Трамвай 45","query":"45","transportType":"tram","number":"45","routeId":"123","direction":1,"stopId":"222"}]
                """.trim();
        for (String invalid : new String[] {
            null, "{}", "[null]", "[[]]", "[] []", full.replace("]", "," + entry + "]"),
            full.replace("place", "gps"), full.replace("place", "query"), full.replace(":59", ":99"),
            full.replace("Дом", ""), full.replace("дом", repeat("x", 161)),
            full.replace("}", ",\"placeKind\":\"gps\"}"), full.replace(":30", ":\"30\""),
            route.replace("tram", "bike"), route.replace("123", "-1"), route.replace("222", "0"),
            route.replace(":1,", ":3,"), route.replace(":1,", ":1.5,"), route.replace("45", repeat("x", 13)),
            "[]" + repeat(" ", ExtensionStateStore.HISTORY_MAX_BYTES)
        }) assertFalse(invalid == null ? "null" : invalid.substring(0, Math.min(invalid.length(), 100)), store.write(key, invalid));
        assertEquals(full, store.read(key));
        assertEquals(1, memory.writes);
    }

    @Test public void savedPlacesRetainLastValidSnapshotAndRejectBrokenRolesAndLocations() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.PLACES_KEY;
        String entry = "{\"id\":\"fav-1\",\"role\":\"home\",\"name\":\"Дом\",\"address\":\"Невский, 20\",\"latitude\":59.9,\"longitude\":30.3}";
        String root = "{\"version\":1,\"places\":[" + entry + "]}";
        assertTrue(store.write(key, root));
        for (String invalid : new String[] {
            root.replace("59.9", "85.1"), root.replace("30.3", "181"),
            root.replace("30.3", "\"30\""), root.replace("home", "invalid"),
            root.replace("Дом", ""), root.replace(entry, entry + "," + entry.replace("fav-1", "fav-2")),
            root.replace(entry, entry + "," + entry.replace("home", "work")), root.replace("fav-1", "../file"),
            root.replace("1,\"places\"", "2,\"places\""), root + repeat(" ", ExtensionStateStore.PLACES_MAX_BYTES)
        }) assertFalse(store.write(key, invalid));
        assertEquals(root, new ExtensionStateStore(memory).read(key));
        assertTrue(store.write(key, "{\"version\":1,\"places\":[]}"));
        assertEquals(2, memory.writes);
    }

    @Test public void legacyPlacesCanGainCategoriesAndPinsWithoutLosingTheLastValidState() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.PLACES_KEY;
        String previous = """
                {"version":1,"places":[{"id":"p","role":"favorite","name":"Кафе","address":"","latitude":59,"longitude":30}]}
                """.trim();
        String category = "{\"id\":\"c\",\"name\":\"Обеды\"}";
        String next = previous.replace("\"role\"", "\"categoryId\":\"c\",\"pinned\":true,\"role\"")
                .replace("\"places\"", "\"categories\":[" + category + "],\"places\"");
        assertTrue(store.write(key, previous));
        assertEquals(previous, new ExtensionStateStore(memory).read(key));
        assertTrue(store.write(key, next));
        for (String invalid : new String[] {
                next.replace("true", "1"), next.replace("true", "null"),
                next.replace("\"categoryId\":\"c\"", "\"categoryId\":\"unknown\""),
                next.replace("\"categoryId\":\"c\"", "\"categoryId\":null"),
                next.replace("Обеды", " "), next.replace("Обеды", repeat("я", 49)),
                next.replace(category, category + "," + category), next.replace(category, "null"),
                next.replace("[" + category + "]", "{}"), next.replace(category, "")
        }) assertFalse(invalid, store.write(key, invalid));
        assertEquals(next, new ExtensionStateStore(memory).read(key));
        assertTrue(store.write(key, next.replace(category, "").replace("\"c\"", "\"\"").replace("true", "false")));
    }

    @Test public void bookmarkMapPreferencesAreOptionalAndSurviveStoreRecreation() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.PLACES_KEY;
        String uncategorized = "{\"color\":\"#3272dc\",\"visible\":true}";
        String root = """
                {"version":1,"places":[],"mapEnabled":false,"uncategorized":%s,
                 "categories":[{"id":"c","name":"Обеды","color":"#12aBcD","visible":false},
                               {"id":"other","name":"Прогулки"}]}
                """.trim().formatted(uncategorized);
        assertTrue(store.write(key, root.replace(uncategorized, "{\"visible\":false}")));
        assertTrue(store.write(key, root));
        for (String invalid : new String[] {
            root.replace("\"mapEnabled\":false", "\"mapEnabled\":null"),
            root.replace("\"mapEnabled\":false", "\"mapEnabled\":\"false\""),
            root.replace("\"visible\":false", "\"visible\":0"),
            root.replace("\"visible\":true", "\"visible\":null"),
            root.replace("\"#12aBcD\"", "123456"),
            root.replace("#12aBcD", "#123"),
            root.replace("#3272dc", "#3272dz"),
            root.replace("#3272dc", "#3272dccc"),
            root.replace(uncategorized, "null"),
            root.replace(uncategorized, "[]")
        }) assertFalse(invalid, store.write(key, invalid));
        assertEquals(2, memory.writes);
        assertEquals(root, new ExtensionStateStore(memory).read(key));
    }

    @Test public void journeyBookmarksValidateCoordinatesPreferencesAndSnapshotBoundaries() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String key = ExtensionStateStore.JOURNEYS_KEY;
        String point = "{\"longitude\":30.3,\"latitude\":59.9,\"name\":\"Дом\"}";
        String entry = """
                {"id":"j1","name":"Домой","categoryId":"c","pinned":true,"from":null,"to":%s,
                 "mode":"transit","preferences":{"directOnly":false,"sort":"duration","transportTypes":["bus","tram"]}}
                """.trim().replace("%s", point);
        String root = "{\"version\":1,\"journeys\":[" + entry + "]}";
        assertTrue(store.write(key, root.replace("null", point.replace("30.3", "30.6")).replace("transit", "walk")));
        assertTrue(store.write(key, root));
        for (String invalid : new String[] {
                root.replace("\"journeys\"", "\"places\""), root.replace(entry, entry + "," + entry),
                root.replace("j1", repeat("x", 65)), root.replace("Домой", repeat("x", 101)),
                root.replace("\"c\"", "\"../\""), root.replace("true", "\"true\""), root.replace("transit", "car"),
                root.replace("null", "{}"), root.replace("\"from\":null,", ""), root.replace(point, "null"),
                root.replace("59.9", "86"), root.replace("30.3", "\"30\""), root.replace("Дом\"", "\""),
                root.replace("false", "0"), root.replace("duration", "bad"), root.replace("tram", "bus"),
                root.replace("bus", "car"), root.replace("\"bus\",\"tram\"", ""),
                root.replace("\"sort\"", "\"departureTime\":\"10:30\",\"sort\""),
                root.replace("\"mode\"", "\"geometry\":{},\"mode\"")
        }) assertFalse(invalid, store.write(key, invalid));
        assertEquals(root, new ExtensionStateStore(memory).read(key));
        String exact = root + repeat(" ", 192 * 1024 - root.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertTrue(store.write(key, exact));
        assertFalse(store.write(key, exact + " "));
        assertEquals(exact, store.read(key));
        memory.values.put(key, root.replace("transit", "bad"));
        assertNull(store.read(key));
        assertTrue(store.write(key, "{\"version\":1,\"journeys\":[]}"));
    }

    @Test public void offlineTransitBookmarkCoexistsWithOlderEntriesAcrossRestart() {
        Memory memory = new Memory();
        String key = ExtensionStateStore.JOURNEYS_KEY;
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String previous = """
                {"id":"one","name":"На Сенную","categoryId":"","pinned":true,"from":null,
                 "to":{"name":"Сенная площадь","longitude":30.32004,"latitude":59.92597},"mode":"transit",
                 "preferences":{"directOnly":false,"sort":"recommended","transportTypes":["bus","tram","subway"]}}
                """.trim();
        String offline = previous.replace("\"one\"", "\"two\"")
                .replace("\"directOnly\":false", "\"directOnly\":false,\"localOnly\":true");
        String both = "{\"version\":1,\"journeys\":[" + previous + "," + offline + "]}";
        assertTrue(store.write(key, both));
        assertEquals(both, new ExtensionStateStore(memory).read(key));
        for (String invalid : new String[] {
                both.replace("\"localOnly\":true", "\"localOnly\":1"),
                both.replace("\"localOnly\":true", "\"localOnly\":null"),
                both.replace("\"localOnly\":true", "\"localOnly\":\"true\""),
                both.replace("\"localOnly\"", "\"departureTime\""),
                both.replace("\"localOnly\"", "\"extra\":true,\"localOnly\""),
                both.replace("\"transit\"", "\"walk\"")
        }) assertFalse(invalid, store.write(key, invalid));
        assertEquals(both, new ExtensionStateStore(memory).read(key));
    }

    @Test public void committedStateSurvivesStoreRecreationForModulesAndPresets() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        assertNull(store.read(ExtensionStateStore.MODULES_KEY));
        assertTrue(store.write(ExtensionStateStore.MODULES_KEY, MODULES));
        assertTrue(store.write(ExtensionStateStore.PRESETS_KEY, PRESETS));
        ExtensionStateStore reopened = new ExtensionStateStore(memory);
        assertEquals(MODULES, reopened.read(ExtensionStateStore.MODULES_KEY));
        assertEquals(PRESETS, reopened.read(ExtensionStateStore.PRESETS_KEY));
    }

    @Test public void uncommittedOrFailedWritesAreReportedAndNeverReplaceCommittedState() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        assertTrue(store.write(ExtensionStateStore.PRESETS_KEY, PRESETS));
        memory.commit = false;
        assertFalse(store.write(ExtensionStateStore.PRESETS_KEY, "{\"version\":1,\"presets\":[],\"activeId\":null}"));
        assertEquals(PRESETS, store.read(ExtensionStateStore.PRESETS_KEY));
        memory.fail = true;
        assertFalse(store.write(ExtensionStateStore.PRESETS_KEY, PRESETS));
        assertNull(store.read(ExtensionStateStore.PRESETS_KEY));
    }

    @Test public void arbitraryPreferenceKeysAreRejectedBeforeBackendAccess() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        for (String key : new String[] {null, "", "theme", "../sloi-modules-state", "SLOI-MODULES-STATE"}) {
            assertFalse(store.write(key, MODULES));
            assertNull(store.read(key));
        }
        assertEquals(0, memory.reads);
        assertEquals(0, memory.writes);
    }

    @Test public void malformedJsonWrongVersionAndTrailingValueCannotReachDisk() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        for (String text : new String[] {null, "", "[]", "null", "{broken", "{\"version\":2,\"modules\":{}}",
                "{\"version\":\"1\",\"modules\":{}}", "{\"version\":1,\"modules\":{}} false"}) {
            assertFalse("Invalid document: " + text, store.write(ExtensionStateStore.MODULES_KEY, text));
        }
        assertEquals(0, memory.writes);
    }

    @Test public void corruptBackingDataIsNotExposedToJavascript() {
        Memory memory = new Memory();
        memory.values.put(ExtensionStateStore.PRESETS_KEY, "{\"version\":1,\"presets\":[]}");
        assertNull(new ExtensionStateStore(memory).read(ExtensionStateStore.PRESETS_KEY));
        assertEquals(0, memory.writes);
    }

    @Test public void utf8LimitsAreEnforcedAtTheActualByteBoundary() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        String base = "{\"version\":1,\"presets\":[],\"activeId\":null}";
        String exact = base + repeat(" ", ExtensionStateStore.PRESETS_MAX_BYTES - base.length());
        assertTrue(store.write(ExtensionStateStore.PRESETS_KEY, exact));
        assertFalse(store.write(ExtensionStateStore.PRESETS_KEY, exact + " "));
        String multibyte = "{\"version\":1,\"presets\":[],\"activeId\":null,\"padding\":\"" + repeat("я", 33000) + "\"}";
        assertTrue(multibyte.length() < ExtensionStateStore.PRESETS_MAX_BYTES);
        assertFalse(store.write(ExtensionStateStore.PRESETS_KEY, multibyte));
        String modules = "{\"version\":1,\"modules\":{}}";
        String large = modules + repeat(" ", ExtensionStateStore.MODULES_MAX_BYTES - modules.length());
        assertTrue(store.write(ExtensionStateStore.MODULES_KEY, large));
        assertFalse(store.write(ExtensionStateStore.MODULES_KEY, large + " "));
    }

    @Test public void moduleStateRequiresTypedEnableFlagAndPrimitiveSettings() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        for (String text : new String[] {"{\"version\":1,\"modules\":[]}",
                "{\"version\":1,\"modules\":{\"bad/path\":{\"enabled\":true,\"settings\":{}}}}",
                "{\"version\":1,\"modules\":{\"spb-live\":{\"enabled\":\"true\",\"settings\":{}}}}",
                "{\"version\":1,\"modules\":{\"spb-live\":{\"enabled\":true,\"settings\":{\"routes\":[]}}}}"}) {
            assertFalse(store.write(ExtensionStateStore.MODULES_KEY, text));
        }
        assertTrue(store.write(ExtensionStateStore.MODULES_KEY, "{\"version\":1,\"modules\":{}}"));
    }

    @Test public void presetStateIsStructurallyBoundedBeforeDomainValidation() {
        Memory memory = new Memory();
        ExtensionStateStore store = new ExtensionStateStore(memory);
        for (String text : new String[] {"{\"version\":1,\"presets\":{},\"activeId\":null}",
                "{\"version\":1,\"presets\":[],\"activeId\":42}",
                "{\"version\":1,\"presets\":[{\"id\":\"a\",\"name\":\"a\",\"routes\":[]}],\"activeId\":null}"}) {
            assertFalse(store.write(ExtensionStateStore.PRESETS_KEY, text));
        }
        String item = "{\"id\":\"a\",\"name\":\"a\",\"routes\":[{}]}";
        String tooMany = "{\"version\":1,\"presets\":[" + item + repeat("," + item, 20) + "],\"activeId\":null}";
        assertFalse(store.write(ExtensionStateStore.PRESETS_KEY, tooMany));
        assertTrue(store.write(ExtensionStateStore.PRESETS_KEY, "{\"version\":1,\"presets\":[],\"activeId\":null}"));
    }

    private static String repeat(String value, int count) {
        StringBuilder result = new StringBuilder(value.length() * count);
        for (int index = 0; index < count; index++) result.append(value);
        return result.toString();
    }
}
