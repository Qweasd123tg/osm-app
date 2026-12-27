package app.sloi.map;

import org.junit.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.*;

public class NativePresetsTest {
    private static final String CLASSIC="""
        {"version":1,"presets":[{"id":"saved-1","name":"Домой","routes":[
          {"type":"bus","number":"45","color":"#1a73f0"},
          {"type":"tram","number":"45","color":"#eb5a2b"}]}],"activeId":"saved-1"}
        """;
    @Test public void classicPresetsRoundTripTypedNumbersAndColors(){
        var state=NativePresets.parse(CLASSIC);var saved=state.find(state.activeId());
        assertEquals("Домой",saved.name());
        assertEquals(Set.of("bus:45","tram:45"),NativePresets.keys(saved));
        assertEquals(Map.of("bus:45","#1a73f0","tram:45","#eb5a2b"),NativePresets.colors(saved));
        ExtensionStateStore.validate(ExtensionStateStore.PRESETS_KEY,state.json().toString());
        assertEquals(state,NativePresets.parse(state.json().toString()));
    }
    @Test public void saveEditRemoveAndSelectDoNotEraseOtherPresets(){
        Backend backend=new Backend(CLASSIC);var store=new NativePresets.Store(backend);
        var another=NativePresets.normalize("saved-2","Работа",List.of(new NativePresets.Route("trolley","9А","#FFAA00")));
        store.save(another,false);assertEquals(2,store.read().presets().size());
        store.select("saved-2");assertEquals("saved-2",store.read().activeId());
        store.remove("saved-2");assertNull(store.read().activeId());assertNotNull(store.read().find("saved-1"));
    }
    @Test public void saveAndSelectActivatesNewPresetInOneSuccessfulWrite(){
        Backend backend=new Backend(CLASSIC);var store=new NativePresets.Store(backend);
        var another=NativePresets.normalize("saved-2","Работа",List.of(new NativePresets.Route("tram","45","#123456")));
        store.saveAndSelect(another,false);
        assertEquals("saved-2",store.read().activeId());
        assertNotNull(store.read().find("saved-1"));
        backend.reject=true;
        var edited=NativePresets.normalize("saved-1","Дом",List.of(new NativePresets.Route("bus","14","#123456")));
        try{store.saveAndSelect(edited,true);fail("write failure ignored");}catch(IllegalStateException expected){}
        assertEquals("saved-2",store.read().activeId());
        assertEquals("Домой",store.read().find("saved-1").name());
    }
    @Test(expected=IllegalArgumentException.class) public void rejectsDuplicateTypedNumbers(){
        NativePresets.normalize("new-1","Набор",List.of(new NativePresets.Route("bus","45а","#112233"),new NativePresets.Route("bus","45А","#445566")));
    }
    @Test public void validationReportsFirstEditableFieldAndLeavesSavedStateUntouched(){
        Backend backend=new Backend(CLASSIC);
        var store=new NativePresets.Store(backend);
        var route=new NativePresets.Route("bus","45А","#123456");
        var emptyNumber=new NativePresets.Route("tram"," ","#112233");
        var duplicate=new NativePresets.Route("bus","45а","#ffffff");
        NativePresets.DraftError name=assertThrows(NativePresets.DraftError.class,
            ()->NativePresets.normalize("new-1"," ",List.of(route)));
        assertEquals(NativePresets.DraftError.NAME,name.field);
        NativePresets.DraftError noRoutes=assertThrows(NativePresets.DraftError.class,
            ()->NativePresets.normalize("new-1","Дом",List.of()));
        assertEquals(NativePresets.DraftError.ROUTES,noRoutes.field);
        NativePresets.DraftError number=assertThrows(NativePresets.DraftError.class,
            ()->NativePresets.normalize("new-1","Дом",List.of(route,emptyNumber)));
        assertEquals(1,number.field);
        NativePresets.DraftError repeated=assertThrows(NativePresets.DraftError.class,
            ()->NativePresets.normalize("new-1","Дом",List.of(route,duplicate)));
        assertEquals(1,repeated.field);
        assertEquals(CLASSIC,backend.raw);
        assertEquals("saved-1",store.read().activeId());
    }

    @Test public void customColorsNormalizeAndPersistWithTypedRoutes(){
        assertEquals("#aabbcc",NativePresets.normalizeColor("AABBCC"));
        assertEquals("#ffffff",NativePresets.normalizeColor("#FFFFFF"));
        assertEquals("#000000",NativePresets.normalizeColor("  #000000  "));
        assertThrows(IllegalArgumentException.class,()->NativePresets.normalizeColor("#ABC"));
        assertThrows(IllegalArgumentException.class,()->NativePresets.normalizeColor("#12ZZ56"));
        assertThrows(IllegalArgumentException.class,()->NativePresets.normalizeColor("#AABBCCDD"));
        var draft=NativePresets.normalize("custom-1","  Цвета  ",List.of(
            new NativePresets.Route("bus","45","#FFFFFF"),
            new NativePresets.Route("tram","45","#000000"),
            new NativePresets.Route("trolley","45","#AABBCC")));
        var store=new NativePresets.Store(new Backend(CLASSIC));
        store.saveAndSelect(draft,false);
        var reloaded=store.read().find("custom-1");
        assertEquals("Цвета",reloaded.name());
        assertEquals(Map.of("bus:45","#ffffff","tram:45","#000000","trolley:45","#aabbcc"),
            NativePresets.colors(reloaded));
    }

    @Test public void retryingCreateWithSameDraftIdDoesNotDuplicatePreset(){
        var store=new NativePresets.Store(new Backend(CLASSIC));
        var draft=NativePresets.normalize("custom-1","Частые",List.of(
            new NativePresets.Route("bus","12","#112233")));
        store.saveAndSelect(draft,false);
        store.saveAndSelect(draft,false);
        assertEquals(2,store.read().presets().size());
        assertEquals("custom-1",store.read().activeId());
    }

    @Test public void failedPersistenceDoesNotChangeState(){
        Backend backend=new Backend(CLASSIC);var store=new NativePresets.Store(backend);backend.reject=true;
        try{store.remove("saved-1");fail("write failure ignored");}catch(IllegalStateException expected){}
        assertNotNull(store.read().find("saved-1"));assertEquals("saved-1",store.read().activeId());
    }
    @Test public void nativeMigrationDoesNotOverrideAnyOwnFilterChoice(){
        assertTrue(NativePresets.canMigrate(Set.of("camera","renderer")));
        assertFalse(NativePresets.canMigrate(Set.of("numbers")));
        assertFalse(NativePresets.canMigrate(Set.of("live")));
        assertFalse(NativePresets.canMigrate(Set.of("trams")));
    }
    @Test public void labelRequiresActualEnabledMatchingFilter(){
        var preset=NativePresets.parse(CLASSIC).find("saved-1");
        boolean[] types={true,true,false};
        assertTrue(NativePresets.matches(preset,Set.of("bus:45","tram:45"),types,true));
        assertFalse(NativePresets.matches(preset,Set.of("bus:45","tram:45"),types,false));
        assertFalse(NativePresets.matches(preset,Set.of("bus:45","tram:45"),new boolean[]{true,true,true},true));
        assertFalse(NativePresets.matches(preset,Set.of("45"),types,true));
    }
    private static final class Backend implements ExtensionStateStore.Backend {
        String raw;boolean reject;
        Backend(String raw){this.raw=raw;}
        public String read(String key){return raw;}
        public boolean write(String key,String value){if(reject)return false;raw=value;return true;}
    }
}
