package app.sloi.map;

import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Rect;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.inputmethod.InputMethodManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.AutoCompleteTextView;
import android.widget.FrameLayout;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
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
    static final class DraftError extends IllegalArgumentException {
        static final int NAME=-1, ROUTES=-2;
        final int field;

        DraftError(int field,String message) {
            super(message);
            this.field=field;
        }
    }

    static String normalizeColor(String raw) {
        String value=raw==null?"":raw.trim();
        if(!value.startsWith("#"))value="#"+value;
        if(!value.matches("#[0-9a-fA-F]{6}"))
            throw new IllegalArgumentException("Введите цвет #RRGGBB");
        return value.toLowerCase(Locale.ROOT);
    }

    static Preset normalize(String id,String title,List<Route> routes){
        if(id==null||!id.matches("[a-zA-Z0-9-]{1,64}"))throw new IllegalArgumentException("Набор транспорта не найден");
        String name;
        try {
            name=normalizeText(title,48,"Введите название от 1 до 48 символов");
        } catch(IllegalArgumentException error) {
            throw new DraftError(DraftError.NAME,error.getMessage());
        }
        if(routes.isEmpty()||routes.size()>MAX)
            throw new DraftError(DraftError.ROUTES,"Добавьте от 1 до 20 маршрутов");
        Set<String> seen=new HashSet<>();
        List<Route> validated=new ArrayList<>();
        for(int i=0;i<routes.size();i++){
            Route route=routes.get(i);
            if(typeIndex(route.type())<0 || route.color()==null || !route.color().matches("#[0-9a-fA-F]{6}"))
                throw new DraftError(i,"Неверный вид или цвет маршрута");
            String number;
            try {
                number=normalizeText(route.number(),12,"Введите номер маршрута от 1 до 12 символов");
            } catch(IllegalArgumentException error) {
                throw new DraftError(i,error.getMessage());
            }
            Route clean=new Route(route.type(),number,normalizeColor(route.color()));
            if(!seen.add(clean.key()))
                throw new DraftError(i,"Этот маршрут уже добавлен в набор");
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
    private MaterialPalette palette(){return MaterialPalette.of(dark());}
    private int ink(){return palette().ink;}
    private int muted(){return palette().muted;}
    private int accent(){return palette().accent;}
    private int container(){return palette().container;}
    private int paper(){return palette().surface;}
    private GradientDrawable fill(int color,int radius){
        GradientDrawable shape=new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }
    private GradientDrawable groupedShape(int color,boolean first,boolean last) {
        GradientDrawable shape=fill(color,0);
        float top=dp(first?20:4), bottom=dp(last?20:4);
        shape.setCornerRadii(new float[]{top,top,top,top,bottom,bottom,bottom,bottom});
        return shape;
    }
    private RippleDrawable ripple(GradientDrawable background,GradientDrawable mask,int foreground) {
        int stateColor=(foreground&0xffffff)|0x1f000000;
        return new RippleDrawable(ColorStateList.valueOf(stateColor),background,mask);
    }
    private void groupBackground(View view,int color,boolean first,boolean last,boolean pressable) {
        if(pressable) view.setBackground(ripple(groupedShape(color,first,last),
            groupedShape(Color.WHITE,first,last),ink()));
        else view.setBackground(groupedShape(color,first,last));
    }
    private LinearLayout column(){
        LinearLayout root=new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        return root;
    }
    private LinearLayout horizontal(){
        LinearLayout row=new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }
    private TextView text(String title,int size,int color){
        TextView label=SlintRender.text(activity);
        label.setText(title);
        label.setTextSize(size);
        label.setTextColor(color);
        label.setGravity(Gravity.CENTER_VERTICAL);
        return label;
    }
    private TextView supporting() {
        TextView label=text("",13,palette().error);
        label.setVisibility(View.GONE);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        label.setPadding(dp(12),dp(4),dp(12),dp(4));
        return label;
    }
    private Button button(String title,String mark,int color,int background){
        Button b=SlintRender.button(activity);
        b.setText(title);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[0]},
            new int[]{(color&0xffffff)|0x61000000,color}));
        b.setBackground(ripple(fill(background,24),fill(Color.WHITE,24),color));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setElevation(0);
        b.setStateListAnimator(null);
        b.setPadding(dp(title.isEmpty()?0:12),dp(8),dp(title.isEmpty()?0:12),dp(8));
        if(mark!=null)SlintRender.icon(b,mark,color,dp(title.isEmpty()?24:20));
        return b;
    }
    private void spaced(LinearLayout group,View child,int top,int height){
        LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(-1,height<0?height:dp(height));
        bounds.topMargin=dp(top);
        group.addView(child,bounds);
    }
    private void section(LinearLayout group,String title,int top) {
        TextView label=text(title,14,accent());
        label.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        label.setPadding(dp(4),dp(4),0,dp(4));
        if(android.os.Build.VERSION.SDK_INT>=28)label.setAccessibilityHeading(true);
        spaced(group,label,top,-2);
    }
    private boolean alive(){return !activity.isFinishing()&&!activity.isDestroyed();}
    private boolean active(SlintAlert owner){return alive()&&owner!=null&&dialog==owner&&owner.isShowing();}

    private final class Page {
        final SlintAlert window;
        final LinearLayout root=column();
        final ScrollView scroll=new ScrollView(activity);

        Page(String title,LinearLayout content,View footer,Runnable back){
            LinearLayout header=horizontal();
            Button arrow=button("","BACK",ink(),Color.TRANSPARENT);
            arrow.setContentDescription("Назад");
            TextView heading=text(title,22,ink());
            heading.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            heading.setPadding(dp(12),dp(6),0,dp(6));
            if(android.os.Build.VERSION.SDK_INT>=28)heading.setAccessibilityHeading(true);
            header.addView(arrow,dp(48),dp(48));
            header.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
            header.setMinimumHeight(dp(56));
            root.addView(header,-1,-2);
            scroll.setFillViewport(false);
            content.setPadding(dp(2),dp(12),dp(2),dp(16));
            scroll.addView(content,-1,-2);
            root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
            if(footer!=null) {
                footer.setPadding(dp(2),dp(8),dp(2),0);
                root.addView(footer,-1,-2);
            }
            root.setFocusableInTouchMode(true);
            root.requestFocus();
            window=new SlintAlert.Builder(activity,dark()).setFullScreen(true).setScrollContent(false)
                .setView(root).setOnCancelListener(d->{if(alive()&&dialog==d)back.run();}).create();
            arrow.setOnClickListener(v->{if(active(window))back.run();});
        }
    }
    private void show(SlintAlert next){
        if(!alive())return;
        SlintAlert previous=dialog;
        dialog=next;
        if(previous!=null)SlintMotion.replace(previous);
        next.setOnDismissListener(v->{if(dialog==next)dialog=null;});
        next.show();
    }
    private void finish(Runnable returnTo){
        SlintAlert previous=dialog;
        dialog=null;
        if(previous!=null)SlintMotion.replace(previous);
        if(alive()&&returnTo!=null)returnTo.run();
    }
    private void error(RuntimeException e){
        if(alive())Toast.makeText(activity,message(e),Toast.LENGTH_LONG).show();
    }
    private static String message(RuntimeException e){
        return e.getMessage()==null?"Не удалось выполнить действие":e.getMessage();
    }
    private void run(Runnable action){if(alive())try{action.run();}catch(RuntimeException e){error(e);}}

    private void updateError(TextView label,String message) {
        label.setText(message);
        label.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);
    }
    private void inputStyle(EditText field,int background,boolean error) {
        GradientDrawable idle=fill(background,12);
        GradientDrawable focused=fill(background,12);
        if(error) {
            idle.setStroke(dp(1),palette().error);
            focused.setStroke(dp(2),palette().error);
        } else focused.setStroke(dp(2),palette().primary);
        StateListDrawable states=new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused},focused);
        states.addState(new int[0],idle);
        field.setBackground(states);
        field.setTextColor(ink());
        field.setHintTextColor(muted());
        field.setMinHeight(dp(56));
        field.setPadding(dp(14),dp(10),dp(14),dp(10));
    }
    private void watchInput(EditText field,Runnable changed) {
        field.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){changed.run();}
            public void afterTextChanged(Editable s){}
        });
    }
    private void hideKeyboard(View source) {
        InputMethodManager ime=activity.getSystemService(InputMethodManager.class);
        if(ime!=null)ime.hideSoftInputFromWindow(source.getWindowToken(),0);
    }
    private void focus(EditText field,SlintAlert owner,TextView supporting) {
        field.requestFocus();
        field.postDelayed(()->{
            if(!active(owner)||!field.hasFocus())return;
            int extra=supporting!=null&&supporting.getVisibility()==View.VISIBLE?supporting.getHeight():0;
            field.requestRectangleOnScreen(new Rect(0,0,field.getWidth(),field.getHeight()+extra),false);
            InputMethodManager ime=activity.getSystemService(InputMethodManager.class);
            if(ime!=null)ime.showSoftInput(field,InputMethodManager.SHOW_IMPLICIT);
        },100);
    }
    State panelState() {
        try { return store.read(); }
        catch (RuntimeException error) { return new State(Collections.emptyList(),null); }
    }
    boolean panelSelected(Preset preset) { return selected(panelState(),preset); }
    void panelChoose(String id) { run(()->{
        State chosen=store.select(id);
        applyAndShare(id==null?null:chosen.find(id));
    }); }
    // A manual selection replaces the *active* filter, never a saved set.
    boolean selectTypes(boolean[] types) {
        try {
            if(store.read().activeId()!=null)store.select(null);
            if(!mobility.numbers().isEmpty())mobility.setPresetColors(Collections.emptyMap());
            mobility.setFilters(types[0],types[1],types[2],Collections.emptySet());
            return true;
        } catch(RuntimeException error) {
            error(error);
            return false;
        }
    }
    private final class MenuSession {
        final Runnable returnTo;
        int scroll;

        MenuSession(Runnable returnTo){this.returnTo=returnTo;}
    }
    void newPreset(){newPreset(null);}
    void newPreset(Runnable returnTo){edit(null,new MenuSession(returnTo));}
    void menu(){menu((Runnable)null);}
    void menu(Runnable returnTo){menu(new MenuSession(returnTo));}
    private void menu(MenuSession session){run(()->{
        State state=store.read();
        LinearLayout content=column();
        MaterialPalette colors=palette();
        if(state.presets().isEmpty()){
            TextView empty=text("Здесь будут ваши наборы маршрутов.",16,muted());
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(16),dp(32),dp(16),dp(32));
            content.addView(empty,-1,-2);
        }
        LinearLayout footer=column();
        Button create=button("Создать набор","PLUS",colors.onPrimary,colors.primary);
        create.setEnabled(state.presets().size()<MAX);
        create.setAlpha(create.isEnabled()?1f:.48f);
        footer.addView(create,-1,-2);
        if(state.presets().size()>=MAX){
            TextView limit=text("Достигнут лимит — 20 наборов",13,muted());
            limit.setGravity(Gravity.CENTER);
            spaced(footer,limit,4,-2);
        }
        Page page=new Page("Наборы транспорта",content,footer,()->finish(session.returnTo));
        for(int i=0;i<state.presets().size();i++){
            Preset preset=state.presets().get(i);
            boolean active=selected(state,preset);
            LinearLayout row=horizontal();
            row.setMinimumHeight(dp(64));
            row.setPadding(dp(16),dp(12),dp(12),dp(12));
            groupBackground(row,active?colors.selected:colors.container,i==0,i==state.presets().size()-1,true);
            LinearLayout copy=column();
            TextView title=text(preset.name(),16,active?colors.onSelected:colors.ink);
            title.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            copy.addView(title,-1,-2);
            if(active) {
                TextView shown=text("На карте",12,colors.onSelected);
                spaced(copy,shown,3,-2);
            }
            spaced(copy,preview(preset,true),8,-2);
            row.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
            TextView next=text("",20,active?colors.onSelected:colors.muted);
            SlintRender.icon(next,"CHEVRON",active?colors.onSelected:colors.muted,dp(24));
            next.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams arrow=new LinearLayout.LayoutParams(dp(28),dp(48));
            arrow.leftMargin=dp(12);
            row.addView(next,arrow);
            row.setContentDescription(preset.name()+(active?", на карте. ":". ")+preset.preview()+". Изменить набор");
            copy.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            row.setOnClickListener(v->{
                if(!active(page.window))return;
                session.scroll=page.scroll.getScrollY();
                edit(preset,session);
            });
            row.setFocusable(true);
            spaced(content,row,i==0?0:3,-2);
        }
        create.setOnClickListener(v->{
            if(!active(page.window))return;
            session.scroll=page.scroll.getScrollY();
            edit(null,session);
        });
        show(page.window);
        page.scroll.post(()->{if(active(page.window))page.scroll.scrollTo(0,session.scroll);});
    });}

    private static String transportMark(String type) {
        return switch(type){case "tram"->"TRAM";case "trolley"->"TROLLEY";default->"CITYBUS";};
    }

    View preview(Preset preset,boolean selected){
        FlowChips chips=new FlowChips();
        int bg=selected?paper():container();
        for(Route route:preset.routes()){
            TextView chip=text(route.number(),14,ink());
            chip.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            chip.setSingleLine();
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setPadding(dp(9),dp(4),dp(9),dp(4));
            chip.setMinHeight(dp(32));
            chip.setBackground(fill(bg,8));
            chip.setCompoundDrawablePadding(dp(5));
            int color=Color.parseColor(route.color());
            // Keep the chosen transport hue, but ensure it remains visible on
            // light/dark surfaces even when the route's custom color is white.
            int tint=contrastTint(color,bg,ink());
            SlintRender.icon(chip,transportMark(route.type()),tint,dp(18));
            chip.setContentDescription(route.label());
            chips.addView(chip,new ViewGroup.LayoutParams(-2,-2));
        }
        return chips;
    }
    static int contrastTint(int color,int background,int foreground) {
        double base=Color.luminance(background);
        int adjusted=color;
        for(int i=0;i<10;i++){
            double l=Color.luminance(adjusted);
            if((Math.max(l,base)+.05)/(Math.min(l,base)+.05)>=3)return adjusted;
            adjusted=androidx.core.graphics.ColorUtils.blendARGB(color,foreground,(i+1)/10f);
        }
        // A custom color may be too close to both the palette foreground and
        // surface. Choose black/white as a last resort.
        return base>.179?Color.BLACK:Color.WHITE;
    }
    private final class FlowChips extends ViewGroup {
        FlowChips(){super(activity);}
        @Override protected void onMeasure(int w,int h){
            int width=MeasureSpec.getSize(w),x=0,y=0,lineHeight=0,gap=dp(6);
            for(int i=0;i<getChildCount();i++){
                View child=getChildAt(i);
                child.measure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.AT_MOST),
                    MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED));
                int size=child.getMeasuredWidth();
                if(x>0&&x+size>width){x=0;y+=lineHeight+gap;lineHeight=0;}
                x+=size+gap;
                lineHeight=Math.max(lineHeight,child.getMeasuredHeight());
            }
            setMeasuredDimension(width,y+lineHeight);
        }
        @Override protected void onLayout(boolean changed,int left,int top,int right,int bottom){
            int x=0,y=0,lineHeight=0,gap=dp(6);
            for(int i=0;i<getChildCount();i++){
                View child=getChildAt(i);
                int size=child.getMeasuredWidth(),height=child.getMeasuredHeight();
                if(x>0&&x+size>right-left){x=0;y+=lineHeight+gap;lineHeight=0;}
                child.layout(x,y,x+size,y+height);
                x+=size+gap;
                lineHeight=Math.max(lineHeight,height);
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
    private void edit(Preset existing,MenuSession session){run(()->{
        MaterialPalette colors=palette();
        LinearLayout content=column();
        String draftId=existing==null?UUID.randomUUID().toString():existing.id();
        section(content,"Название",0);
        EditText name=SlintRender.edit(activity);
        name.setSingleLine(true);
        name.setHint("Например, На работу");
        name.setContentDescription("Название набора");
        name.setText(existing==null?"":existing.name());
        name.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(48)});
        inputStyle(name,colors.container,false);
        spaced(content,name,4,-2);
        TextView nameError=supporting();
        content.addView(nameError,-1,-2);
        section(content,"Маршруты",20);
        LinearLayout list=column();
        spaced(content,list,4,-2);
        TextView routesError=supporting();
        Button add=button("Добавить маршрут","PLUS",colors.onSelected,colors.selected);
        spaced(content,add,8,-2);
        content.addView(routesError,-1,-2);

        List<RouteRow> rows=new ArrayList<>();
        Map<String,List<String>> suggestions=new HashMap<>();
        LinearLayout footer=column();
        TextView status=supporting();
        footer.addView(status,-1,-2);
        Button save=button("Сохранить","CHECK",colors.onPrimary,colors.primary);
        footer.addView(save,-1,-2);
        Page page=new Page(existing==null?"Новый набор":"Изменить набор",content,footer,
            ()->menu(session));
        Runnable draftChanged=()->{
            updateError(routesError,"");
            updateError(status,"");
        };
        Runnable changed=()->{
            for(int i=0;i<rows.size();i++){
                RouteRow row=rows.get(i);
                row.describe(i+1);
                groupBackground(row.card,colors.container,i==0,i==rows.size()-1,false);
                LinearLayout.LayoutParams bounds=(LinearLayout.LayoutParams)row.card.getLayoutParams();
                bounds.topMargin=dp(i==0?0:3);
                row.card.setLayoutParams(bounds);
            }
            add.setEnabled(rows.size()<MAX);
            add.setAlpha(add.isEnabled()?1f:.48f);
            draftChanged.run();
        };
        List<Route> base=existing==null?List.of(new Route("bus","",DEFAULT_COLORS[0])):existing.routes();
        for(Route route:base)addRow(list,rows,route,suggestions,changed,draftChanged,page.window);
        changed.run();
        add.setOnClickListener(v->{
            if(!active(page.window)||rows.size()>=MAX)return;
            RouteRow row=addRow(list,rows,new Route("bus","",
                DEFAULT_COLORS[rows.size()%DEFAULT_COLORS.length]),suggestions,changed,draftChanged,page.window);
            focus(row.number,page.window,row.error);
        });
        watchInput(name,()->{
            if(nameError.getVisibility()==View.VISIBLE) {
                updateError(nameError,"");
                inputStyle(name,colors.container,false);
            }
            updateError(status,"");
        });
        if(existing!=null){
            Button remove=button("Удалить набор","DELETE",colors.error,Color.TRANSPARENT);
            spaced(content,remove,24,-2);
            remove.setOnClickListener(v->{
                if(!active(page.window))return;
                hideKeyboard(name);
                new SlintAlert.Builder(activity,dark()).setTitle("Удалить набор?")
                    .setMessage(existing.name()).setNegativeButton("Отмена",null)
                    .setPositiveButton("Удалить",(d,w)->{
                        if(!active(page.window))return;
                        try {
                            State state=store.read();
                            boolean wasActive=existing.id().equals(state.activeId());
                            boolean wasEnabled=mobility.liveEnabled();
                            store.remove(existing.id());
                            if(wasActive){
                                applyAndShare(null);
                                if(!wasEnabled){
                                    mobility.toggleLive(false);
                                    activity.getSharedPreferences("vulkan-map",NativeMapActivity.MODE_PRIVATE)
                                        .edit().putBoolean("live",false).apply();
                                    modules.save("spb-live",false,object("route","","routes","",
                                        "bus",true,"tram",true,"trolley",true));
                                }
                            }
                            menu(session);
                        } catch(RuntimeException error) {
                            updateError(status,message(error));
                        }
                    }).show();
            });
        }
        save.setOnClickListener(v->{
            if(!active(page.window))return;
            updateError(nameError,"");
            inputStyle(name,colors.container,false);
            updateError(routesError,"");
            updateError(status,"");
            for(RouteRow row:rows)row.clearError();
            try{
                List<Route> routes=new ArrayList<>();
                for(RouteRow row:rows)routes.add(row.route());
                Preset preset=normalize(draftId,name.getText().toString(),routes);
                store.saveAndSelect(preset,existing!=null);
                applyAndShare(preset);
                hideKeyboard(name);
                menu(session);
            }catch(DraftError error){
                if(error.field==DraftError.NAME){
                    inputStyle(name,colors.container,true);
                    updateError(nameError,message(error));
                    focus(name,page.window,nameError);
                }else if(error.field==DraftError.ROUTES){
                    updateError(routesError,message(error));
                    hideKeyboard(name);
                    add.post(()->{if(active(page.window))routesError.requestRectangleOnScreen(
                        new Rect(0,0,routesError.getWidth(),routesError.getHeight()),false);});
                }else if(error.field>=0&&error.field<rows.size()){
                    RouteRow row=rows.get(error.field);
                    row.showError(message(error));
                    focus(row.number,page.window,row.error);
                }
            }catch(RuntimeException error){
                updateError(status,message(error));
            }
        });
        show(page.window);
        loadNumbers(page.window,suggestions,rows);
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
                    activity.runOnUiThread(()->{
                        if(!active(editor))return;
                        suggestions.putAll(local);
                        for(RouteRow row:rows)row.suggest(suggestions);
                    });
                }
            }catch(Exception ignored){}
        },"preset-route-numbers").start();
    }

    private RouteRow addRow(LinearLayout list,List<RouteRow> rows,Route route,
            Map<String,List<String>> suggestions,Runnable changed,Runnable draftChanged,SlintAlert editor){
        RouteRow controls=new RouteRow(route);
        spaced(list,controls.card,rows.isEmpty()?0:3,-2);
        rows.add(controls);
        controls.suggest(suggestions);
        controls.type.setOnClickListener(v->{
            if(!active(editor))return;
            controls.number.dismissDropDown();
            hideKeyboard(controls.number);
            new SlintAlert.Builder(activity,dark()).setTitle("Тип транспорта")
                .setSingleChoiceItems(LABELS,controls.typeIndex,(d,index)->{
                    if(active(editor)){
                        controls.typeIndex=index;
                        controls.updateType();
                        controls.suggest(suggestions);
                        controls.clearError();
                        draftChanged.run();
                    }
                    d.dismiss();
                }).setNegativeButton("Отмена",null).show();
        });
        controls.swatch.setOnClickListener(v->{
            if(active(editor)){
                controls.number.dismissDropDown();
                hideKeyboard(controls.number);
                chooseColor(controls,editor,draftChanged);
            }
        });
        controls.remove.setOnClickListener(v->{
            if(!active(editor))return;
            controls.number.dismissDropDown();
            if(controls.number.hasFocus())hideKeyboard(controls.number);
            list.removeView(controls.card);
            rows.remove(controls);
            changed.run();
        });
        watchInput(controls.number,()->{
            controls.clearError();
            draftChanged.run();
        });
        changed.run();
        return controls;
    }

    private final class ColorChoice {
        final String color;
        final FrameLayout swatch=new FrameLayout(activity);
        final TextView check;

        ColorChoice(String color) {
            this.color=color;
            int background=Color.parseColor(color);
            int mark=contrastTint(Color.WHITE,background,Color.BLACK);
            check=text("",14,mark);
            SlintRender.icon(check,"CHECK",mark,dp(24));
            swatch.addView(check,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            check.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            swatch.setFocusable(true);
        }

        void selected(boolean selected) {
            int base=Color.parseColor(color);
            GradientDrawable shape=fill(base,16);
            // A subtle outline keeps very pale and very dark colors discernible.
            shape.setStroke(dp(selected?3:1),contrastTint(selected?palette().primary:palette().outline,
                base,contrastTint(Color.WHITE,base,Color.BLACK)));
            swatch.setBackground(ripple(shape,fill(Color.WHITE,16),contrastTint(Color.WHITE,base,Color.BLACK)));
            swatch.setSelected(selected);
            swatch.setContentDescription("Цвет "+color+(selected?", выбран":""));
            check.setVisibility(selected?View.VISIBLE:View.INVISIBLE);
        }
    }

    private void chooseColor(RouteRow item,SlintAlert editor,Runnable changed){
        LinearLayout content=column();
        EditText hex=SlintRender.edit(activity);
        hex.setSingleLine(true);
        hex.setText(item.color);
        hex.setHint("#RRGGBB");
        hex.setContentDescription("Цвет в формате HEX");
        hex.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(7)});
        hex.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        inputStyle(hex,palette().container,false);
        List<String> available=new ArrayList<>(Arrays.asList(DEFAULT_COLORS));
        available.addAll(Arrays.asList(COLORS));
        List<ColorChoice> choices=new ArrayList<>();
        // Dialog width is constrained by the parent even in landscape or on a tablet.
        int width=Math.min(activity.getResources().getDisplayMetrics().widthPixels,dp(560))-dp(28);
        int columns=Math.max(1,Math.min(4,(width+dp(6))/dp(54)));
        for(int start=0;start<available.size();start+=columns){
            LinearLayout line=horizontal();
            spaced(content,line,start==0?0:6,-2);
            for(int offset=0;offset<columns;offset++){
                int index=start+offset;
                LinearLayout.LayoutParams bounds=new LinearLayout.LayoutParams(0,dp(48),1);
                if(offset>0)bounds.leftMargin=dp(6);
                if(index>=available.size()){
                    line.addView(new View(activity),bounds);
                    continue;
                }
                ColorChoice choice=new ColorChoice(available.get(index));
                choices.add(choice);
                line.addView(choice.swatch,bounds);
                choice.swatch.setOnClickListener(v->hex.setText(choice.color));
            }
        }
        section(content,"Свой цвет",16);
        LinearLayout custom=horizontal();
        custom.addView(hex,new LinearLayout.LayoutParams(0,-2,1));
        View preview=new View(activity);
        LinearLayout.LayoutParams previewBounds=new LinearLayout.LayoutParams(dp(56),dp(56));
        previewBounds.leftMargin=dp(8);
        custom.addView(preview,previewBounds);
        preview.setContentDescription("Предпросмотр цвета");
        spaced(content,custom,4,-2);
        TextView error=supporting();
        content.addView(error,-1,-2);
        Runnable update=()->{
            String candidate="";
            try { candidate=normalizeColor(hex.getText().toString()); }
            catch(IllegalArgumentException ignored) {}
            for(ColorChoice choice:choices)choice.selected(choice.color.equals(candidate));
            if(candidate.isEmpty()){
                preview.setVisibility(View.INVISIBLE);
            }else{
                int value=Color.parseColor(candidate);
                GradientDrawable shape=fill(value,12);
                shape.setStroke(dp(1),contrastTint(palette().outline,value,palette().ink));
                preview.setBackground(shape);
                preview.setVisibility(View.VISIBLE);
                preview.setContentDescription("Предпросмотр цвета "+candidate);
            }
            if(error.getVisibility()==View.VISIBLE){
                updateError(error,"");
                inputStyle(hex,palette().container,false);
            }
        };
        watchInput(hex,update);
        update.run();
        content.setFocusableInTouchMode(true);
        content.requestFocus();
        SlintAlert choose=new SlintAlert.Builder(activity,dark()).setTitle("Цвет маршрута").setView(content)
            .setNegativeButton("Отмена",null).setPositiveButton("Применить",null).create();
        choose.show();
        choose.getButton(SlintAlert.BUTTON_POSITIVE).setOnClickListener(v->{
            if(!active(editor))return;
            try {
                item.color=normalizeColor(hex.getText().toString());
                item.tint();
                item.clearError();
                changed.run();
                hideKeyboard(hex);
                choose.dismiss();
            }catch(IllegalArgumentException invalid){
                inputStyle(hex,palette().container,true);
                updateError(error,message(invalid));
                hex.requestFocus();
                hex.post(()->{
                    if(!choose.isShowing())return;
                    error.requestRectangleOnScreen(new Rect(0,0,error.getWidth(),error.getHeight()),false);
                    InputMethodManager ime=activity.getSystemService(InputMethodManager.class);
                    if(ime!=null)ime.showSoftInput(hex,InputMethodManager.SHOW_IMPLICIT);
                });
            }
        });
    }

    private final class RouteRow {
        final LinearLayout card=column();
        final Button type;
        final AutoCompleteTextView number;
        final FrameLayout swatch=new FrameLayout(activity);
        final View sample=new View(activity);
        final Button remove;
        final TextView error=supporting();
        int typeIndex, index;
        String color;

        RouteRow(Route route){
            MaterialPalette colors=palette();
            typeIndex=typeIndex(route.type());
            color=route.color();
            card.setPadding(dp(12),dp(8),dp(12),dp(12));
            LinearLayout heading=horizontal();
            type=button(LABELS[typeIndex],transportMark(route.type()),colors.onSelected,colors.selected);
            type.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            heading.addView(type,new LinearLayout.LayoutParams(0,-2,1));
            remove=button("","CLOSE",colors.muted,Color.TRANSPARENT);
            LinearLayout.LayoutParams removeBounds=new LinearLayout.LayoutParams(dp(48),dp(48));
            removeBounds.leftMargin=dp(4);
            heading.addView(remove,removeBounds);
            card.addView(heading,-1,-2);

            LinearLayout fields=horizontal();
            number=new AutoCompleteTextView(activity);
            number.setTextSize(16);
            number.setSingleLine(true);
            number.setHint("Номер");
            number.setText(route.number());
            number.setThreshold(1);
            number.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
            number.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(12)});
            number.setDropDownBackgroundDrawable(fill(colors.surface,12));
            inputStyle(number,colors.surface,false);
            fields.addView(number,new LinearLayout.LayoutParams(0,-2,1));
            swatch.setPadding(dp(8),dp(8),dp(8),dp(8));
            swatch.setBackground(ripple(fill(colors.surface,16),fill(Color.WHITE,16),colors.ink));
            FrameLayout.LayoutParams sampleBounds=new FrameLayout.LayoutParams(dp(40),dp(40),Gravity.CENTER);
            swatch.addView(sample,sampleBounds);
            swatch.setFocusable(true);
            LinearLayout.LayoutParams swatchBounds=new LinearLayout.LayoutParams(dp(56),dp(56));
            swatchBounds.leftMargin=dp(8);
            fields.addView(swatch,swatchBounds);
            spaced(card,fields,8,-2);
            card.addView(error,-1,-2);
            tint();
        }

        void describe(int index){
            this.index=index;
            type.setContentDescription("Тип транспорта "+index+": "+LABELS[typeIndex]);
            number.setContentDescription("Номер маршрута "+index);
            swatch.setContentDescription("Цвет маршрута "+index+": "+color);
            remove.setContentDescription("Удалить маршрут "+index);
        }

        void tint(){
            int value=Color.parseColor(color);
            GradientDrawable shape=fill(value,12);
            shape.setStroke(dp(1),contrastTint(palette().outline,value,palette().ink));
            sample.setBackground(shape);
            swatch.setContentDescription("Цвет маршрута "+index+": "+color);
        }

        void updateType(){
            type.setText(LABELS[typeIndex]);
            SlintRender.icon(type,transportMark(TYPES[typeIndex]),palette().onSelected,dp(20));
            describe(index);
        }

        void showError(String message){
            inputStyle(number,palette().surface,true);
            updateError(error,message);
        }

        void clearError(){
            if(error.getVisibility()==View.VISIBLE){
                inputStyle(number,palette().surface,false);
                updateError(error,"");
            }
        }

        void suggest(Map<String,List<String>> suggestions){
            List<String> found=suggestions.get(TYPES[typeIndex]);
            number.setAdapter(new ArrayAdapter<String>(activity,android.R.layout.simple_dropdown_item_1line,
                    found==null?List.of():found){
                @Override public View getView(int position,View recycled,ViewGroup parent){
                    TextView label=(TextView)super.getView(position,recycled,parent);
                    label.setTextColor(ink());
                    label.setMinHeight(dp(48));
                    return label;
                }
            });
        }

        Route route(){return new Route(TYPES[typeIndex],number.getText().toString(),color);}
    }
}
