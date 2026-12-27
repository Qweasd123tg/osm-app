package app.sloi.map;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import java.util.List;
import java.util.ArrayList;
import java.util.Locale;
import java.util.function.Consumer;

import static app.sloi.map.NativePlacesStore.object;

/** Destination picker for a selected vehicle. Android's transparent field provides system IME. */
final class SlintWatchPicker extends Dialog {
    private final Activity host;
    private final boolean dark;
    private final List<LabTransit.Direction> directions;
    private final List<LabTransit.Stop> stops;
    private final Consumer<LabTransit.Stop> choose;
    private final Runnable chooseMap;
    private final String identity,mark;
    private final int routeColor,ink,muted,container,accent,paper;
    private final boolean mobile;
    private FrameLayout root;
    private EditText field;
    private SlintScene scene;
    private View dragArea;
    private LinearLayout nativeStops,nativeDirections;
    private List<LabTransit.Stop> matches=List.of();
    private int selected,revision;
    private boolean compact,closing,showingNative;
    private int header=88,directionHeight=44,footer=74,searchY;

    SlintWatchPicker(Activity host,boolean dark,LabTransit.Vehicle vehicle,List<LabTransit.Stop> stops,
                     List<LabTransit.Direction> directions,int selected,Consumer<LabTransit.Stop> choose,
                     Runnable chooseMap,Runnable cancelled){
        super(host,dark?android.R.style.Theme_Material_Dialog_Alert:android.R.style.Theme_Material_Light_Dialog_Alert);
        this.host=host;
        this.dark=dark;
        this.directions=List.copyOf(directions);
        this.stops=stops==null?List.of():List.copyOf(stops);
        this.selected=Math.max(0,Math.min(selected,this.directions.size()-1));
        this.choose=choose;
        this.chooseMap=chooseMap;
        String type=switch(vehicle.type()){
            case "tram" -> "Трамвай";
            case "trolley" -> "Троллейбус";
            default -> "Автобус";
        };
        mark=switch(vehicle.type()){case "tram"->"TRAM_ROUTE";case "trolley"->"TROLLEY_ROUTE";default->"BUS";};
        StringBuilder id=new StringBuilder(type).append(' ').append(vehicle.number());
        if(!vehicle.fleet().isEmpty())id.append(" · Бортовой № ").append(vehicle.fleet());
        if(!vehicle.plate().isEmpty())id.append(" · Госномер ").append(vehicle.plate());
        if(vehicle.fleet().isEmpty()&&vehicle.plate().isEmpty())id.append(" · № ").append(NativeGuidance.rawId(vehicle));
        identity=id.toString();
        String color=LabTransit.color(vehicle.type());
        routeColor=color==null?0xff1a73f0:Color.parseColor(color);
        ink=dark?0xffe7e9ed:0xff1e2430;
        muted=dark?0xffa6adb9:0xff606a7b;
        paper=dark?0xff1e2127:Color.WHITE;
        container=dark?0xff2a2f38:0xffeef1f6;
        accent=dark?0xffbdd2f8:0xff224f9e;
        mobile=host.getResources().getConfiguration().screenWidthDp<=520&&
            host.getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCancelable(true);
        setCanceledOnTouchOutside(true);
        setOnCancelListener(dialog->cancelled.run());
    }

