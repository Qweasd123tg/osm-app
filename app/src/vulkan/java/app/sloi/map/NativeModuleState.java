package app.sloi.map;

import android.app.Activity;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;

import static app.sloi.map.NativePlacesStore.object;
import static app.sloi.map.NativePlacesStore.put;

/** Shared module flags and settings used by both map renderers. */
final class NativeModuleState {
    private static final String KEY=ExtensionStateStore.MODULES_KEY;
    record Entry(boolean enabled,JSONObject settings) {}
    private final ExtensionStateStore.Backend backend;
    private final ExtensionStateStore store;

    NativeModuleState(Activity activity){this(androidBackend(activity));}
    NativeModuleState(ExtensionStateStore.Backend backend){this.backend=backend;store=new ExtensionStateStore(backend);}
    private static ExtensionStateStore.Backend androidBackend(Activity activity){
        SharedPreferences prefs=activity.getSharedPreferences("extension-state",Activity.MODE_PRIVATE);
        return new ExtensionStateStore.Backend(){
            public String read(String key){return prefs.getString(key,null);}
            public boolean write(String key,String value){return prefs.edit().putString(key,value).commit();}
        };
    }
    private static JSONObject document(String raw)throws JSONException{
        if(raw==null)return object("version",1,"modules",new JSONObject());
        ExtensionStateStore.validate(KEY,raw);
        return new JSONObject(raw);
    }
    Entry read(String id){
        try{
            JSONObject value=document(backend.read(KEY)).getJSONObject("modules").optJSONObject(id);
            return value==null?null:new Entry(value.getBoolean("enabled"),value.getJSONObject("settings"));
        }catch(JSONException|RuntimeException invalid){return null;}
    }
    boolean enabled(String id,boolean fallback){Entry entry=read(id);return entry==null?fallback:entry.enabled();}
    boolean disableMissing(String id, boolean installed) {
        return installed || !enabled(id, false) || save(id, false, null);
    }
    boolean save(String id,boolean enabled,JSONObject settingsPatch){return update(id,enabled,settingsPatch,false);}
    boolean migrate(String id,boolean enabled,JSONObject settingsPatch){return update(id,enabled,settingsPatch,true);}
    private boolean update(String id,boolean enabled,JSONObject patch,boolean firstOnly){
        if(id==null||!id.matches("[a-z][a-z0-9-]{0,47}"))return false;
        try{
            for(int i=0;i<3;i++){
                String expected=backend.read(KEY);
                JSONObject root=document(expected),modules=root.getJSONObject("modules");
                JSONObject entry=modules.optJSONObject(id);
                if(entry!=null&&firstOnly)return true;
                if(entry==null){entry=object("enabled",enabled,"settings",new JSONObject());put(modules,id,entry);}
                put(entry,"enabled",enabled);
                JSONObject settings=entry.getJSONObject("settings");
                if(patch!=null)for(Iterator<String> names=patch.keys();names.hasNext();){
                    String key=names.next();put(settings,key,patch.get(key));
                }
                String value=root.toString();
                if(value.equals(expected))return true;
                int result=store.compareAndSet(KEY,expected,value);
                if(result==1)return true;
                if(result<0)return false;
            }
        }catch(JSONException|RuntimeException invalid){return false;}
        return false;
    }
}
