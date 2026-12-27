package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.List;
import java.util.UUID;

/** The v1 bookmark and history documents shared by both map renderers. */
final class NativePlacesStore {
    static final String PLACES = ExtensionStateStore.PLACES_KEY;
    static final String JOURNEYS = ExtensionStateStore.JOURNEYS_KEY;
    static final String HISTORY = ExtensionStateStore.HISTORY_KEY;
    static final String[] COLORS = {"#3272dc", "#7852ce", "#c33d8c", "#d33948", "#ce6417", "#ad7913", "#25824d", "#008586"};
    static final String[] COLOR_NAMES = {"Синий", "Фиолетовый", "Розовый", "Красный", "Оранжевый", "Золотой", "Зелёный", "Бирюзовый"};
    static final String[] ICONS = {"home", "work", "favorite", "star", "pin", "restaurant", "local_cafe", "shopping_cart",
        "school", "park", "local_hospital", "sports_soccer", "train", "bus", "bicycle", "hotel", "local_gas_station"};
    static final String[] ICON_NAMES = {"Дом", "Работа", "Закладка", "Избранное", "Место", "Ресторан", "Кафе", "Магазин", "Учёба",
        "Парк", "Здоровье", "Спорт", "Поезд", "Автобус", "Велосипед", "Отель", "АЗС"};
    static final String[] GLYPHS = {"⌂", "▣", "♥", "★", "●", "🍴", "☕", "🛒", "🎓", "♧", "+", "⚽", "🚆", "🚍", "🚲", "▤", "⛽"};
    private final ExtensionStateStore.Backend backend;
    private final ExtensionStateStore store;

