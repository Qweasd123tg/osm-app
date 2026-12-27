package app.sloi.map;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

public class NativeModuleStateTest {
    private static final String CLASSIC="""
        {"version":1,"modules":{
          "spb-metro":{"enabled":true,"settings":{"entrances":false}},
          "shadows":{"enabled":false,"settings":{"opacity":45}},
          "other-layer":{"enabled":true,"settings":{"value":"keep"}}
        }}
        """;
    @Test public void sharedRecordWinsAndUnknownModuleSettingsSurvive() throws Exception {
        Backend backend=new Backend(CLASSIC);var state=new NativeModuleState(backend);
        assertTrue(state.enabled("spb-metro",false));
        assertFalse(state.enabled("shadows",true));
        assertNull(state.read("missing"));
        assertTrue(state.save("shadows",true,null));
        assertTrue(state.enabled("shadows",false));
        assertEquals(45,state.read("shadows").settings().getInt("opacity"));
        assertFalse(state.read("spb-metro").settings().getBoolean("entrances"));
        assertEquals("keep",state.read("other-layer").settings().getString("value"));
        ExtensionStateStore.validate(ExtensionStateStore.MODULES_KEY,backend.raw);
    }
    @Test public void migrationNeverOverwritesExistingClassicChoice() throws Exception {
        Backend backend=new Backend(CLASSIC);var state=new NativeModuleState(backend);
        assertTrue(state.migrate("spb-metro",false,new JSONObject("{\"entrances\":true}")));
        assertEquals(CLASSIC,backend.raw);
        assertTrue(state.migrate("spb-live",true,new JSONObject("{\"bus\":false}")));
        assertTrue(state.enabled("spb-live",false));
        assertTrue(state.save("spb-live",false,new JSONObject("{\"tram\":true}")));
        assertFalse(state.enabled("spb-live",true));
        assertFalse(state.read("spb-live").settings().getBoolean("bus"));
        assertTrue(state.read("spb-live").settings().getBoolean("tram"));
    }
    @Test public void invalidSharedDataIsNeverReplacedWithEmptyState(){
        Backend backend=new Backend("broken");var state=new NativeModuleState(backend);
        assertTrue(state.enabled("spb-metro",true));
        assertFalse(state.save("spb-metro",false,null));
        assertFalse(state.migrate("shadows",true,null));
        assertEquals("broken",backend.raw);
    }
    @Test public void newNativeInstallationCanCreateACompatibleModuleRecord(){
        Backend backend=new Backend(null);var state=new NativeModuleState(backend);
        assertTrue(state.save("spb-live",false,null));
        assertFalse(state.enabled("spb-live",true));
        assertTrue(state.save("spb-metro",true,null));
        assertTrue(state.enabled("spb-metro",false));
        assertFalse(state.enabled("spb-live",true));
    }
    private static class Backend implements ExtensionStateStore.Backend {
        String raw;
        Backend(String raw){this.raw=raw;}
        public String read(String key){return raw;}
        public boolean write(String key,String value){raw=value;return true;}
    }
}
