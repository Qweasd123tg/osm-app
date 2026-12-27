package app.sloi.map;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.FrameLayout;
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
    private static final String[] DEFAULT_COLORS={"#3974d5","#bb4853","#168a85","#8253b0","#b76c18"};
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
        State save(Preset preset,boolean exists){return save(preset,exists,false);}
        State saveAndSelect(Preset preset,boolean exists){return save(preset,exists,true);}
        private State save(Preset preset,boolean exists,boolean select){return update(old->{
            List<Preset> updated=new ArrayList<>(old.presets());int index=-1;
            for(int i=0;i<updated.size();i++)if(updated.get(i).id().equals(preset.id())){index=i;break;}
            if(exists&&index<0)throw new IllegalArgumentException("Набор транспорта не найден");
            if(index>=0)updated.set(index,preset);
            else {if(updated.size()>=MAX)throw new IllegalArgumentException("Можно сохранить не больше 20 наборов");updated.add(preset);}
            return new State(updated,select?preset.id():old.activeId());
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
    private int ink(){return dark()?0xffe7e9ed:0xff1e2430;}
    private int muted(){return dark()?0xffa6adb9:0xff606a7b;}
    private int accent(){return dark()?0xffbdd2f8:0xff224f9e;}
    private int container(){return dark()?0xff2a2f38:0xfff0f3f8;}
    private int paper(){return dark()?0xff1e2127:Color.WHITE;}
    private GradientDrawable fill(int color,int radius){
        GradientDrawable shape=new GradientDrawable();shape.setColor(color);shape.setCornerRadius(dp(radius));return shape;
    }
    private LinearLayout column(){
        LinearLayout root=new LinearLayout(activity);root.setOrientation(LinearLayout.VERTICAL);return root;
    }
    private TextView text(String title,int size,int color){
        TextView label=SlintRender.text(activity);label.setText(title);label.setTextSize(size);label.setTextColor(color);
        label.setGravity(Gravity.CENTER_VERTICAL);return label;
    }
    private Button button(String title,String mark,int color,int background){
        Button b=SlintRender.button(activity);b.setText(title);b.setAllCaps(false);b.setTextSize(14);
        b.setTextColor(color);b.setBackground(fill(background,16));b.setMinWidth(0);b.setMinimumWidth(0);
        b.setMinHeight(dp(44));b.setMinimumHeight(dp(44));b.setElevation(0);b.setStateListAnimator(null);
        b.setPadding(dp(9),0,dp(9),0);if(mark!=null)SlintRender.icon(b,mark,color,dp(20));return b;
    }
    private void spaced(LinearLayout group,View child,int top,int height){
        LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(-1,height<0?height:dp(height));
        bounds.topMargin=dp(top);group.addView(child,bounds);
    }
    private SlintAlert page(LinearLayout content,Runnable back){
        LinearLayout root=column();
        LinearLayout header=new LinearLayout(activity);header.setGravity(Gravity.CENTER_VERTICAL);
        Button arrow=button("","BACK",ink(),Color.TRANSPARENT);arrow.setContentDescription("Назад");
        arrow.setOnClickListener(v->back.run());header.addView(arrow,dp(44),dp(48));
        TextView title=text("Наборы транспорта",20,ink());title.setTypeface(null,Typeface.BOLD);
        header.addView(title,new LinearLayout.LayoutParams(0,dp(52),1));
        root.addView(header,-1,dp(56));
        ScrollView scroll=new ScrollView(activity);scroll.setFillViewport(false);
        content.setPadding(dp(6),dp(8),dp(6),dp(12));
        scroll.addView(content,-1,-2);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        root.setFocusableInTouchMode(true);root.requestFocus();
        return new SlintAlert.Builder(activity,dark()).setFullScreen(true).setScrollContent(false)
            .setView(root).setOnCancelListener(d->back.run()).create();
    }
    private void show(SlintAlert next){
        if(dialog!=null)dialog.dismiss();dialog=next;next.setOnDismissListener(v->{if(dialog==next)dialog=null;});next.show();
    }
    private void finish(Runnable returnTo){
        SlintAlert previous=dialog;dialog=null;if(previous!=null)previous.dismiss();
        if(returnTo!=null)returnTo.run();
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
    void newPreset(){newPreset(null);}
    void newPreset(Runnable returnTo){edit(null,returnTo);}
    void menu(){menu(null);}
    void menu(Runnable returnTo){run(()->{
        State state=store.read();LinearLayout content=column();
        if(state.presets().isEmpty())spaced(content,text("Здесь будут ваши наборы маршрутов.",14,muted()),0,44);
        for(Preset preset:state.presets()){
            LinearLayout row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);row.setPadding(0,dp(14),0,dp(14));
            LinearLayout copy=column();
            TextView title=text(preset.name(),15,ink());title.setSingleLine();title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            title.setTypeface(null,Typeface.BOLD);copy.addView(title,-1,dp(24));spaced(copy,preview(preset,false),6,-2);
            row.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
            TextView next=text("",20,muted());SlintRender.icon(next,"CHEVRON",muted(),dp(21));
            row.addView(next,new LinearLayout.LayoutParams(dp(28),dp(44)));
            row.setOnClickListener(v->edit(preset,returnTo));row.setFocusable(true);content.addView(row,-1,-2);
            View divider=new View(activity);divider.setBackgroundColor(dark()?0xff373e49:0xffdde2eb);content.addView(divider,-1,dp(1));
        }
        Button create=button("Создать набор",null,dark()?0xff142d54:Color.WHITE,dark()?0xff9abbf5:0xff305fbc);
        create.setOnClickListener(v->edit(null,returnTo));spaced(content,create,16,48);
        show(page(content,()->finish(returnTo)));
    });}

    View preview(Preset preset,boolean selected){
        LinearLayout flow=column();
        // Each row wraps at the allocated width, including the editor chevron column.
        FlowChips chips=new FlowChips();
        for(Route route:preset.routes()){
            TextView chip=text(route.number(),14,ink());chip.setTypeface(null,Typeface.BOLD);chip.setSingleLine();
            chip.setPadding(dp(7),0,dp(7),0);chip.setBackground(fill(selected?paper():container(),8));
            chip.setCompoundDrawablePadding(dp(4));
            String mark=switch(route.type()){case "tram"->"TRAM";case "trolley"->"TROLLEY";default->"CITYBUS";};
            SlintRender.icon(chip,mark,Color.parseColor(route.color()),dp(18));
            chips.addView(chip,new ViewGroup.LayoutParams(-2,dp(28)));
        }
        flow.addView(chips,-1,-2);return flow;
    }
    private final class FlowChips extends ViewGroup {
        FlowChips(){super(activity);}
        @Override protected void onMeasure(int w,int h){
            int width=MeasureSpec.getSize(w),x=0,y=0,height=dp(28),gap=dp(6);
            for(int i=0;i<getChildCount();i++){
                View child=getChildAt(i);child.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(height,MeasureSpec.EXACTLY));
                int size=child.getMeasuredWidth();if(x>0&&x+size>width){x=0;y+=height+gap;}
                x+=size+gap;
            }
            setMeasuredDimension(width,getChildCount()==0?0:y+height);
        }
        @Override protected void onLayout(boolean changed,int left,int top,int right,int bottom){
            int x=0,y=0,height=dp(28),gap=dp(6);
            for(int i=0;i<getChildCount();i++){
                View child=getChildAt(i);int size=child.getMeasuredWidth();
                if(x>0&&x+size>right-left){x=0;y+=height+gap;}
                child.layout(x,y,x+size,y+height);x+=size+gap;
            }
        }
    }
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
    private void edit(Preset existing,Runnable returnTo){run(()->{
        LinearLayout content=column();
        LinearLayout heading=new LinearLayout(activity);heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=text(existing==null?"Новый набор":"Изменить набор",18,ink());title.setTypeface(null,Typeface.BOLD);
        heading.addView(title,new LinearLayout.LayoutParams(0,dp(44),1));
        Button cancel=button("Отмена",null,accent(),Color.TRANSPARENT);
        cancel.setOnClickListener(v->menu(returnTo));heading.addView(cancel,-2,dp(44));content.addView(heading,-1,dp(44));
        spaced(content,text("Название",12,muted()),10,20);
        EditText name=SlintRender.edit(activity);name.setSingleLine(true);name.setHint("Например, На работу");
        name.setContentDescription("Название набора");name.setText(existing==null?"":existing.name());
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(48)});
        spaced(content,name,6,48);
        LinearLayout list=column();spaced(content,list,14,-2);
        List<RouteRow> rows=new ArrayList<>();
        Map<String,List<String>> suggestions=new HashMap<>();
        Button add=button("Добавить маршрут",null,ink(),container());
        Runnable relabel=()->{
            for(int i=0;i<rows.size();i++)rows.get(i).describe(i+1);
            add.setEnabled(rows.size()<MAX);
        };
        List<Route> base=existing==null?List.of(new Route("bus","",DEFAULT_COLORS[0])):existing.routes();
        for(Route route:base)addRow(list,rows,route,suggestions,relabel);
        relabel.run();
        add.setOnClickListener(v->{if(rows.size()<MAX)addRow(list,rows,
            new Route("bus","",DEFAULT_COLORS[rows.size()%DEFAULT_COLORS.length]),suggestions,relabel);});
        spaced(content,add,14,44);
        TextView status=text("",13,dark()?0xffffb4ab:0xffb3261e);
        status.setVisibility(View.GONE);
        LinearLayout actions=new LinearLayout(activity);
        Button save=button("Сохранить",null,dark()?0xff142d54:Color.WHITE,dark()?0xff9abbf5:0xff305fbc);
        actions.addView(save,new LinearLayout.LayoutParams(existing==null?-1:0,dp(48),existing==null?0:1));
        if(existing!=null){
            Button remove=button("Удалить набор",null,dark()?0xffffb4ab:0xffb3261e,container());
            LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(0,dp(48),1);bounds.leftMargin=dp(8);
            actions.addView(remove,bounds);
            remove.setOnClickListener(v->new SlintAlert.Builder(activity,dark()).setTitle("Удалить набор?")
                .setMessage(existing.name()).setNegativeButton("Отмена",null)
                .setPositiveButton("Удалить",(d,w)->run(()->{
                    State state=store.read();boolean wasActive=existing.id().equals(state.activeId());
                    boolean wasEnabled=mobility.liveEnabled();store.remove(existing.id());
                    if(wasActive){
                        applyAndShare(null);
                        if(!wasEnabled){
                            mobility.toggleLive(false);
                            activity.getSharedPreferences("vulkan-map",NativeMapActivity.MODE_PRIVATE).edit().putBoolean("live",false).apply();
                            modules.save("spb-live",false,object("route","","routes","","bus",true,"tram",true,"trolley",true));
                        }
                    }
                    menu(returnTo);
                })).show());
        }
        spaced(content,actions,14,48);spaced(content,status,10,-2);
        SlintAlert editor=page(content,()->menu(returnTo));show(editor);
        save.setOnClickListener(v->{
            try{
                List<Route> routes=new ArrayList<>();for(RouteRow row:rows)routes.add(row.route());
                Preset preset=normalize(existing==null?UUID.randomUUID().toString():existing.id(),name.getText().toString(),routes);
                store.saveAndSelect(preset,existing!=null);applyAndShare(preset);menu(returnTo);
            }catch(RuntimeException e){
                status.setText(e.getMessage()==null?"Не удалось сохранить набор":e.getMessage());status.setVisibility(View.VISIBLE);
            }
        });
        loadNumbers(editor,suggestions,rows);
    });}

    private void loadNumbers(SlintAlert editor,Map<String,List<String>> suggestions,List<RouteRow> rows){
        new Thread(()->{
            TransitPackStore packs=new TransitPackStore(activity.getFilesDir());
            try{
                JSONObject record=packs.record();if(record==null)return;
                try(var stream=packs.open(record.optString("version")+"/index.json")){
                    if(stream==null)return;
                    JSONArray routes=new JSONObject(new String(NativeOffline.read(stream,4*1024*1024),java.nio.charset.StandardCharsets.UTF_8)).getJSONArray("routes");
                    Map<String,List<String>> local=new HashMap<>();
                    for(int i=0;i<routes.length();i++){
                        JSONObject row=routes.getJSONObject(i);
                        String type=row.optString("type"),number=row.optString("number");
                        if(typeIndex(type)<0||number.isEmpty())continue;
                        List<String> found=local.computeIfAbsent(type,key->new ArrayList<>());
                        if(!found.contains(number))found.add(number);
                    }
                    local.values().forEach(list->list.sort(java.util.Comparator.naturalOrder()));
                    activity.runOnUiThread(()->{if(dialog!=editor)return;suggestions.putAll(local);for(RouteRow row:rows)row.suggest(suggestions);});
                }
            }catch(Exception ignored){}
        },"preset-route-numbers").start();
    }

    private void addRow(LinearLayout list,List<RouteRow> rows,Route route,Map<String,List<String>> suggestions,Runnable relabel){
        LinearLayout row=new LinearLayout(activity);row.setGravity(Gravity.CENTER_VERTICAL);spaced(list,row,rows.isEmpty()?0:8,48);
        boolean narrow=activity.getResources().getDisplayMetrics().widthPixels/activity.getResources().getDisplayMetrics().density<360;
        int gap=narrow?4:6;
        Spinner types=SlintRender.spinner(activity);ArrayAdapter<String> adapter=new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,LABELS);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);types.setAdapter(adapter);types.setSelection(typeIndex(route.type()));
        types.setPadding(dp(7),0,dp(11),0);types.setPrompt("Тип транспорта");
        row.addView(types,new LinearLayout.LayoutParams(dp(narrow?98:108),dp(44)));
        AutoCompleteTextView number=new AutoCompleteTextView(activity);
        number.setTextSize(16);number.setTextColor(ink());number.setHintTextColor(muted());number.setBackground(fill(container(),16));
        number.setPadding(dp(11),0,dp(11),0);number.setSingleLine(true);number.setHint("Номер");number.setText(route.number());number.setThreshold(1);
        number.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(12)});
        LinearLayout.LayoutParams input=new LinearLayout.LayoutParams(0,dp(44),1);input.leftMargin=dp(gap);row.addView(number,input);
        FrameLayout swatch=new FrameLayout(activity);swatch.setBackground(fill(container(),14));swatch.setPadding(dp(6),dp(6),dp(6),dp(6));
        View sample=new View(activity);swatch.addView(sample,new FrameLayout.LayoutParams(-1,-1));
        swatch.setFocusable(true);
        LinearLayout.LayoutParams swatchBounds=new LinearLayout.LayoutParams(dp(narrow?40:44),dp(44));swatchBounds.leftMargin=dp(gap);row.addView(swatch,swatchBounds);
        Button remove=button("","CLOSE",muted(),Color.TRANSPARENT);remove.setPadding(0,0,0,0);
        LinearLayout.LayoutParams removeBounds=new LinearLayout.LayoutParams(dp(narrow?32:36),dp(44));removeBounds.leftMargin=dp(gap);row.addView(remove,removeBounds);
        RouteRow controls=new RouteRow(types,number,swatch,sample,remove,route.color());rows.add(controls);controls.tint();
        swatch.setOnClickListener(v->palette(controls));remove.setOnClickListener(v->{list.removeView(row);rows.remove(controls);relabel.run();});
        types.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){
            public void onItemSelected(AdapterView<?> parent,View view,int position,long id){controls.suggest(suggestions);}
            public void onNothingSelected(AdapterView<?> parent){}
        });
        controls.suggest(suggestions);relabel.run();
    }
    private void palette(RouteRow item){
        LinearLayout list=column();EditText hex=SlintRender.edit(activity);hex.setSingleLine(true);hex.setText(item.color);hex.setHint("#RRGGBB");
        hex.setContentDescription("Другой цвет, HEX");
        LinearLayout options=new LinearLayout(activity);list.addView(options,-1,dp(48));LinearLayout row=options;
        List<String> palette=new ArrayList<>(Arrays.asList(DEFAULT_COLORS));palette.addAll(Arrays.asList(COLORS));
        for(int i=0;i<palette.size();i++){
            if(i>0&&i%5==0){row=new LinearLayout(activity);spaced(list,row,8,48);}
            String color=palette.get(i);
            Button b=button("",null,Color.WHITE,Color.parseColor(color));b.setContentDescription("Цвет "+color);
            LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(0,dp(40),1);bounds.rightMargin=dp(5);row.addView(b,bounds);
            b.setOnClickListener(v->hex.setText(color));
        }
        spaced(list,hex,12,48);
        SlintAlert choose=new SlintAlert.Builder(activity,dark()).setTitle("Цвет маршрута").setView(list)
            .setNegativeButton("Отмена",null).setPositiveButton("Применить",null).create();
        choose.show();
        choose.getButton(SlintAlert.BUTTON_POSITIVE).setOnClickListener(v->{
            String value=hex.getText().toString().trim();if(!value.startsWith("#"))value="#"+value;
            if(!value.matches("#[0-9a-fA-F]{6}")){hex.setError("Введите цвет #RRGGBB");return;}
            item.color=value;item.tint();choose.dismiss();
        });
    }
    private final class RouteRow {
        final Spinner type;final AutoCompleteTextView number;final FrameLayout swatch;final View sample;final Button remove;String color;
        RouteRow(Spinner type,AutoCompleteTextView number,FrameLayout swatch,View sample,Button remove,String color){
            this.type=type;this.number=number;this.swatch=swatch;this.sample=sample;this.remove=remove;this.color=color;
        }
        void describe(int index){
            type.setContentDescription("Тип транспорта "+index);number.setContentDescription("Номер маршрута "+index);
            swatch.setContentDescription("Цвет маршрута "+index+": "+color);remove.setContentDescription("Удалить маршрут "+index);
        }
        void tint(){sample.setBackground(fill(Color.parseColor(color),9));}
        void suggest(Map<String,List<String>> suggestions){
            int index=type.getSelectedItemPosition();if(index<0)return;
            List<String> found=suggestions.get(TYPES[index]);
            number.setAdapter(new ArrayAdapter<>(activity,android.R.layout.simple_dropdown_item_1line,found==null?List.of():found));
        }
        Route route(){return new Route(TYPES[type.getSelectedItemPosition()],number.getText().toString(),color);}
    }
}