    NativePlacesStore(ExtensionStateStore.Backend backend) {
        this.backend = backend;
        store = new ExtensionStateStore(backend);
    }
    static JSONObject object(Object... pairs) {
        JSONObject result = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) result.put((String) pairs[i], pairs[i + 1]);
            return result;
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
    }
    static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException e) { throw new IllegalArgumentException(e); }
    }
    static List<JSONObject> rows(JSONArray array) {
        List<JSONObject> list = new ArrayList<>();
        if (array != null) for (int i = 0; i < array.length(); i++) {
            JSONObject item = array.optJSONObject(i);
            if (item != null) list.add(item);
        }
        return list;
    }
    static JSONObject find(List<JSONObject> entries, String id) {
        for (JSONObject entry : entries) if (id.equals(entry.optString("id"))) return entry;
        return null;
    }
    private static JSONObject blank(String key) {
        if (PLACES.equals(key)) return object("version", 1, "places", new JSONArray(), "categories", new JSONArray(),
            "uncategorized", object("visible", true, "color", COLORS[0]), "mapEnabled", true);
        return object("version", 1, "journeys", new JSONArray());
    }
    JSONObject read(String key) {
        try {
            String raw = store.read(key);
            if (raw == null) {
                if (backend.read(key) != null) throw new IllegalStateException("Не удалось прочитать закладки");
                return blank(key);
            }
            return new JSONObject(raw);
        } catch (JSONException e) { throw new IllegalStateException("Не удалось прочитать закладки", e); }
    }
    interface Mutation { void edit(JSONObject document); }
    private void update(String key, Mutation mutation) {
        for (int attempt = 0; attempt < 3; attempt++) {
            String previous = backend.read(key);
            JSONObject document;
            if (previous == null) document = blank(key);
            else try {
                ExtensionStateStore.validate(key, previous);
                document = new JSONObject(previous);
            } catch (JSONException | IllegalArgumentException failure) {
                throw new IllegalStateException("Не удалось прочитать закладки", failure);
            }
            mutation.edit(document);
            int saved = store.compareAndSet(key, previous, document.toString());
            if (saved == 1) return;
            if (saved < 0) throw new IllegalStateException("Не удалось сохранить изменения");
        }
        throw new IllegalStateException("Закладки изменились. Повторите действие");
    }

    List<JSONObject> places() { return rows(read(PLACES).optJSONArray("places")); }
    List<JSONObject> journeys() {
        List<JSONObject> entries=rows(read(JOURNEYS).optJSONArray("journeys"));
        // Category IDs and trip records are stored in separate documents.
        // A classic client or interrupted category deletion may leave an
        // orphaned ID. Treat it as uncategorized without discarding the trip.
        try {
            List<JSONObject> groups=categories();
            for(JSONObject entry:entries) {
                String category=entry.optString("categoryId");
                if(!category.isEmpty()&&find(groups,category)==null)put(entry,"categoryId","");
            }
        } catch(RuntimeException ignored) { /* Preserve trips if groups are temporarily unreadable. */ }
        return entries;
    }
    List<JSONObject> categories() { return rows(read(PLACES).optJSONArray("categories")); }
    void mapEnabled(boolean enabled) { update(PLACES, doc -> put(doc, "mapEnabled", enabled)); }
    void category(String id, String name, String color, boolean visible) {
        update(PLACES, doc -> {
            if (id.isEmpty()) {
                put(doc, "uncategorized", object("color", color, "visible", visible));
                return;
            }
            List<JSONObject> groups = rows(doc.optJSONArray("categories"));
            String cleaned=clip(name,48);
            if(cleaned.isEmpty())throw new IllegalArgumentException("Введите название категории");
            String folded=foldCategory(cleaned);
            JSONObject previous=find(groups,id);
            boolean renamed=previous==null||!folded.equals(foldCategory(previous.optString("name")));
            if(renamed&&(folded.equals("все категории")||folded.equals("без категории")
                ||groups.stream().anyMatch(group->!id.equals(group.optString("id"))&&folded.equals(foldCategory(group.optString("name"))))))
                throw new IllegalArgumentException("Это название уже занято");
            JSONObject changed=object("id",id,"name",cleaned,"color",color,"visible",visible);
            int position=0;
            while(position<groups.size()&&!id.equals(groups.get(position).optString("id")))position++;
            if(position<groups.size())groups.set(position,changed);
            else{
                if(groups.size()>=200)throw new IllegalStateException("Сохранено 200 категорий. Удалите одну из них");
                groups.add(changed);
            }
            put(doc, "categories", new JSONArray(groups));
        });
    }

    private static String foldCategory(String name) {
        return name.trim().replaceAll("\\s+"," ").toLowerCase(Locale.ROOT).replace('ё','е');
    }

    static String nextCategoryColor(JSONObject doc) {
        // As in saved-places.js, pick the least-used palette color, starting
        // with purple when uncategorized already occupies the blue swatch.
        int[] usage=new int[COLORS.length];
        JSONObject base=doc.optJSONObject("uncategorized");
        int baseIndex=Arrays.asList(COLORS).indexOf(base==null?COLORS[0]:base.optString("color",COLORS[0]).toLowerCase(Locale.ROOT));
        if(baseIndex>=0)usage[baseIndex]++;
        for(JSONObject group:rows(doc.optJSONArray("categories"))){
            int index=Arrays.asList(COLORS).indexOf(group.optString("color").toLowerCase(Locale.ROOT));
            if(index>=0)usage[index]++;
        }
        int best=1;
        for(int offset=2;offset<=COLORS.length;offset++){
            int candidate=offset%COLORS.length;
            if(usage[candidate]<usage[best])best=candidate;
        }
        return COLORS[best];
    }
    void removeCategory(String id) {
        if(id.isEmpty())return;
        update(PLACES,doc->{
            List<JSONObject> groups=rows(doc.optJSONArray("categories"));
            groups.removeIf(group->id.equals(group.optString("id")));
            put(doc,"categories",new JSONArray(groups));
            List<JSONObject> entries=rows(doc.optJSONArray("places"));
            for(JSONObject entry:entries)if(id.equals(entry.optString("categoryId")))put(entry,"categoryId","");
            put(doc,"places",new JSONArray(entries));
        });
        // The relationships in the places document change in one CAS.
        // Journeys use a second CAS. If a classic client concurrently saves an
        // old category ID or the second write fails, journeys() resolves that
        // orphan to "Без категории". No record is removed.
        try {
            update(JOURNEYS,doc->{
                List<JSONObject> entries=rows(doc.optJSONArray("journeys"));
                for(JSONObject entry:entries)if(id.equals(entry.optString("categoryId")))put(entry,"categoryId","");
                put(doc,"journeys",new JSONArray(entries));
            });
        }catch(RuntimeException ignored) { /* The read-time fallback keeps every saved trip available. */ }
    }

    void save(JSONObject item, boolean journey) {
        String key = journey ? JOURNEYS : PLACES;
        String field = journey ? "journeys" : "places";
        update(key, doc -> {
            List<JSONObject> entries = rows(doc.optJSONArray(field));
            int max = journey ? 1000 : 200;
            String id = item.optString("id"), role = item.optString("role");
            entries.removeIf(e -> id.equals(e.optString("id"))
                || (!journey && !"favorite".equals(role) && role.equals(e.optString("role"))));
            if (entries.size() >= max) throw new IllegalStateException("Нет места для новых закладок");
            entries.add(0, item);
            put(doc, field, new JSONArray(entries));
        });
    }
    void remove(String id, boolean journey) {
        String field = journey ? "journeys" : "places";
        update(journey ? JOURNEYS : PLACES, doc -> {
            List<JSONObject> entries = rows(doc.optJSONArray(field));
            entries.removeIf(e -> id.equals(e.optString("id")));
            put(doc, field, new JSONArray(entries));
        });
    }
    static String id() { return UUID.randomUUID().toString(); }
    private static String foldHistory(String value) {
        return value.trim().replaceAll("\\s+"," ").toLowerCase(Locale.ROOT);
    }
    private static String historyIdentity(JSONObject entry) {
        String kind=entry.optString("kind");
        if("place".equals(kind)) {
            double latitude=entry.optDouble("latitude");
            double longitude=entry.optDouble("longitude");
            return "place:"+latitude+","+longitude+":"+foldHistory(entry.optString("title"));
        }
        String route=entry.optString("routeId");
        if("transport".equals(kind)&&!route.isEmpty())
            return "route:"+entry.optString("transportType")+":"+route;
        return kind+":"+foldHistory(entry.optString("query"));
    }
    private static List<JSONObject> uniqueHistory(JSONArray data) {
        List<JSONObject> result=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        for(JSONObject item:rows(data)) {
            if(seen.add(historyIdentity(item)))result.add(item);
            if(result.size()==30)break;
        }
        return result;
    }
    List<JSONObject> history() {
        try {
            String raw = store.read(HISTORY);
            return raw == null ? new ArrayList<>() : uniqueHistory(new JSONArray(raw));
        } catch (JSONException invalid) { return new ArrayList<>(); }
    }
    void remember(JSONObject hit) {
        for (int retry = 0; retry < 3; retry++) {
            String previous = backend.read(HISTORY);
            try {
                if (previous != null) ExtensionStateStore.validate(HISTORY, previous);
                List<JSONObject> entries = previous == null ? new ArrayList<>() : uniqueHistory(new JSONArray(previous));
                String identity=historyIdentity(hit);
                String query=foldHistory(hit.optString("query"));
                // Selecting a concrete result replaces its submitted query; distinct
                // lines with the same route number retain separate history entries.
                entries.removeIf(item -> identity.equals(historyIdentity(item))
                    || (!"query".equals(hit.optString("kind")) && "query".equals(item.optString("kind"))
                    && query.equals(foldHistory(item.optString("query")))));
                entries.add(0, hit);
                if (entries.size() > 30) entries.subList(30, entries.size()).clear();
                if (store.compareAndSet(HISTORY, previous, new JSONArray(entries).toString()) != 0) return;
            } catch (JSONException | RuntimeException invalid) { return; }
        }
    }
    boolean clearHistory() {
        return editHistory(null);
    }

    boolean removeHistory(JSONObject removed) {
        return editHistory(removed);
    }

    private boolean editHistory(JSONObject removed) {
        for (int retry = 0; retry < 3; retry++) {
            String previous = backend.read(HISTORY);
            if (previous == null) return true;
            try {
                ExtensionStateStore.validate(HISTORY, previous);
                List<JSONObject> entries = uniqueHistory(new JSONArray(previous));
                if (removed == null) entries.clear();
                else entries.removeIf(item -> historyIdentity(removed).equals(historyIdentity(item)));
                int result = store.compareAndSet(HISTORY, previous, new JSONArray(entries).toString());
                if (result != 0) return result == 1;
            } catch (JSONException | RuntimeException invalid) {
                return false;
            }
        }
        return false;
    }

    static JSONObject group(JSONObject doc, String id) {
        JSONObject group = find(rows(doc.optJSONArray("categories")), id);
        return group != null ? group : doc.optJSONObject("uncategorized");
    }
    static boolean visible(JSONObject doc, JSONObject entry) {
        JSONObject group = group(doc, entry.optString("categoryId"));
        return doc.optBoolean("mapEnabled", true) && (group == null || group.optBoolean("visible", true));
    }
    static String color(JSONObject doc, JSONObject entry) {
        JSONObject marker = entry.optJSONObject("marker"), group = group(doc, entry.optString("categoryId"));
        String custom = marker == null ? "" : marker.optString("color");
        if (custom.matches("#[a-fA-F0-9]{6}")) return custom;
        String inherited = group == null ? COLORS[0] : group.optString("color", COLORS[0]);
        return inherited.matches("#[a-fA-F0-9]{6}") ? inherited : COLORS[0];
    }
    static String glyph(JSONObject entry, boolean journey) {
        JSONObject marker = entry.optJSONObject("marker");
        String fallback = journey ? "⇄" : "●";
        String role = entry.optString("role");
        if ("home".equals(role)) fallback = "⌂";
        if ("work".equals(role)) fallback = "▣";
        if (marker == null) return fallback;
        String text = cleanMarker(marker.optString("text"));
        if (!text.isEmpty()) return text;
        int index = Arrays.asList(ICONS).indexOf(marker.optString("icon"));
        return index >= 0 ? GLYPHS[index] : fallback;
    }
    static String cleanMarker(String text) {
        String safe = text.replaceAll("[\\p{Cc}\\p{Cs}\\u202a-\\u202e\\u2066-\\u2069\\u200b\\ufeff]", "").trim();
        android.icu.text.BreakIterator iterator = android.icu.text.BreakIterator.getCharacterInstance();
        iterator.setText(safe);
        int end = iterator.first();
        for (int i = 0; i < 4; i++) {
            int next = iterator.next();
            if (next == android.icu.text.BreakIterator.DONE || next > 128) break;
            end = next;
        }
        return safe.substring(0, end).trim();
    }
    static String clip(String text, int max) {
        text = text.trim().replaceAll("\\s+", " ");
        if (text.length() <= max) return text;
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end);
    }
}
