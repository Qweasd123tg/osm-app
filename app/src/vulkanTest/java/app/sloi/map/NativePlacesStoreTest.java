package app.sloi.map;

import org.json.JSONObject;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

import static app.sloi.map.NativePlacesStore.*;
import static org.junit.Assert.*;

public class NativePlacesStoreTest {
    private static class Memory implements ExtensionStateStore.Backend {
        final Map<String,String> values = new HashMap<>();
        @Override public String read(String key) { return values.get(key); }
        @Override public boolean write(String key,String value) { values.put(key,value); return true; }
    }

    @Test public void sharesLegacyBookmarksAndPreservesAppearance() {
        Memory memory = new Memory();
        memory.values.put(PLACES, """
            {"version":1,"places":[{"id":"a","role":"favorite","name":"Кафе","address":"","latitude":59,"longitude":30}]}
            """.trim());
        NativePlacesStore store = new NativePlacesStore(memory);
        store.category("c","Дела","#25824d",true);
        JSONObject place = store.places().get(0);
        put(place,"categoryId","c");
        put(place,"marker",object("text","☕","color","#3272dc"));
        store.save(place,false);
        JSONObject saved = new NativePlacesStore(memory).places().get(0);
        assertEquals("a",saved.optString("id"));
        assertEquals("#3272dc",color(store.read(PLACES),saved));
        store.category("c","Дела","#25824d",false);
        assertFalse(visible(store.read(PLACES),saved));
        store.mapEnabled(false);
        assertFalse(visible(store.read(PLACES),saved));
        store.remove("a",false);
        assertTrue(store.places().isEmpty());
        assertEquals(1,store.categories().size());
    }

    @Test public void roleUpdateAndHistoryStayValid() {
        Memory memory = new Memory();
        NativePlacesStore store = new NativePlacesStore(memory);
        JSONObject home = object("id","one","role","home","name","Дом","address","","latitude",59,"longitude",30,"categoryId","");
        store.save(home,false);
        put(home,"id","two");
        put(home,"longitude",31);
        store.save(home,false);
        assertEquals(1,store.places().size());
        assertEquals("two",store.places().get(0).optString("id"));
        JSONObject route = object("query","45","title","Трамвай 45","kind","transport","routeId","123","number","45","transportType","tram");
        store.remember(route);
        store.remember(route);
        assertEquals(1,store.history().size());
        assertEquals("45",store.history().get(0).optString("query"));
    }

    @Test public void historyCanRemoveOneOrAllWithoutAffectingBookmarks() {
        Memory memory = new Memory();
        NativePlacesStore store = new NativePlacesStore(memory);
        JSONObject route = object("query","45","title","Трамвай 45","kind","transport",
            "routeId","123","number","45","transportType","tram");
        JSONObject address = object("query","Невский","title","Невский проспект","kind","place",
            "latitude",59.93,"longitude",30.33);
        store.remember(route);
        store.remember(address);
        assertEquals(2,store.history().size());
        assertTrue(store.removeHistory(route));
        assertEquals(1,store.history().size());
        assertEquals("Невский проспект",store.history().get(0).optString("title"));
        assertTrue(store.clearHistory());
        assertTrue(store.history().isEmpty());
        memory.values.put(HISTORY, "broken");
        assertFalse(store.clearHistory());
        assertEquals("broken",memory.values.get(HISTORY));
    }

    @Test public void historyUsesResultIdentityAcrossSearches() {
        NativePlacesStore store = new NativePlacesStore(new Memory());
        JSONObject route=object("query","45","title","Трамвай 45","kind","transport",
            "routeId","123","number","45","transportType","tram");
        store.remember(object("query","45","title","45","kind","query"));
        store.remember(route);
        assertEquals(1,store.history().size());
        store.remember(object("query","трамвай 45","title","Трамвай 45","kind","transport",
            "routeId","123","number","45","transportType","tram"));
        assertEquals(1,store.history().size());
        store.remember(object("query","45","title","Автобус 45","kind","transport",
            "routeId","123","number","45","transportType","bus"));
        assertEquals(2,store.history().size());
        assertTrue(store.removeHistory(route));
        assertEquals("bus",store.history().get(0).optString("transportType"));

        store.remember(object("query","Дом","title","Дом","kind","place","latitude",59,"longitude",30));
        store.remember(object("query","дом на карте","title","дом","kind","place","latitude",59,"longitude",30));
        assertEquals(2,store.history().size());
        store.remember(object("query","дом на карте","title","дом","kind","place","latitude",59,"longitude",31));
        assertEquals(3,store.history().size());
    }

    @Test public void invalidSnapshotIsNotSilentlyReplaced() {
        Memory memory = new Memory();
        memory.values.put(PLACES,"broken");
        NativePlacesStore store = new NativePlacesStore(memory);
        assertThrows(IllegalStateException.class,() -> store.mapEnabled(false));
        assertEquals("broken",memory.values.get(PLACES));
    }