    private int dp(float value){return Math.round(value*host.getResources().getDisplayMetrics().density);}
    private List<LabTransit.Stop> currentStops(){return directions.isEmpty()?stops:directions.get(selected).stops();}
    private boolean available(){return !directions.isEmpty()||!stops.isEmpty();}
    private String label(LabTransit.Stop stop){String title=stop.displayName();return title.isEmpty()?"Остановка":title;}
    private String terminal(LabTransit.Direction direction){
        String value=LabTransit.displayName(direction.terminal())
            .replaceFirst("(?iu)[\\s,–—-]*\\(?(?:посадки[\\sи/–—-]+высадки|высадки[\\sи/–—-]+посадки)\\s+нет\\)?$","").trim();
        return value.isEmpty()?"Конечная остановка":value;
    }
    private static String searchKey(String raw){
        return raw.toLowerCase(Locale.forLanguageTag("ru")).replace('ё','е').replaceAll("[^\\p{L}\\p{N}]+"," ").trim();
    }

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        root=new FrameLayout(host){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int limit=MeasureSpec.getMode(heightSpec)==MeasureSpec.UNSPECIFIED
                    ?host.getResources().getDisplayMetrics().heightPixels-dp(40):MeasureSpec.getSize(heightSpec);
                int natural=dp(desiredHeight());
                super.onMeasure(widthSpec,MeasureSpec.makeMeasureSpec(Math.max(1,Math.min(limit,natural)),MeasureSpec.EXACTLY));
            }
        };
        root.setBackground(round(paper,24));
        root.setClipToOutline(true);
        root.setFocusableInTouchMode(true);
        field=new EditText(host);
        field.setTextColor(ink);
        field.setHintTextColor(muted);
        field.setHint("Поиск остановки");
        field.setContentDescription("Поиск остановки");
        field.setTextSize(16);
        field.setPadding(0,0,0,0);
        field.setSingleLine(true);
        field.setBackgroundColor(Color.TRANSPARENT);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(160)});
        field.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        field.addTextChangedListener(new TextWatcher(){
            @Override public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            @Override public void onTextChanged(CharSequence s,int start,int before,int count){}
            @Override public void afterTextChanged(Editable value){refresh(true);}
        });
        field.setOnFocusChangeListener((v,focused)->refresh(false));
        field.setOnEditorActionListener((v,action,event)->{
            if(action!=EditorInfo.IME_ACTION_SEARCH)return false;
            hideInput();
            return true;
        });

        scene=SlintScene.create(host,SlintScene.WATCH_PICKER,this::command,this::nativeFallback);
        if(scene==null)nativeFallback();
        else{
            root.addView(scene,new FrameLayout.LayoutParams(-1,-1));
            if(available())root.addView(field,inputLayout());
            dragArea=new View(host);
            dragArea.setOnTouchListener(SlintMotion.drag(root,this::cancel));
            root.addView(dragArea,new FrameLayout.LayoutParams(1,dp(header),Gravity.TOP|Gravity.LEFT));
        }
        root.addOnLayoutChangeListener((view,left,top,right,bottom,oldLeft,oldTop,oldRight,oldBottom)->{
            if(right-left==oldRight-oldLeft&&bottom-top==oldBottom-oldTop)return;
            refresh(false);
        });
        setContentView(root);
        root.requestFocus();
        refresh(true);
    }

    @Override protected void onStart(){
        super.onStart();
        Window window=getWindow();
        if(window!=null){
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            window.setDimAmount(.32f);
            window.setWindowAnimations(0);
            window.setGravity(mobile?Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL:Gravity.CENTER);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            WindowManager.LayoutParams attrs=window.getAttributes();
            attrs.y=mobile?dp(12):0;
            window.setAttributes(attrs);
            window.setLayout(Math.min(dp(440),host.getResources().getDisplayMetrics().widthPixels-dp(24)),WindowManager.LayoutParams.WRAP_CONTENT);
        }
        if(android.animation.ValueAnimator.areAnimatorsEnabled()){
            root.setAlpha(.35f);root.setTranslationY(dp(16));root.setScaleX(.985f);root.setScaleY(.985f);
            root.animate().alpha(1).translationY(0).scaleX(1).scaleY(1)
                .setDuration(200).setInterpolator(SlintMotion.SPATIAL).start();
        }
    }

    @Override public void cancel(){
        if(closing)return;
        closing=true;
        hideInput();
        if(root==null||!root.isAttachedToWindow()||!android.animation.ValueAnimator.areAnimatorsEnabled()){
            super.cancel();return;
        }
        root.animate().cancel();
        root.animate().alpha(0).translationY(Math.max(dp(16),root.getTranslationY()))
            .scaleX(.985f).scaleY(.985f).setDuration(180).setInterpolator(SlintMotion.EXIT)
            .withEndAction(()->{if(isShowing())super.cancel();}).start();
    }
    @Override public void dismiss(){
        if(root!=null)root.animate().cancel();
        super.dismiss();
    }

    private int desiredHeight(){
        if(!available())return 250;
        int directionBlock=directions.isEmpty()?0:8+directions.size()*48+30;
        int search=88+40+directionBlock;
        return search+52+Math.min(280,Math.max(44,currentStops().size()*44))+16+74;
    }

    private void layout(){
        if(root.getHeight()>0)compact=root.getHeight()<dp(490);
        else compact=false;
        header=compact?68:88;
        directionHeight=compact?32:44;
        footer=compact?60:74;
        int directionBlock=directions.isEmpty()?0:8+directions.size()*(directionHeight+4)+(compact?24:34);
        searchY=header+(compact?30:40)+directionBlock;
        if(scene!=null&&field.getParent()==root){
            FrameLayout.LayoutParams lp=inputLayout();
            FrameLayout.LayoutParams old=(FrameLayout.LayoutParams)field.getLayoutParams();
            if(old.topMargin!=lp.topMargin||old.rightMargin!=lp.rightMargin)field.setLayoutParams(lp);
        }
        if(dragArea!=null&&root.getWidth()>0){
            FrameLayout.LayoutParams params=(FrameLayout.LayoutParams)dragArea.getLayoutParams();
            int width=Math.max(1,root.getWidth()-dp(56));
            if(params.width!=width||params.height!=dp(header)){
                params.width=width;params.height=dp(header);dragArea.setLayoutParams(params);
            }
        }
    }

    private FrameLayout.LayoutParams inputLayout(){
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(-1,dp(44),Gravity.TOP);
        lp.setMargins(dp(54),dp(searchY),dp(field.length()>0?56:24),0);
        return lp;
    }

    private void refresh(boolean reset){
        if(root==null||field==null||closing)return;
        if(reset)revision++;
        String query=searchKey(field.getText().toString());
        List<LabTransit.Stop> list=new ArrayList<>();
        for(LabTransit.Stop stop:currentStops())if(searchKey(label(stop)).contains(query))list.add(stop);
        matches=List.copyOf(list);
        layout();
        if(scene==null){
            if(showingNative)refreshNative(reset);
            return;
        }
        JSONArray groups=new JSONArray(),rows=new JSONArray();
        for(int i=0;i<directions.size();i++)groups.put(object("label",terminal(directions.get(i)),"command",100+i));
        for(int i=0;i<matches.size();i++)rows.put(object("label",label(matches.get(i)),"command",1000+i));
        scene.update(object("identity",identity,"mark",mark,"color",routeColor,"directions",groups,
            "stops",rows,"selected",selected,"filtered",field.length()>0,"focused",field.hasFocus(),
            "available",available(),"revision",revision,"header",header,"directionHeight",directionHeight,
            "searchY",searchY,"footer",footer,"compact",compact).toString(),dark);
    }

    private void command(int id){
        if(closing)return;
        if(id==1){cancel();return;}
        if(id==2){hideInput();dismiss();chooseMap.run();return;}
        if(id==3){field.setText("");field.requestFocus();return;}
        if(id>=1000&&id-1000<matches.size()){
            LabTransit.Stop stop=matches.get(id-1000);
            hideInput();dismiss();choose.accept(stop);return;
        }
        if(id>=100&&id-100<directions.size()&&selected!=id-100){
            selected=id-100;
            refresh(true);
        }
    }

    private void hideInput(){
        if(field==null)return;
        InputMethodManager ime=host.getSystemService(InputMethodManager.class);
        if(ime!=null)ime.hideSoftInputFromWindow(field.getWindowToken(),0);
        field.clearFocus();
        if(root!=null)root.requestFocus();
    }

    private GradientDrawable round(int color,int radius){
        GradientDrawable shape=new GradientDrawable();
        shape.setColor(color);shape.setCornerRadius(dp(radius));return shape;
    }
    private TextView label(String text,int size,boolean bold){
        TextView v=new TextView(host);v.setText(text);v.setTextSize(size);v.setTextColor(ink);
        if(bold)v.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        return v;
    }
    private Button button(String title,String icon,Runnable action){
        Button v=new Button(host);
        v.setText(title);v.setTextColor(ink);v.setAllCaps(false);v.setTextSize(14);
        v.setMinHeight(0);v.setMinimumHeight(0);v.setMinWidth(0);v.setMinimumWidth(0);
        v.setPadding(dp(10),0,dp(10),0);v.setStateListAnimator(null);v.setElevation(0);
        v.setBackground(round(container,13));
        if(!icon.isEmpty())SlintRender.icon(v,icon,ink,dp(20));
        v.setOnClickListener(view->action.run());
        return v;
    }
    private LinearLayout column(){LinearLayout layout=new LinearLayout(host);layout.setOrientation(LinearLayout.VERTICAL);return layout;}
    private void nativeFallback(){
        if(showingNative||root==null)return;
        boolean wasFocused=field.hasFocus();
        scene=null;dragArea=null;
        root.removeAllViews();
        showingNative=true;
        LinearLayout content=column();
        content.setPadding(dp(16),dp(12),dp(16),dp(16));
        LinearLayout heading=new LinearLayout(host);heading.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout copy=column();
        copy.addView(label("Куда должна подъехать машина?",17,true));
        TextView detail=label(identity,12,false);detail.setTextColor(muted);copy.addView(detail);
        SlintRender.icon((TextView)copy.getChildAt(0),mark,accent,dp(22));
        heading.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        Button close=button("","CLOSE",this::cancel);close.setContentDescription("Закрыть");
        heading.addView(close,new LinearLayout.LayoutParams(dp(44),dp(44)));
        heading.setOnTouchListener(SlintMotion.drag(root,this::cancel));
        content.addView(heading,new LinearLayout.LayoutParams(-1,dp(76)));
        if(available()){
            if(!directions.isEmpty()){
                content.addView(label("Направление",13,true));
                nativeDirections=column();content.addView(nativeDirections);
            }
            content.addView(label("Остановки маршрута",13,true));
            field.setBackground(round(container,12));field.setPadding(dp(12),0,dp(12),0);
            content.addView(field,new LinearLayout.LayoutParams(-1,dp(44)));
            ScrollView scroll=new ScrollView(host);nativeStops=column();scroll.addView(nativeStops);
            content.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        }else content.addView(label("Выберите точку на карте, куда должна подъехать машина.",14,false),
            new LinearLayout.LayoutParams(-1,0,1));
        content.addView(button("Выбрать точку на карте","MAP",()->command(2)),new LinearLayout.LayoutParams(-1,dp(46)));
        root.addView(content,new FrameLayout.LayoutParams(-1,-1));
        if(wasFocused)field.requestFocus();
        refresh(true);
    }
    private void refreshNative(boolean reset){
        if(nativeDirections!=null){
            nativeDirections.removeAllViews();
            for(int i=0;i<directions.size();i++){
                final int index=i;
                Button v=button(terminal(directions.get(i)),"DIRECTIONS",()->command(100+index));
                v.setSelected(i==selected);
                v.setTextColor(i==selected?accent:ink);
                if(i==selected)v.setBackground(round(dark?0xff2c3b54:0xffe4edff,10));
                nativeDirections.addView(v,new LinearLayout.LayoutParams(-1,dp(44)));
            }
        }
        if(nativeStops!=null&&reset){
            nativeStops.removeAllViews();
            if(matches.isEmpty())nativeStops.addView(label("Остановки не найдены",13,false));
            for(int i=0;i<matches.size();i++){
                final int index=i;
                Button v=button(label(matches.get(i)),"",()->command(1000+index));
                v.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
                v.setBackgroundColor(Color.TRANSPARENT);
                nativeStops.addView(v,new LinearLayout.LayoutParams(-1,dp(44)));
            }
            if(nativeStops.getParent() instanceof ScrollView scroll)scroll.scrollTo(0,0);
        }
    }
}
