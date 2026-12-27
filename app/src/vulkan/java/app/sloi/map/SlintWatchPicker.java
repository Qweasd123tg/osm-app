package app.sloi.map;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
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
    private final int routeColor;
    private final MaterialPalette colors;
    private FrameLayout root;
    private EditText field;
    private SlintScene scene;
    private View dragArea;
    private ScrollView nativeScroll;
    private View nativeClear;
    private LinearLayout nativeStops,nativeDirections;
    private List<LabTransit.Stop> matches=List.of();
    private int selected,revision;
    private boolean closing,showingNative,pressActive,blockedRelease;
    private long downTime;
    private Geometry geometry;

    record Geometry(int header, int searchY, int searchHeight, int footer, boolean compact, boolean tiny) {
        static Geometry fit(int height,int normalHeader,int normalSearchY,boolean available) {
            // Keep at least one complete result and another partially visible
            // in the normal layout. Compact mode scrolls the direction group
            // with the stops, leaving the search field fixed above both.
            boolean compact=available ? height < normalSearchY+56+6+84+76+8
                : height < normalHeader+78+76+8;
            boolean tiny=height < 272;
            int footer=tiny?0:compact?68:76;
            int header=compact?(tiny?48:76):normalHeader;
            int searchHeight=compact?48:56;
            if(!available) return new Geometry(header,header,searchHeight,footer,compact,tiny);
            return new Geometry(header,compact?header+6:normalSearchY,searchHeight,footer,compact,tiny);
        }
    }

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
        identity=type+" "+vehicle.number()+" · "+NativeVehicleCard.identity(vehicle);
        String color=LabTransit.color(vehicle.type());
        routeColor=color==null?0xff1a73f0:Color.parseColor(color);
        colors=MaterialPalette.of(dark);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCancelable(true);
        setCanceledOnTouchOutside(true);
        setOnCancelListener(dialog->cancelled.run());
    }

    private int dp(float value){return Math.round(value*host.getResources().getDisplayMetrics().density);}
    private int toDp(int value){return Math.round(value/host.getResources().getDisplayMetrics().density);}
    private int naturalWidth(){return Math.max(1,Math.min(440,toDp(host.getResources().getDisplayMetrics().widthPixels)-24));}
    private int width(){return root!=null&&root.getWidth()>0?toDp(root.getWidth()):naturalWidth();}
    private float scale(){return host.getResources().getConfiguration().fontScale;}
    private List<LabTransit.Stop> currentStops(){return directions.isEmpty()?stops:directions.get(selected).stops();}
    private boolean available(){return !directions.isEmpty()||!stops.isEmpty();}
    private boolean mobile(){return host.getResources().getConfiguration().screenWidthDp<=520&&
        host.getResources().getConfiguration().orientation==android.content.res.Configuration.ORIENTATION_PORTRAIT;}
    private String label(LabTransit.Stop stop){String title=stop.displayName();return title.isEmpty()?"Остановка":title;}
    private String terminal(LabTransit.Direction direction){
        String value=LabTransit.displayName(direction.terminal())
            .replaceFirst("(?iu)[\\s,–—-]*\\(?(?:посадки[\\sи/–—-]+высадки|высадки[\\sи/–—-]+посадки)\\s+нет\\)?$","").trim();
        return value.isEmpty()?"Конечная остановка":value;
    }
    static String searchKey(String raw){
        return raw.toLowerCase(Locale.forLanguageTag("ru")).replace('ё','е').replaceAll("[^\\p{L}\\p{N}]+"," ").trim();
    }

    private int textHeight(String value,int width,int size,int maxLines){
        TextPaint paint=new TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(dp(size*scale()));
        paint.setTypeface(Typeface.create("sans-serif",Typeface.NORMAL));
        StaticLayout layout=StaticLayout.Builder.obtain(value,0,value.length(),paint,Math.max(1,dp(width)))
            .setIncludePad(false).setMaxLines(maxLines).build();
        return (int)Math.ceil(layout.getHeight()/host.getResources().getDisplayMetrics().density);
    }
    private int normalHeader(int width){
        int titleWidth=Math.max(1,width-(width>=320?124:76));
        int headingHeight=textHeight("Куда должна подъехать машина?",titleWidth,20,4);
        int identityHeight=textHeight(identity,titleWidth,14,4);
        return Math.max(92,headingHeight+identityHeight+3+(mobile()?34:24));
    }
    private int directionHeight(LabTransit.Direction direction,int width){
        return Math.max(48,textHeight(terminal(direction),Math.max(1,width-116),14,4)+16);
    }
    private int stopHeight(LabTransit.Stop stop,int width){
        return Math.max(56,textHeight(label(stop),Math.max(1,width-100),16,6)+16);
    }
    private int directionTotal(int width){
        int total=0;
        for(LabTransit.Direction direction:directions)total+=directionHeight(direction,width)+2;
        return Math.max(0,total-2);
    }
    private int normalSearchY(int width,int titleHeight){
        return titleHeight+(directions.isEmpty()?36:12+28+directionTotal(width)+12+24);
    }
    private int desiredHeight(int width){
        int titleHeight=normalHeader(width);
        if(!available())return titleHeight+78+76+8;
        int listHeight=0;
        for(LabTransit.Stop stop:currentStops()){
            listHeight+=stopHeight(stop,width);
            if(listHeight>=320)break;
        }
        return normalSearchY(width,titleHeight)+56+6+Math.min(320,Math.max(56,listHeight))+76+8;
    }

    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        root=new FrameLayout(host){
            @Override protected void onMeasure(int widthSpec,int heightSpec){
                int limit=MeasureSpec.getMode(heightSpec)==MeasureSpec.UNSPECIFIED
                    ?host.getResources().getDisplayMetrics().heightPixels-dp(40):MeasureSpec.getSize(heightSpec);
                int w=MeasureSpec.getSize(widthSpec);
                int natural=dp(desiredHeight(w>0?toDp(w):naturalWidth()));
                super.onMeasure(widthSpec,MeasureSpec.makeMeasureSpec(Math.max(1,Math.min(limit,natural)),MeasureSpec.EXACTLY));
            }
        };
        root.setBackground(round(colors.surface,28));
        root.setClipToOutline(true);
        root.setFocusableInTouchMode(true);
        field=new EditText(host);
        field.setTextColor(colors.ink);
        field.setHintTextColor(colors.muted);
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
        field.setOnFocusChangeListener((v,focused)->refresh(focused));
        field.setOnEditorActionListener((v,action,event)->{
            if(action!=EditorInfo.IME_ACTION_SEARCH)return false;
            hideInput();
            return true;
        });

        scene=SlintScene.create(host,SlintScene.WATCH_PICKER,this::command,this::nativeFallback);
        if(scene==null)nativeFallback();
        else{
            layout();
            root.addView(scene,new FrameLayout.LayoutParams(-1,-1));
            scene.setOnTouchListener((view,event)->{
                switch(event.getActionMasked()){
                    case MotionEvent.ACTION_DOWN -> {
                        pressActive=true;blockedRelease=false;downTime=event.getDownTime();
                    }
                    case MotionEvent.ACTION_CANCEL,MotionEvent.ACTION_UP -> {
                        pressActive=false;
                        if(blockedRelease){blockedRelease=false;return true;}
                    }
                    default -> {}
                }
                return blockedRelease;
            });
            if(available())root.addView(field,inputLayout());
            if(mobile()){
                dragArea=new View(host);
                dragArea.setOnTouchListener(SlintMotion.drag(root,this::cancel));
                root.addView(dragArea,new FrameLayout.LayoutParams(1,dp(geometry.header),Gravity.TOP|Gravity.LEFT));
            }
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
            window.setDimAmount((colors.scrim>>>24)/255f);
            window.setWindowAnimations(0);
            window.setGravity(mobile()?Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL:Gravity.CENTER);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            WindowManager.LayoutParams attrs=window.getAttributes();
            attrs.y=mobile()?dp(12):0;
            window.setAttributes(attrs);
            window.setLayout(dp(naturalWidth()),WindowManager.LayoutParams.WRAP_CONTENT);
        }
        if(android.animation.ValueAnimator.areAnimatorsEnabled()){
            root.setAlpha(.35f);
            root.setTranslationY(dp(mobile()?24:12));
            root.animate().alpha(1).translationY(0).setDuration(240).setInterpolator(SlintMotion.ENTER).start();
        }
    }

    @Override public boolean dispatchTouchEvent(MotionEvent event){
        return closing || super.dispatchTouchEvent(event);
    }

    @Override public void cancel(){
        if(closing)return;
        closing=true;
        cancelPress();
        hideInput();
        if(root==null||!root.isAttachedToWindow()||!android.animation.ValueAnimator.areAnimatorsEnabled()){
            super.cancel();return;
        }
        root.animate().cancel();
        root.animate().alpha(0).translationY(Math.max(dp(24),root.getTranslationY()))
            .setDuration(180).setInterpolator(SlintMotion.EXIT)
            .withEndAction(()->{if(isShowing())super.cancel();}).start();
    }
    @Override public void dismiss(){
        closing=true;
        if(root!=null)root.animate().cancel();
        super.dismiss();
    }

    private void cancelPress(){
        if(!pressActive||scene==null)return;
        MotionEvent event=MotionEvent.obtain(downTime,android.os.SystemClock.uptimeMillis(),MotionEvent.ACTION_CANCEL,0,0,0);
        try{scene.onTouchEvent(event);}finally{event.recycle();}
        pressActive=false;
        blockedRelease=true;
    }

    private void layout(){
        int w=width(),h=root.getHeight()>0?toDp(root.getHeight()):desiredHeight(w);
        int naturalHeader=normalHeader(w),search=normalSearchY(w,naturalHeader);
        Geometry next=Geometry.fit(h,naturalHeader,search,available());
        if(!next.equals(geometry)){
            if(geometry==null||geometry.compact!=next.compact||geometry.tiny!=next.tiny)revision++;
            cancelPress();
            geometry=next;
        }
        if(scene!=null&&field.getParent()==root){
            FrameLayout.LayoutParams lp=inputLayout();
            FrameLayout.LayoutParams old=(FrameLayout.LayoutParams)field.getLayoutParams();
            if(old.topMargin!=lp.topMargin||old.rightMargin!=lp.rightMargin||old.height!=lp.height)field.setLayoutParams(lp);
        }
        if(dragArea!=null&&root.getWidth()>0){
            FrameLayout.LayoutParams params=(FrameLayout.LayoutParams)dragArea.getLayoutParams();
            int dragWidth=Math.max(1,root.getWidth()-dp(60));
            if(params.width!=dragWidth||params.height!=dp(geometry.header)){
                params.width=dragWidth;params.height=dp(geometry.header);dragArea.setLayoutParams(params);
            }
        }
    }

    private FrameLayout.LayoutParams inputLayout(){
        FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(-1,dp(geometry.searchHeight),Gravity.TOP);
        lp.setMargins(dp(62),dp(geometry.searchY),dp(field.length()>0?68:32),0);
        return lp;
    }

    private void refresh(boolean reset){
        if(root==null||field==null||closing)return;
        if(reset){cancelPress();revision++;}
        String query=searchKey(field.getText().toString());
        List<LabTransit.Stop> current=currentStops();
        List<LabTransit.Stop> list=new ArrayList<>();
        List<Integer> indices=new ArrayList<>();
        for(int i=0;i<current.size();i++){
            LabTransit.Stop stop=current.get(i);
            if(searchKey(label(stop)).contains(query)){
                list.add(stop);
                indices.add(i);
            }
        }
        matches=List.copyOf(list);
        layout();
        if(scene==null){
            if(showingNative)refreshNative(reset);
            return;
        }
        int w=width();
        JSONArray groups=new JSONArray(),rows=new JSONArray();
        for(int i=0;i<directions.size();i++){
            LabTransit.Direction direction=directions.get(i);
            groups.put(object("label",terminal(direction),"command",100+i,"extent",directionHeight(direction,w)));
        }
        for(int i=0;i<matches.size();i++){
            int index=indices.get(i);
            rows.put(object("label",label(matches.get(i)),"command",1000+i,"extent",stopHeight(matches.get(i),w),
                "first",index==0,"last",index==current.size()-1,"before",index>0,"after",index+1<current.size()));
        }
        scene.update(object("identity",identity,"mark",mark,"color",routeColor,"directions",groups,
            "stops",rows,"selected",selected,"filtered",field.length()>0,"focused",field.hasFocus(),
            "available",available(),"revision",revision,"header",geometry.header,"searchY",geometry.searchY,
            "searchHeight",geometry.searchHeight,"footer",geometry.footer,"compact",geometry.compact,
            "tiny",geometry.tiny,"mobile",mobile()).toString(),dark);
    }

    private void command(int id){
        if(closing||blockedRelease)return;
        if(id==1){cancel();return;}
        if(id==2){closing=true;hideInput();dismiss();chooseMap.run();return;}
        if(id==3){field.setText("");field.requestFocus();return;}
        if(id>=1000&&id-1000<matches.size()){
            chooseStop(matches.get(id-1000));
            return;
        }
        if(id>=100&&id-100<directions.size()&&selected!=id-100){
            selected=id-100;
            refresh(true);
        }
    }

    private void chooseStop(LabTransit.Stop stop){
        if(closing)return;
        closing=true;
        hideInput();
        dismiss();
        choose.accept(stop);
    }

    private void hideInput(){
        if(field==null)return;
        InputMethodManager ime=host.getSystemService(InputMethodManager.class);
        if(ime!=null&&field.getWindowToken()!=null)ime.hideSoftInputFromWindow(field.getWindowToken(),0);
        field.clearFocus();
        if(root!=null)root.requestFocus();
    }

    private GradientDrawable round(int color,int radius){
        GradientDrawable shape=new GradientDrawable();
        shape.setColor(color);shape.setCornerRadius(dp(radius));return shape;
    }
    private RippleDrawable ripple(int color,int foreground,int radius){
        int tint=(foreground&0xffffff)|0x1a000000;
        return new RippleDrawable(ColorStateList.valueOf(tint),round(color,radius),round(Color.WHITE,radius));
    }
    private TextView label(String text,int size,boolean bold){
        TextView view=new TextView(host);
        view.setText(text);view.setTextSize(size);view.setTextColor(colors.ink);
        if(bold)view.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        view.setIncludeFontPadding(false);
        return view;
    }
    private Button button(String title,String icon,Runnable action){
        Button view=new Button(host);
        view.setText(title);view.setTextColor(colors.ink);view.setAllCaps(false);view.setTextSize(14);
        view.setMinHeight(dp(48));view.setMinimumHeight(dp(48));view.setMinWidth(0);view.setMinimumWidth(0);
        view.setPadding(dp(12),dp(10),dp(12),dp(10));view.setStateListAnimator(null);view.setElevation(0);
        view.setBackground(ripple(colors.container,colors.ink,24));
        if(!icon.isEmpty())SlintRender.icon(view,icon,colors.ink,dp(24));
        view.setCompoundDrawablePadding(dp(8));
        view.setOnClickListener(v->action.run());
        return view;
    }
    private LinearLayout column(){LinearLayout layout=new LinearLayout(host);layout.setOrientation(LinearLayout.VERTICAL);return layout;}
    private void section(LinearLayout parent,String title){
        TextView view=label(title,13,true);
        view.setTextColor(colors.muted);
        view.setPadding(0,dp(12),0,dp(8));
        if(android.os.Build.VERSION.SDK_INT>=28)view.setAccessibilityHeading(true);
        parent.addView(view,-1,-2);
    }
    private void nativeFallback(){
        if(showingNative||root==null||closing)return;
        boolean wasFocused=field.hasFocus();
        cancelPress();
        scene=null;dragArea=null;blockedRelease=false;
        root.removeAllViews();
        showingNative=true;
        LinearLayout box=column();
        nativeScroll=new ScrollView(host);
        nativeScroll.setFillViewport(false);
        LinearLayout content=column();
        content.setPadding(dp(16),dp(8),dp(16),dp(12));
        LinearLayout heading=new LinearLayout(host);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout copy=column();
        TextView title=label("Куда должна подъехать машина?",20,true);
        if(android.os.Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
        copy.addView(title);
        TextView detail=label(identity,14,false);detail.setTextColor(colors.muted);
        detail.setPadding(0,dp(4),0,dp(8));copy.addView(detail);
        heading.addView(copy,new LinearLayout.LayoutParams(0,-2,1));
        Button close=button("","CLOSE",this::cancel);
        close.setContentDescription("Закрыть");
        close.setBackground(ripple(Color.TRANSPARENT,colors.muted,24));
        heading.addView(close,new LinearLayout.LayoutParams(dp(48),dp(48)));
        content.addView(heading,new LinearLayout.LayoutParams(-1,-2));
        if(available()){
            if(!directions.isEmpty()){
                section(content,"Направление");
                nativeDirections=column();content.addView(nativeDirections);
            }
            section(content,"Остановки маршрута");
            LinearLayout searchRow=new LinearLayout(host);
            searchRow.setGravity(Gravity.CENTER_VERTICAL);
            searchRow.setBackground(round(colors.high,28));
            field.setBackgroundColor(Color.TRANSPARENT);field.setPadding(dp(16),0,0,0);
            searchRow.addView(field,new LinearLayout.LayoutParams(0,dp(56),1));
            Button clear=button("","CLOSE",()->{field.setText("");field.requestFocus();});
            clear.setContentDescription("Очистить поиск");
            clear.setBackground(ripple(Color.TRANSPARENT,colors.muted,24));
            searchRow.addView(clear,new LinearLayout.LayoutParams(dp(48),dp(48)));
            nativeClear=clear;
            content.addView(searchRow,new LinearLayout.LayoutParams(-1,-2));
            nativeStops=column();content.addView(nativeStops,new LinearLayout.LayoutParams(-1,-2));
        }else{
            TextView hint=label("Выберите точку на карте, куда должна подъехать машина.",14,false);
            hint.setTextColor(colors.muted);
            content.addView(hint,-1,-2);
        }
        nativeScroll.addView(content);
        box.addView(nativeScroll,new LinearLayout.LayoutParams(-1,0,1));
        Button map=button("Выбрать точку на карте","MAP",()->command(2));
        map.setTextColor(colors.accent);
        SlintRender.icon(map,"MAP",colors.accent,dp(24));
        map.setBackground(ripple(colors.soft,colors.accent,28));
        LinearLayout.LayoutParams footer=new LinearLayout.LayoutParams(-1,-2);
        footer.setMargins(dp(16),dp(8),dp(16),dp(12));
        box.addView(map,footer);
        root.addView(box,new FrameLayout.LayoutParams(-1,-1));
        if(wasFocused)field.requestFocus();
        refresh(true);
    }
    private void refreshNative(boolean reset){
        if(nativeClear!=null)nativeClear.setVisibility(field.length()>0?View.VISIBLE:View.GONE);
        if(!reset)return;
        if(nativeDirections!=null){
            nativeDirections.removeAllViews();
            for(int i=0;i<directions.size();i++){
                final int index=i;
                boolean active=i==selected;
                int fill=active?colors.selected:colors.container;
                int ink=active?colors.onSelected:colors.ink;
                Button view=button(terminal(directions.get(i)),active?"CHECK":"DIRECTIONS",()->command(100+index));
                view.setSelected(active);
                view.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
                view.setTextColor(ink);
                SlintRender.icon(view,active?"CHECK":"DIRECTIONS",ink,dp(24));
                view.setBackground(ripple(fill,ink,12));
                LinearLayout.LayoutParams row=new LinearLayout.LayoutParams(-1,-2);
                row.bottomMargin=dp(2);
                nativeDirections.addView(view,row);
            }
        }
        if(nativeStops!=null){
            nativeStops.removeAllViews();
            if(matches.isEmpty()){
                TextView empty=label("Остановки не найдены",14,false);
                empty.setPadding(dp(12),dp(16),dp(12),dp(16));
                empty.setTextColor(colors.muted);
                nativeStops.addView(empty,-1,-2);
            }
            for(LabTransit.Stop stop:matches){
                Button view=button(label(stop),"",()->{if(matches.contains(stop))chooseStop(stop);});
                view.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
                view.setTextSize(16);view.setMinHeight(dp(56));view.setMinimumHeight(dp(56));
                view.setBackground(ripple(Color.TRANSPARENT,colors.ink,12));
                nativeStops.addView(view,new LinearLayout.LayoutParams(-1,-2));
            }
            if(field.hasFocus()&&nativeScroll!=null)nativeScroll.post(()->{
                if(field.hasFocus())nativeScroll.requestChildFocus(field,field);
            });
        }
    }
}