    @Test public void parsesCoordinatesAndRouteNumbers() {
        assertEquals(59.934,NativePlacesSearch.coordinate("59.934, 30.335").latitude(),1e-6);
        assertEquals(30.335,NativePlacesSearch.coordinate("59,934; 30,335").longitude(),1e-6);
        assertNull(NativePlacesSearch.coordinate("99.0,30.3"));
        assertEquals("tram",NativePlacesSearch.routeQuery("трамвай №45").type());
        assertEquals("45А",NativePlacesSearch.routeQuery("автобус 45a").number());
        assertNull(NativePlacesSearch.routeQuery("Невский 40"));
        assertNull(NativePlacesSearch.routeQuery("45",false));
        assertEquals("45",NativePlacesSearch.routeQuery("45",true).number());
    }

    @Test public void categoryRenamesKeepTheirOrderAndRejectAmbiguousNames() {
        NativePlacesStore store=new NativePlacesStore(new Memory());
        assertEquals("#7852ce",nextCategoryColor(store.read(PLACES)));
        store.category("a","Всё","#7852ce",true);
        assertEquals("#c33d8c",nextCategoryColor(store.read(PLACES)));
        store.category("b","Дела","#c33d8c",true);
        store.category("a","Всё нужное","#7852ce",false);
        assertEquals("a",store.categories().get(0).optString("id"));
        assertEquals("b",store.categories().get(1).optString("id"));
        assertFalse(store.categories().get(0).optBoolean("visible"));
        assertThrows(IllegalArgumentException.class,()->store.category("c"," всё  нужное ","#25824d",true));
        assertThrows(IllegalArgumentException.class,()->store.category("c","Все категории","#25824d",true));
        assertThrows(IllegalArgumentException.class,()->store.category("b","ВСЕ НУЖНОЕ","#25824d",true));
        assertEquals(2,store.categories().size());
    }

    @Test public void customBookmarkColorIsNotSilentlyDiscarded() {
        NativePlacesStore store=new NativePlacesStore(new Memory());
        JSONObject place=object("id","p","role","favorite","name","Место","address","",
            "latitude",59,"longitude",30,"marker",object("color","#1A2B3C"));
        store.save(place,false);
        assertEquals("#1A2B3C",color(store.read(PLACES),store.places().get(0)));
    }

    @Test public void routeResultsKeepAHistoryMatchWhenTheSourceOmitsThatLine() {
        var query=NativePlacesSearch.routeQuery("45");
        var oldTram=NativePlacesSearch.Hit.route("Трамвай 45","Из истории","101","tram","45");
        var oldBus=NativePlacesSearch.Hit.route("Автобус 45","Из истории","102","bus","45");
        var freshBus=NativePlacesSearch.Hit.route("Автобус 45","Свежая схема","102","bus","45");
        var freshTrolley=NativePlacesSearch.Hit.route("Троллейбус 45","Свежая схема","103","trolley","45");
        var merged=NativePlacesSearch.mergeRecentRoutes(query,java.util.List.of(freshBus,freshTrolley),
            java.util.List.of(oldTram,oldBus));
        assertEquals(3,merged.size());
        assertTrue(merged.contains(oldTram));
        assertTrue(merged.contains(freshBus));
        assertFalse(merged.contains(oldBus));
    }
    @Test public void removingCategoryPreservesPlacesAndJourneysDuringConcurrentWrite() {
        Memory memory=new Memory();
        NativePlacesStore store=new NativePlacesStore(memory);
        store.category("grp","Дела","#25824d",true);
        JSONObject favorite=object("id","one","role","favorite","name","Кафе","address","",
            "latitude",59,"longitude",30,"categoryId","grp","marker",object("text","☕","color","#3272dc"));
        store.save(favorite,false);
        JSONObject journey=object("id","trip","name","На работу","categoryId","grp",
            "mode","walk","pinned",false,"from",JSONObject.NULL,
            "to",object("latitude",59.9,"longitude",30.3,"name","Куда"),
            "preferences",object("sort","recommended","directOnly",false,
                "transportTypes",new org.json.JSONArray(java.util.List.of("bus","tram","trolley","subway"))));
        store.save(journey,true);
        store.removeCategory("grp");
        assertTrue(store.categories().isEmpty());
        assertEquals("",store.places().get(0).optString("categoryId"));
        assertEquals("☕",store.places().get(0).optJSONObject("marker").optString("text"));
        assertEquals("",store.journeys().get(0).optString("categoryId"));
        // Simulate a classic client saving the stale category after the
        // deletion's second document write.
        store.save(journey,true);
        assertEquals("trip",store.journeys().get(0).optString("id"));
        assertEquals("",store.journeys().get(0).optString("categoryId"));
    }

}
