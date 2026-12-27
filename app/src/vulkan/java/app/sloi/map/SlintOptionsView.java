package app.sloi.map;

import android.content.Context;
import android.graphics.Color;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** The alternatives scene owns the layout and pointer interactions. The transparent
 * Android field connects its search strip to the system input method. */
final class SlintOptionsView extends FrameLayout {
    private record Entry(JSONObject row, List<List<String>> labels) {
        boolean matches(List<String> terms){
            return matchesLabels(labels,terms);
        }
    }
    /** A plan's query survives reordering. Its scroll offset belongs to one
     * ordering. A different plan, including a cache hit, gets fresh state. */
    static final class SearchState {
        private final long plan;
        private WeakReference<List<LabRouter.Route>> order;
        String query="";
        int scroll;

        SearchState(long plan,List<LabRouter.Route> routes){
            this.plan=plan;
            order=new WeakReference<>(routes);
        }

        boolean isFor(long plan){return this.plan==plan;}

        void updateOrder(List<LabRouter.Route> routes){
            if(order.get()!=routes){
                scroll=0;
                order=new WeakReference<>(routes);
            }
        }
    }
    private final SearchState state;
    private final List<Entry> entries;
    private final boolean dark, filters, mobile;
    private final EditText field;
    private final Runnable close, openFilters;
    private final IntConsumer select;
    private final Consumer<String> fallback;
    private SlintScene scene;
    private String previousQuery = null;
    private int revision;
    private JSONArray visible = new JSONArray();
    private boolean failed;

    static SlintOptionsView create(Context context,List<LabRouter.Route> routes,int selected,boolean dark,
                                   SearchState state,Runnable close,Runnable filters,IntConsumer select,Consumer<String> fallback) {
        if(!SlintRender.available(context)) return null;
        SlintOptionsView view=new SlintOptionsView(context,routes,selected,dark,state,close,filters,select,fallback);
        return view.scene==null ? null : view;
    }

