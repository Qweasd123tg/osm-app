package app.sloi.map;

import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

import static app.sloi.map.NativePlacesStore.object;

/** Typed live transport filters using the classic renderer's persisted preset wire format. */
final class NativePresets {
    private static final String KEY=ExtensionStateStore.PRESETS_KEY;
    private static final String[] TYPES={"bus","tram","trolley"};
    private static final String[] LABELS={"Автобус","Трамвай","Троллейбус"};
    private static final String[] COLORS={"#1a73f0","#eb5a2b","#c48900","#179d80","#8859b6","#d52a68","#62788b","#909211"};
    private static final int MAX=20;
    record Route(String type,String number,String color){
        String key(){return type+":"+number.toUpperCase(Locale.ROOT);}
        String label(){return LABELS[typeIndex(type)]+" "+number;}
        JSONObject json(){return object("type",type,"number",number,"color",color);}
    }
    record Preset(String id,String name,List<Route> routes){
        JSONObject json(){JSONArray entries=new JSONArray();for(Route r:routes)entries.put(r.json());return object("id",id,"name",name,"routes",entries);}
        String preview(){List<String> titles=new ArrayList<>();for(Route r:routes)titles.add(r.label());return String.join(" · ",titles);}
    }
    record State(List<Preset> presets,String activeId){
        Preset find(String id){for(Preset p:presets)if(p.id().equals(id))return p;return null;}
        JSONObject json(){JSONArray array=new JSONArray();for(Preset p:presets)array.put(p.json());return object("version",1,"presets",array,"activeId",activeId==null?JSONObject.NULL:activeId);}
    }
    static int typeIndex(String type){for(int i=0;i<TYPES.length;i++)if(TYPES[i].equals(type))return i;return -1;}
    static String normalizeText(String text,int max,String message){
        if(text==null||text.matches("(?s).*?[\\x00-\\x1f\\x7f].*"))throw new IllegalArgumentException(message);
        String result=text.trim().replaceAll("\\s+"," ");
        if(result.isEmpty()||result.length()>max)throw new IllegalArgumentException(message);
        return result;
    }
    static Preset normalize(String id,String title,List<Route> routes){
        if(id==null||!id.matches("[a-zA-Z0-9-]{1,64}"))throw new IllegalArgumentException("Набор транспорта не найден");
        String name=normalizeText(title,48,"Введите название от 1 до 48 символов");
        if(routes.isEmpty()||routes.size()>MAX)throw new IllegalArgumentException("Добавьте от 1 до 20 маршрутов");
        Set<String> seen=new HashSet<>();List<Route> validated=new ArrayList<>();
        for(Route route:routes){
            if(typeIndex(route.type())<0||route.color()==null||!route.color().matches("#[0-9a-fA-F]{6}"))throw new IllegalArgumentException("Неверный вид или цвет маршрута");
            Route clean=new Route(route.type(),normalizeText(route.number(),12,"Введите номер маршрута от 1 до 12 символов"),route.color().toLowerCase(Locale.ROOT));
            if(!seen.add(clean.key()))throw new IllegalArgumentException("Этот маршрут уже добавлен в набор");
            validated.add(clean);
        }
        return new Preset(id,name,Collections.unmodifiableList(validated));
    }
    static State parse(String raw){
        if(raw==null)return new State(Collections.emptyList(),null);
        ExtensionStateStore.validate(KEY,raw);
        try{
            JSONObject root=new JSONObject(raw);JSONArray array=root.getJSONArray("presets");
            List<Preset> result=new ArrayList<>();Set<String> seen=new HashSet<>();
            for(int i=0;i<array.length();i++){
                JSONObject entry=array.getJSONObject(i);JSONArray routeRows=entry.getJSONArray("routes");List<Route> routes=new ArrayList<>();
                for(int j=0;j<routeRows.length();j++){
                    JSONObject route=routeRows.getJSONObject(j);
                    if(route.length()!=3)throw new IllegalArgumentException("Неверный маршрут набора");
                    routes.add(new Route(route.getString("type"),route.getString("number"),route.getString("color")));
                }
                Preset p=normalize(entry.getString("id"),entry.getString("name"),routes);
                if(!seen.add(p.id()))throw new IllegalArgumentException("Повторяющийся набор");result.add(p);
            }
            String active=root.isNull("activeId")?null:root.getString("activeId");
            return new State(Collections.unmodifiableList(result),seen.contains(active)?active:null);
        }catch(JSONException e){throw new IllegalArgumentException("Не удалось прочитать наборы транспорта",e);}
    }
    static final class Store {
        final ExtensionStateStore.Backend backend;final ExtensionStateStore state;
        Store(ExtensionStateStore.Backend backend){this.backend=backend;state=new ExtensionStateStore(backend);}
        State read(){return parse(backend.read(KEY));}
        interface Edit{State apply(State old);}
        State update(Edit edit){
            for(int i=0;i<3;i++){
                String expected=backend.read(KEY);State next=edit.apply(parse(expected));
                int result=state.compareAndSet(KEY,expected,next.json().toString());
                if(result==1)return next;
                if(result<0)throw new IllegalStateException("Не удалось сохранить наборы");
            }
            throw new IllegalStateException("Наборы изменились. Повторите действие");
        }
        State save(Preset preset,boolean exists){return update(old->{
            List<Preset> updated=new ArrayList<>(old.presets());int index=-1;
            for(int i=0;i<updated.size();i++)if(updated.get(i).id().equals(preset.id())){index=i;break;}
            if(exists&&index<0)throw new IllegalArgumentException("Набор транспорта не найден");
            if(index>=0)updated.set(index,preset);
            else {if(updated.size()>=MAX)throw new IllegalArgumentException("Можно сохранить не больше 20 наборов");updated.add(preset);}
            return new State(updated,old.activeId());
        });}
        State remove(String id){return update(old->{
            List<Preset> updated=new ArrayList<>(old.presets());updated.removeIf(p->p.id().equals(id));
            return new State(updated,id.equals(old.activeId())?null:old.activeId());
        });}
        State select(String id){return update(old->{if(id!=null&&old.find(id)==null)throw new IllegalArgumentException("Набор транспорта не найден");return new State(old.presets(),id);});}
    }
    private final NativeMapActivity activity;
    private final LabMobility mobility;
    private final Store store;
    private SlintAlert dialog;
    private final NativeModuleState modules;
    NativePresets(NativeMapActivity activity,LabMobility mobility){
        this.activity=activity;this.mobility=mobility;
        SharedPreferences preferences=activity.getSharedPreferences("extension-state",NativeMapActivity.MODE_PRIVATE);
        modules=new NativeModuleState(activity);
        store=new Store(new ExtensionStateStore.Backend(){
            public String read(String key){return preferences.getString(key,null);}
            public boolean write(String key,String value){return preferences.edit().putString(key,value).commit();}
        });
        try{
            State saved=store.read();Preset active=saved.find(saved.activeId());
            SharedPreferences nativeFilters=activity.getSharedPreferences("vulkan-map",NativeMapActivity.MODE_PRIVATE);
            if(active!=null){
                NativeModuleState.Entry live=modules.read("spb-live");
                if(canMigrate(nativeFilters.getAll().keySet())&&(live==null||live.enabled()))apply(active);
                else if(matches(active,mobility.numbers(),mobility.types(),mobility.liveEnabled()))mobility.setPresetColors(colors(active));
            }
        }catch(RuntimeException ignored){}
    }
    private int dp(float value){return Math.round(value*activity.getResources().getDisplayMetrics().density);}
    private boolean dark(){return activity.night();}
    private LinearLayout column(){LinearLayout root=new LinearLayout(activity);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(dp(12),dp(8),dp(12),dp(12));return root;}
    private void caption(LinearLayout content,String title){TextView label=SlintRender.text(activity);label.setText(title);label.setTextSize(13);label.setPadding(dp(8),dp(6),dp(8),dp(6));label.setTextColor(dark()?0xffc3ccdf:0xff4d5a6d);content.addView(label);}
    private Button button(LinearLayout root,String title,Runnable action){Button b=SlintRender.button(activity);b.setText(title);b.setAllCaps(false);b.setOnClickListener(v->action.run());root.addView(b);return b;}
    private SlintAlert make(String title,LinearLayout body){
        ScrollView scroll=new ScrollView(activity);scroll.addView(body);
        return new SlintAlert.Builder(activity, dark()).setTitle(title).setView(scroll).setNegativeButton("Закрыть",null).create();
    }
    private void show(SlintAlert next){
        if(dialog!=null)dialog.dismiss();dialog=next;next.setOnDismissListener(v->{if(dialog==next)dialog=null;});next.show();
    }
    private void error(RuntimeException e){Toast.makeText(activity,e.getMessage()==null?"Не удалось выполнить действие":e.getMessage(),Toast.LENGTH_LONG).show();}
    private void run(Runnable action){try{action.run();}catch(RuntimeException e){error(e);}}
    State panelState() {
        try { return store.read(); }
        catch (RuntimeException error) { return new State(Collections.emptyList(),null); }
    }
    boolean panelSelected(Preset preset) { return selected(panelState(),preset); }
    void panelChoose(String id) { run(()->{
        State chosen=store.select(id);
        applyAndShare(id==null?null:chosen.find(id));
    }); }
    void newPreset() { edit(null); }

