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
            return terms.isEmpty()||labels.stream().anyMatch(leg->terms.stream().allMatch(term->leg.stream().anyMatch(word->word.startsWith(term))));
        }
    }
    private record Ride(String type,String mark,String number) {}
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
                                   Runnable close,Runnable filters,IntConsumer select,Consumer<String> fallback) {
        if(!SlintRender.available(context)) return null;
        SlintOptionsView view=new SlintOptionsView(context,routes,selected,dark,close,filters,select,fallback);
        return view.scene==null ? null : view;
    }

    private SlintOptionsView(Context context,List<LabRouter.Route> routes,int selected,boolean dark,
                             Runnable close,Runnable openFilters,IntConsumer select,Consumer<String> fallback) {
        super(context);
        this.dark=dark;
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

        field.setTextColor(dark?0xffe7e9ed:0xff1e2430);
        field.setHintTextColor(dark?0xffa6adb9:0xff606a7b);
        field.setHint("Номер или вид транспорта");
        field.setTextSize(14);
        field.setBackgroundColor(Color.TRANSPARENT);
        field.setPadding(0,0,0,0);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        LayoutParams input=new LayoutParams(LayoutParams.MATCH_PARENT,dp(56),Gravity.TOP);
        input.setMargins(dp(68),dp(76),dp(68),0);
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

    private void hideInput(){
        InputMethodManager ime=getContext().getSystemService(InputMethodManager.class);
        if(ime!=null)ime.hideSoftInputFromWindow(field.getWindowToken(),0);
        field.clearFocus();
        requestFocus();
    }

    private void action(int command) {
        if(command==3){
            field.setText("");
            field.requestFocus();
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
        if(!query.equals(previousQuery)){
            previousQuery=query;
            revision++;
            visible=new JSONArray();
            List<String> terms=words(query);
            for(Entry entry:entries) if(entry.matches(terms)) visible.put(entry.row);
        }
        try {
            JSONObject model=new JSONObject().put("total",entries.size())
                .put("query",field.length()>0).put("focused",field.hasFocus())
                .put("filters",filters).put("mobile",mobile).put("revision",revision).put("rows",visible);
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
        String description=route.description().split("\\n",2)[0];

        List<Ride> rides=new ArrayList<>();
        double walk=0,wait=0;
        for(LabTimeline.Segment segment:route.timeline()){

            switch(segment.mode()){
                case "walk","transfer" -> walk+=segment.seconds();
                case "wait" -> wait+=segment.seconds();
                case "bus","tram","trolley","metro","train","subway","ferry" -> {
                    String type=switch(segment.mode()){
                        case "tram" -> "Трамвай";
                        case "trolley" -> "Троллейбус";
                        case "metro","subway" -> "Метро";
                        case "train" -> "Поезд";
                        case "ferry" -> "Паром";
                        default -> "Автобус";
                    };
                    String mark=LabTimeline.mark(segment.mode());
                    rides.add(new Ride(type,mark,segment.number().isEmpty()?type:segment.number()));
                }
            }
        }
        List<String> labels=new ArrayList<>(rides.size());
        for(Ride ride:rides) labels.add(ride.type+" "+ride.number);
        String lines=String.join(" › ",labels);
        String metrics=description;
        String summary=LabJourneyDetails.summary(route);
        if(!rides.isEmpty()){
            String walking=walk>0?"Пешком "+Math.max(1,Math.round(walk/60))+" мин":"Без подхода";
            String waiting=wait>0?"Ждать "+LabTimeline.minutes(wait)+" мин":
                route.description().contains("По расписанию")?"Без ожидания":
                route.description().contains("По сохранённой схеме")?"Без расписания":"Ожидание неизвестно";
            int changes=rides.size()-1;
            String transfer=changes==0?"Без пересадок":changes+" "+(changes%100>=11&&changes%100<=14?"пересадок":
                changes%10==1?"пересадка":changes%10>=2&&changes%10<=4?"пересадки":"пересадок");
            metrics=walking+" · "+transfer+" · "+waiting;
        }
        if(!summary.isEmpty())metrics=summary;
        try{
            JSONArray chips=SlintTripCard.encodeRides(route,100);
            if(chips.length()==0)for(Ride ride:rides)chips.put(new JSONObject().put("mark",ride.mark).put("number",ride.number));
            JSONObject row=new JSONObject().put("id",100+index).put("duration",route.description().contains("Офлайн")||route.description().contains("По сохранённой схеме")?"≈ "+title[0]:title[0])
                .put("distance",title.length>1?title[1]:"").put("arrival",LabJourneyDetails.arrival(route)).put("lines",lines).put("metrics",metrics)
                .put("rides",chips).put("selected",selected).put("simple",LabTimeline.simple(route.timeline()))
                .put("timeline",SlintTripCard.encodeTimeline(context,route.timeline(),dark));
            List<List<String>> labelsByRide=new ArrayList<>();
            for(Ride ride:rides)labelsByRide.add(words(ride.type+" "+ride.number));
            return new Entry(row,labelsByRide);
        }catch(JSONException impossible){throw new IllegalStateException(impossible);}
    }

    private static List<String> words(String text){
        String normalized=text.toLowerCase(Locale.ROOT).replace('ё','е').trim();
        List<String> terms=new ArrayList<>();
        for(String word:normalized.split("[^\\p{L}\\p{N}]+"))if(!word.isEmpty())terms.add(word);
        return terms;
    }

    private int dp(float size){return Math.round(getResources().getDisplayMetrics().density*size);}
}