    private SlintOptionsView(Context context,List<LabRouter.Route> routes,int selected,boolean dark,
                             SearchState state,Runnable close,Runnable openFilters,IntConsumer select,Consumer<String> fallback) {
        super(context);
        this.dark=dark;
        this.state=state;
        mobile=context.getResources().getConfiguration().screenWidthDp<=600;
        this.close=close;
        this.openFilters=openFilters;
        this.filters=openFilters!=null;
        this.select=select;
        this.fallback=fallback;
        entries=new ArrayList<>(routes.size());
        field=new EditText(context);
        scene=SlintScene.create(context,SlintScene.OPTIONS,this::action,this::fail);
        if(scene==null) return;
        for(int i=0;i<routes.size();i++) entries.add(entry(context,routes.get(i),i,selected==i));
        addView(scene,new LayoutParams(LayoutParams.MATCH_PARENT,LayoutParams.MATCH_PARENT));

        MaterialPalette colors=MaterialPalette.of(dark);
        field.setTextColor(colors.ink);
        field.setHintTextColor(colors.muted);
        field.setHint("Номер или вид транспорта");
        field.setTextSize(14);
        field.setBackgroundColor(Color.TRANSPARENT);
        field.setPadding(0,0,0,0);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        field.setText(state.query);
        field.setSelection(field.length());
        float fontScale=getResources().getConfiguration().fontScale;
        LayoutParams input=new LayoutParams(LayoutParams.MATCH_PARENT,dp(Math.max(56,40*fontScale)),Gravity.TOP);
        input.setMargins(dp(64),dp(28+headerHeightDp(context.getResources().getConfiguration().screenWidthDp,fontScale)),
            dp(field.length()==0?24:68),0);
        addView(field,input);
        setFocusableInTouchMode(true);
        requestFocus();
        field.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable value){ publish(); }
        });
        field.setOnFocusChangeListener((view,focused)->publish());
        field.setOnEditorActionListener((v,action,event)->{
            if(action!=EditorInfo.IME_ACTION_SEARCH && event==null) return false;
            hideInput();
            return true;
        });
        publish();
    }

    @Override protected void onSizeChanged(int width,int height,int oldWidth,int oldHeight){
        super.onSizeChanged(width,height,oldWidth,oldHeight);
        if(scene==null||height<=0)return;
        boolean compact=height<dp(430);
        LayoutParams input=(LayoutParams)field.getLayoutParams();
        float fontScale=getResources().getConfiguration().fontScale;
        int top=dp((compact?16:28)+headerHeightDp(width/getResources().getDisplayMetrics().density,fontScale));
        int size=dp(Math.max(compact?48:56,40*fontScale));
        if(input.topMargin!=top||input.height!=size){
            input.topMargin=top;
            input.height=size;
            field.setLayoutParams(input);
        }
    }

    private float headerHeightDp(float width,float fontScale){
        boolean caption=width>=352&&fontScale<=1.25f;
        float titleWidth=Math.max(1,width-(filters?(caption?158:136):86));
        return Math.max(48,(titleWidth<170*fontScale?64:40)*fontScale);
    }

    private void showInput(){
        field.requestFocus();
        field.post(()->{
            InputMethodManager ime=getContext().getSystemService(InputMethodManager.class);
            if(ime!=null&&field.hasFocus())ime.showSoftInput(field,InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void hideInput(){
        InputMethodManager ime=getContext().getSystemService(InputMethodManager.class);
        if(ime!=null)ime.hideSoftInputFromWindow(field.getWindowToken(),0);
        field.clearFocus();
        requestFocus();
    }

    private void action(int command) {
        if((command>>>16)==32767){
            state.scroll=command&0xffff;
            return;
        }
        if(command==3||command==4){
            if(command==3)field.setText("");
            showInput();
            return;
        }
        hideInput();
        if(command==1) close.run();
        else if(command==2 && filters) openFilters.run();
        else if(command>=100 && command-100<entries.size()) select.accept(command-100);
    }

    private void publish() {
        if(scene==null || failed)return;
        String query=String.join(" ",words(field.getText().toString()));
        LayoutParams layout=(LayoutParams)field.getLayoutParams();
        int right=dp(field.length()==0?24:68);
        if(layout.rightMargin!=right){
            layout.rightMargin=right;
            field.setLayoutParams(layout);
        }
        state.query=field.getText().toString();
        if(!query.equals(previousQuery)){
            if(previousQuery!=null)state.scroll=0;
            previousQuery=query;
            revision++;
            visible=new JSONArray();
            List<String> terms=words(query);
            for(Entry entry:entries) if(entry.matches(terms)) visible.put(entry.row);
        }
        try {
            JSONObject model=new JSONObject().put("total",entries.size())
                .put("query",field.length()>0).put("focused",field.hasFocus())
                .put("filters",filters).put("mobile",mobile).put("revision",revision)
                .put("scrollStart",state.scroll).put("rows",visible);
            scene.update(model.toString(),dark);
        }catch(JSONException error){fail();}
    }

    private void fail() {
        if(failed)return;
        failed=true;
        hideInput();
        fallback.accept(field.getText().toString());
    }

    private Entry entry(Context context,LabRouter.Route route,int index,boolean selected){
        String[] title=route.title().split(" · ",2);
        LabJourneyDetails.Summary details=LabJourneyDetails.summaryParts(route);
        String metrics=details.metrics().isEmpty()?route.description().split("\\n",2)[0]:details.metrics();
        try{
            JSONObject row=new JSONObject().put("id",100+index)
                .put("duration",SlintTripCard.estimated(route)?"≈ "+title[0]:title[0])
                .put("distance",title.length>1?title[1]:"")
                .put("arrival",LabJourneyDetails.arrival(route)).put("metrics",metrics).put("waiting",details.waiting())
                .put("rides",SlintTripCard.encodeRides(route,Integer.MAX_VALUE))
                .put("selected",selected).put("simple",LabTimeline.simple(route.timeline()))
                .put("timeline",SlintTripCard.encodeTimeline(context,route.timeline(),dark));
            return new Entry(row,routeLabels(route));
        }catch(JSONException impossible){throw new IllegalStateException(impossible);}
    }

    static List<List<String>> routeLabels(LabRouter.Route route){
        List<List<String>> labels=new ArrayList<>();
        for(SlintTripCard.TransitRide ride:SlintTripCard.transitRides(route))
            labels.add(words(ride.type()+" "+ride.number()));
        return labels;
    }

    static boolean matchesLabels(List<List<String>> labels,List<String> terms){
        return terms.isEmpty()||labels.stream().anyMatch(leg->terms.stream().allMatch(term->
            leg.stream().anyMatch(word->word.startsWith(term))));
    }

    static List<String> words(String text){
        String normalized=text.toLowerCase(Locale.ROOT).replace('ё','е').trim();
        List<String> terms=new ArrayList<>();
        for(String word:normalized.split("[^\\p{L}\\p{N}]+"))if(!word.isEmpty())terms.add(word);
        return terms;
    }

    private int dp(float size){return Math.round(getResources().getDisplayMetrics().density*size);}
}