    void menu(){run(()->{
        State state=store.read();LinearLayout content=column();
        button(content,"Новый набор",()->edit(null));
        button(content,"Снять фильтр · все маршруты",()->run(()->{store.select(null);applyAndShare(null);if(dialog!=null)dialog.dismiss();}));
        if(state.presets().isEmpty())caption(content,"Сохраните набор маршрутов, которыми часто пользуетесь");
        for(Preset preset:state.presets()){
            caption(content,(selected(state,preset)?"Выбран · ":"")+preset.preview());
            LinearLayout row=new LinearLayout(activity);row.setOrientation(LinearLayout.HORIZONTAL);content.addView(row);
            Button select=SlintRender.button(activity);select.setText(preset.name());select.setAllCaps(false);select.setGravity(android.view.Gravity.START|android.view.Gravity.CENTER_VERTICAL);
            row.addView(select,new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f));
            select.setOnClickListener(v->run(()->{State chosen=store.select(preset.id());applyAndShare(chosen.find(preset.id()));if(dialog!=null)dialog.dismiss();}));
            Button change=SlintRender.button(activity);change.setText("Изменить");change.setAllCaps(false);row.addView(change);change.setOnClickListener(v->edit(preset));
        }
        show(make("Наборы транспорта",content));
    });}
    static Set<String> keys(Preset preset){Set<String> keys=new HashSet<>();for(Route route:preset.routes())keys.add(route.key());return keys;}
    static Map<String,String> colors(Preset preset){Map<String,String> result=new HashMap<>();for(Route route:preset.routes())result.put(route.key(),route.color());return result;}
    static boolean canMigrate(Set<String> nativeKeys){
        return Collections.disjoint(nativeKeys,Arrays.asList("numbers","live","buses","trams","trolleys"));
    }
    static boolean[] types(Preset preset){
        boolean[] result=new boolean[3];for(Route route:preset.routes())result[typeIndex(route.type())]=true;return result;
    }
    static boolean matches(Preset preset,Set<String> numbers,boolean[] types,boolean live){
        return live&&keys(preset).equals(numbers)&&Arrays.equals(types(preset),types);
    }
    private boolean selected(State state,Preset preset){
        return preset.id().equals(state.activeId())&&matches(preset,mobility.numbers(),mobility.types(),mobility.liveEnabled());
    }
    private void applyAndShare(Preset preset){
        apply(preset);
        JSONArray routes=new JSONArray();if(preset!=null)for(Route route:preset.routes())routes.put(route.json());
        boolean[] selected=preset==null?new boolean[]{true,true,true}:types(preset);
        if(!modules.save("spb-live",true,object("route","","routes",preset==null?"":routes.toString(),
                "bus",selected[0],"tram",selected[1],"trolley",selected[2])))
            error(new IllegalStateException("Не удалось сохранить фильтр для классической карты"));
    }
    private void apply(Preset preset){
        if(preset==null){mobility.setPresetColors(Collections.emptyMap());mobility.setFilters(true,true,true,Collections.emptySet());return;}
        boolean[] types=types(preset);
        mobility.setPresetColors(colors(preset));
        mobility.setFilters(types[0],types[1],types[2],keys(preset));
    }
    private List<Route> current(){
        Set<String> numbers=mobility.numbers();boolean[] selected=mobility.types();List<Route> routes=new ArrayList<>();
        for(String number:numbers){int separator=number.indexOf(':');String key=separator>0?number.substring(0,separator):"";
            int kind=typeIndex(key);
            if(kind>=0)routes.add(new Route(TYPES[kind],number.substring(separator+1),COLORS[kind]));
            else for(int i=0;i<selected.length;i++)if(selected[i])routes.add(new Route(TYPES[i],number,COLORS[i]));
            if(routes.size()>=MAX)break;
        }
        routes.sort(java.util.Comparator.comparing(Route::key));
        return routes.size()>MAX?new ArrayList<>(routes.subList(0,MAX)):routes;
    }
    private void edit(Preset existing){run(()->{
        LinearLayout content=column();EditText name=SlintRender.edit(activity);name.setSingleLine(true);name.setHint("Название набора");
        name.setText(existing==null?"":existing.name());name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(48)});content.addView(name);
        LinearLayout list=column();list.setPadding(0,0,0,0);content.addView(list);
        List<RouteRow> rows=new ArrayList<>();List<Route> base=existing==null?current():existing.routes();
        if(base.isEmpty())addRow(list,rows,new Route("bus","",COLORS[0]));else for(Route route:base)addRow(list,rows,route);
        button(content,"Добавить маршрут",()->{if(rows.size()<MAX)addRow(list,rows,new Route("bus","",COLORS[0]));else error(new IllegalArgumentException("Можно добавить не больше 20 маршрутов"));});
        if(existing!=null)button(content,"Удалить набор",()->new SlintAlert.Builder(activity, dark()).setTitle("Удалить набор?")
            .setMessage(existing.name()).setNegativeButton("Отмена",null).setPositiveButton("Удалить",(d,w)->run(()->{State current=store.read();boolean wasSelected=selected(current,existing);store.remove(existing.id());if(wasSelected)applyAndShare(null);menu();})).show());
        ScrollView scroll=new ScrollView(activity);scroll.addView(content);
        SlintAlert editor=new SlintAlert.Builder(activity, dark()).setTitle(existing==null?"Новый набор":"Изменить набор")
            .setView(scroll).setNegativeButton("Отмена",(d,w)->menu()).setPositiveButton("Сохранить",null).create();
        show(editor);
        if(editor.getButton(SlintAlert.BUTTON_POSITIVE)==null)return;
        editor.getButton(SlintAlert.BUTTON_POSITIVE).setOnClickListener(v->run(()->{
            List<Route> routes=new ArrayList<>();for(RouteRow row:rows)routes.add(row.route());
            Preset preset=normalize(existing==null?UUID.randomUUID().toString():existing.id(),name.getText().toString(),routes);
            boolean wasSelected=existing!=null&&selected(store.read(),existing);
            store.save(preset,existing!=null);if(wasSelected)applyAndShare(preset);
            menu();
        }));
    });}
    private void addRow(LinearLayout list,List<RouteRow> rows,Route route){
        LinearLayout wrapper=new LinearLayout(activity);wrapper.setOrientation(LinearLayout.VERTICAL);wrapper.setPadding(dp(4),dp(6),dp(4),dp(6));list.addView(wrapper);
        Spinner types=SlintRender.spinner(activity);ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,LABELS);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);types.setAdapter(adapter);types.setSelection(typeIndex(route.type()));wrapper.addView(types);
        LinearLayout row=new LinearLayout(activity);wrapper.addView(row);EditText number=SlintRender.edit(activity);number.setSingleLine(true);number.setHint("Номер маршрута");number.setText(route.number());
        number.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(12)});row.addView(number,new LinearLayout.LayoutParams(0,ViewGroup.LayoutParams.WRAP_CONTENT,1f));
        Button color=SlintRender.button(activity);color.setText("Цвет");color.setAllCaps(false);row.addView(color);Button remove=SlintRender.button(activity);remove.setText("−");row.addView(remove,new LinearLayout.LayoutParams(dp(48),ViewGroup.LayoutParams.WRAP_CONTENT));
        RouteRow controls=new RouteRow(types,number,color,route.color());rows.add(controls);controls.tint();
        color.setOnClickListener(v->palette(controls));remove.setOnClickListener(v->{list.removeView(wrapper);rows.remove(controls);});
    }
    private void palette(RouteRow item){
        LinearLayout list=column();for(String color:COLORS){Button b=SlintRender.button(activity);b.setText(color);b.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor(color)));b.setTextColor(Color.WHITE);b.setAllCaps(false);list.addView(b);b.setTag(color);}
        SlintAlert choose=new SlintAlert.Builder(activity, dark()).setTitle("Цвет маршрута").setView(list).setNegativeButton("Отмена",null).create();
        for(int i=0;i<list.getChildCount();i++){View b=list.getChildAt(i);b.setOnClickListener(v->{item.color=(String)v.getTag();item.tint();choose.dismiss();});}
        choose.show();
    }
    private static final class RouteRow {
        final Spinner type;final EditText number;final Button swatch;String color;
        RouteRow(Spinner type,EditText number,Button swatch,String color){this.type=type;this.number=number;this.swatch=swatch;this.color=color;}
        void tint(){swatch.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor(color)));swatch.setTextColor(Color.WHITE);}
        Route route(){return new Route(TYPES[type.getSelectedItemPosition()],number.getText().toString(),color);}
    }
}
