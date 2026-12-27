package app.sloi.map;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;

/** Full-screen preference pages and the classic layers sheet, using the same Slint controls. */
final class NativeSheet {
    private static final int MATCH=-1, WRAP=-2;
    private final NativeMapActivity screen;
    private final Dialog dialog;
    private final LinearLayout body,header,root;
    private final boolean dark,page,layers;
    private static final java.util.WeakHashMap<NativeMapActivity,java.util.Map<String,Integer>> scrolls=new java.util.WeakHashMap<>();
    private final String scrollKey;
    private final ScrollView scroll;
    private int scrollPosition;
    private final SlintSheetModel model;
    private SlintScene scene;
    private boolean editable;
    private View visible;
    private SlintOptionsView options;
    private java.util.List<LabRouter.Route> routeOptions;
    private int selectedOption;
    private java.util.function.IntConsumer chooseOption;
    private Runnable optionsHeader;
    private android.widget.EditText fallbackFilter;
    private final int ink,muted,accent,surface,container;
    private final float density;

    NativeSheet(NativeMapActivity screen,String title) { this(screen,title,null); }
    NativeSheet(NativeMapActivity screen,String title,Runnable back) {
        this.screen=screen;
        page=back!=null;
        layers=title.equals("Слои карты");
        scrollKey=page||layers?title:null;
        java.util.Map<String,Integer> positions=scrolls.get(screen);
        scrollPosition=scrollKey==null||positions==null?0:positions.getOrDefault(scrollKey,0);
        density=screen.getResources().getDisplayMetrics().density;
        dark=screen.night();
        ink=dark?0xffe7eaf1:0xff1e2430;
        muted=dark?0xffabb6c6:0xff606a7b;
        accent=dark?0xffa5c4ff:0xff224f9e;
        surface=dark?0xff1f232b:Color.WHITE;
        container=dark?0xff2b323d:0xfff0f3f8;
        dialog=new SlintMotion.PanelDialog(screen,theme(dark));
        model=new SlintSheetModel(title,page,layers,()->SlintMotion.close(dialog,true));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        root=column();
        root.setBackground(page?new ColorDrawable(surface):roundedTop(surface,dp(26)));
        root.setPadding(dp(16),page?0:dp(7),dp(16),page?0:dp(9));
        header=row();
        if (page) {
            dialog.setOnCancelListener(d->{
                if (!screen.isFinishing() && !screen.isDestroyed()) back.run();
            });
            TextView prev=icon("BACK","Назад",ink,22);
            prev.setOnClickListener(v->SlintMotion.close(dialog,true));
            header.addView(prev,dp(42),dp(48));
        } else {
            LinearLayout grip=row();
            grip.setGravity(Gravity.CENTER);
            View handle=new View(screen);
            handle.setBackground(background(dark?0xff424a58:0xffdee4ee,dp(3)));
            grip.addView(handle,dp(32),dp(4));
            root.addView(grip,MATCH,dp(6));
            View.OnTouchListener drag=SlintMotion.drag(dialog,root);
            grip.setOnTouchListener(drag);
            header.setOnTouchListener(drag);
        }
        TextView caption=text(title,20,ink,true);
        if(page) caption.setPadding(dp(11),0,0,0);
        header.addView(caption,weight());
        root.addView(header,MATCH,dp(page?64:50));
        if(page) divider();
        scroll=new ScrollView(screen) {
            @Override protected void onMeasure(int w,int h){
                if(page){super.onMeasure(w,h);return;}
                int limit=Math.round(screen.mapView().getHeight()*(layers?.55f:.72f));
                int max=Math.max(dp(96),Math.min(MeasureSpec.getSize(h),limit));
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));
            }
        };
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnScrollChangeListener((v,x,y,previousX,previousY)->{
            if(visible==root && root.isAttachedToWindow() && dialog.isShowing()) saveScroll(Math.round(y/density));
        });
        body=column();
        body.setPadding(0,page?dp(11):0,0,page?dp(32):dp(3));
        scroll.addView(body);
        root.addView(scroll,new LinearLayout.LayoutParams(MATCH,page?0:WRAP,page?1:0));
        if(layers) {
            divider();
            TextView note=text("OpenStreetMap",10,muted,false);
            note.setPadding(dp(2),dp(7),0,0);
            root.addView(note);
        }
        if(!page) attachScrim(screen,root,dark);
        dialog.setContentView(root);
        dialog.setCanceledOnTouchOutside(!page);
    }
    // Keep the system bars clear and tint only the map, just like .scrim in
    // app.css. A separate WindowManager dim layer also darkens the bars and
    // can be composited differently from the activity on a Vulkan surface.
    static void attachScrim(android.app.Activity activity,View sheet,boolean dark) {
        android.view.ViewGroup content=activity.findViewById(android.R.id.content);
        View shade=new View(activity);
        shade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        shade.setBackgroundColor(dark?0x94000000:0x4714181f);
        SlintMotion.shade(sheet,shade);
        sheet.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){
                if(shade.getParent()==null) content.addView(shade,MATCH,MATCH);
            }
            @Override public void onViewDetachedFromWindow(View view){
                content.removeView(shade);
            }
        });
    }
    private void divider(){
        View rule=new View(screen);
        rule.setBackgroundColor(dark?0xff353e4b:0xffe0e6f0);
        root.addView(rule,MATCH,Math.max(1,dp(1)));
    }
    static int theme(boolean dark){
        return dark?android.R.style.Theme_Material_Dialog_Alert:android.R.style.Theme_Material_Light_Dialog_Alert;
    }
    private TextView icon(String name,String description,int color,int size){
        TextView b=text("",14,color,false);
        b.setGravity(Gravity.CENTER);
        b.setContentDescription(description);
        SlintRender.icon(b,name,color,dp(size));
        return b;
    }
    void headerAction(String title,Runnable action){
        optionsHeader=action;
        model.header(title,()->invoke(action));
        boolean settings="Настройки".equals(title);
        TextView b=settings?icon("FILTERS",title,muted,20):text(title,14,accent,true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(6),0,dp(6),0);
        click(b,action);
        header.addView(b,settings?dp(47):WRAP,dp(44));
    }
    void show(){
        if (screen.isFinishing() || screen.isDestroyed()) return;
        if(!page){
            TextView close=icon("CLOSE","Закрыть",ink,18);
            close.setOnClickListener(v->SlintMotion.close(dialog,true));
            header.addView(close,dp(44),dp(44));
        }
        visible=root;
        if(editable) {
            options=SlintOptionsView.create(screen,routeOptions,selectedOption,dark,
                ()->SlintMotion.close(dialog,true),optionsHeader==null?null:()->invoke(optionsHeader),
                index->invoke(()->chooseOption.accept(index)),this::fallbackOptions);
            if(options!=null) {
                visible=options;
                attachScrim(screen,options,dark);
                dialog.setContentView(options);
            }
        } else {
            scene=SlintScene.create(screen,SlintScene.SHEET,this::sceneAction,this::fallback);
            if(scene!=null) {
                model.scrollStart(scrollPosition);
                scene.update(model.encode(),dark);
                visible=scene;
                if(!page) {
                    attachScrim(screen,scene,dark);
                    View.OnTouchListener drag=SlintMotion.drag(dialog,scene);
                    scene.setOnTouchListener(new View.OnTouchListener() {
                        boolean dragging;
                        @Override public boolean onTouch(View view,MotionEvent event) {
                            if(event.getActionMasked()==MotionEvent.ACTION_DOWN)
                                dragging=event.getY()<dp(63) && event.getX()<view.getWidth()-dp(16+model.headerButtonWidth());
                            return dragging && drag.onTouch(view,event);
                        }
                    });
                }
                dialog.setContentView(scene);
            }
        }
        Window w=dialog.getWindow();
        if(w==null)return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        boolean mobileOptions=options!=null && screen.getResources().getConfiguration().screenWidthDp<=600;
        w.setGravity(options!=null&&!mobileOptions?Gravity.CENTER:Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        if(options!=null){
            // The modal is docked on phones and centered on larger screens.
            w.setWindowAnimations(0);
            dialog.show();
            SlintMotion.enter(dialog,visible,true,true);
        } else SlintMotion.show(dialog,visible,page);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        resizeWindow();
        if(visible==root)restoreScroll();
        View decor=w.getDecorView();
        int mask=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        decor.setSystemUiVisibility(dark?decor.getSystemUiVisibility()&~mask:decor.getSystemUiVisibility()|mask);
        if (page) w.setStatusBarColor(surface);
        w.setNavigationBarColor(surface);
    }
    private void saveScroll(int dp) {
        if(scrollKey==null)return;
        scrollPosition=Math.max(0,dp);
        scrolls.computeIfAbsent(screen,ignored->new java.util.HashMap<>()).put(scrollKey,scrollPosition);
    }
    private void restoreScroll() {
        int position=scrollPosition;
        scroll.post(()->{
            if(visible==root && dialog.isShowing())scroll.scrollTo(0,dp(position));
        });
    }
    private void sceneAction(int value) {
        if((value>>>16)==32767){
            saveScroll(value&0xffff);
            return;
        }
        model.dispatch(value);
        if(scene!=null && dialog.isShowing()) scene.update(model.encode(),dark);
    }
    private void fallback() {
        if(scene==null || !dialog.isShowing()) return;
        scene=null;
        visible=root;
        dialog.setContentView(root);
        resizeWindow();
        restoreScroll();
    }
    private void resizeWindow() {
        Window window=dialog.getWindow();
        if(window==null)return;
        int display=screen.getResources().getDisplayMetrics().widthPixels;
        if(options!=null) {
            boolean mobile=screen.getResources().getConfiguration().screenWidthDp<=600;
            window.setGravity(mobile?Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL:Gravity.CENTER);
            int width=mobile?display:Math.max(dp(180),Math.min(display-dp(32),dp(560)));
            int top=screen.getResources().getConfiguration().screenHeightDp<=430?8:48;
            int height=Math.max(dp(180),Math.min(screen.mapView().getHeight()-dp(mobile?top:32),dp(740)));
            window.setLayout(width,height);
            return;
        }
        window.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        int width=page?MATCH:Math.min(display,dp(560));
        int height=page?MATCH:scene==null?WRAP:
            dp(model.heightDp(Math.round(width/density),Math.round(screen.mapView().getHeight()/density),navigationInsetDp()));
        window.setLayout(width,height);
    }
    private int navigationInsetDp() {
        android.view.WindowInsets insets=screen.getWindow().getDecorView().getRootWindowInsets();
        if(insets==null)return 24;
        int bottom=android.os.Build.VERSION.SDK_INT>=30
            ? insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
            : insets.getStableInsetBottom();
        return Math.round(bottom/density);
    }
    private void fallbackOptions(String query) {
        if(options==null || !dialog.isShowing())return;
        options=null;
        visible=root;
        dialog.setContentView(root);
        if(fallbackFilter!=null) fallbackFilter.setText(query);
        resizeWindow();
    }
    private void invoke(Runnable action) {
        dialog.dismiss();
        action.run();
    }
    void dismiss(){dialog.dismiss();}

    void routes(java.util.List<LabRouter.Route> routes,int selected,java.util.function.IntConsumer select) {
        editable=true;
        routeOptions=java.util.List.copyOf(routes);
        selectedOption=selected;
        chooseOption=select;
        android.widget.EditText search=SlintRender.edit(screen);
        fallbackFilter=search;
        search.setSingleLine();
        search.setHint("Номер или вид транспорта");
        search.setTextColor(ink);
        search.setHintTextColor(muted);
        search.setTextSize(15);
        search.setBackground(background(container,dp(16)));
        search.setPadding(dp(14),0,dp(12),0);
        body.addView(search,MATCH,dp(46));
        TextView status=text("Найдено вариантов · "+routes.size(),13,muted,false);
        status.setPadding(dp(3),dp(12),dp(3),0);
        body.addView(status);
        LinearLayout list=column();
        body.addView(list,MATCH,WRAP);
        for (int i=0;i<routes.size();i++) {
            LabRouter.Route r=routes.get(i);
            int index=i;
            LinearLayout row=column();
            row.setPadding(dp(12),dp(11),dp(12),dp(11));
            row.setBackground(background(i==selected?(dark?0xff304568:0xffdae7ff):container,dp(17)));
            row.addView(text(r.title()+(i==selected?"  ·  На карте":""),15,ink,true));
            LinearLayout.LayoutParams line=new LinearLayout.LayoutParams(MATCH,dp(32));
            line.setMargins(0,dp(6),0,dp(5));
            row.addView(LabTimeline.create(screen,r.timeline(),dark),line);
            String description=r.description().split("\\n",2)[0];
            row.addView(text(description,13,muted,false));
            StringBuilder filter=new StringBuilder(description);
            for (LabTimeline.Segment segment:r.timeline()) filter.append(" ").append(segment.number());
            row.setTag(filter.toString().toLowerCase(java.util.Locale.ROOT));
            click(row,()->select.accept(index));
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(MATCH,WRAP);
            params.topMargin=dp(10);
            list.addView(row,params);
        }
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) {}
            public void afterTextChanged(android.text.Editable text) {
                String q=text.toString().trim().toLowerCase(java.util.Locale.ROOT);
                int count=0;
                for (int i=0;i<list.getChildCount();i++) {
                    View card=list.getChildAt(i);
                    boolean match=card.getTag().toString().contains(q);
                    card.setVisibility(match?View.VISIBLE:View.GONE);
                    if (match) count++;
                }
                status.setText(count==0?"Нет совпадений":"Найдено вариантов · "+count);
            }
        });
    }

    void section(String label) {
        model.section(label);
        TextView item=text(label,page?13:12,page?accent:muted,!page);
        item.setPadding(dp(page?4:2),dp(page?(body.getChildCount()==0?2:22):body.getChildCount()==0?2:12),0,dp(6));
        body.addView(item,MATCH,WRAP);
    }
    void note(String label){
        model.note(label);
        TextView item=text(label,13,muted,false);
        item.setPadding(dp(4),dp(8),dp(4),dp(10));
        body.addView(item);
    }
    void install(String title,String info,Runnable action){
        model.install(title,info,()->invoke(action));
        LinearLayout row=row();
        row.setPadding(dp(13),dp(13),dp(12),dp(13));
        row.setBackground(background(container,dp(20)));
        LinearLayout labels=column();
        labels.addView(text(title,14,ink,true));
        TextView description=text(info,12,muted,false);
        description.setPadding(0,dp(5),0,0);labels.addView(description);
        row.addView(labels,weight());
        TextView button=text("Установить",13,dark?0xff1d345b:Color.WHITE,true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(background(accent,dp(17)));
        click(button,action);
        row.addView(button,dp(101),dp(44));
        body.addView(row,MATCH,WRAP);
    }
    void version(Runnable action){
        model.version("Слои · "+BuildConfig.VERSION_NAME+"   ›",()->invoke(action));
        TextView item=text("Слои · "+BuildConfig.VERSION_NAME+"   ›",12,muted,false);
        item.setGravity(Gravity.CENTER);
        item.setPadding(0,dp(24),0,dp(20));
        item.setContentDescription("Слои "+BuildConfig.VERSION_NAME+". Дополнительные настройки");
        click(item,action);
        body.addView(item,MATCH,WRAP);
    }
    void segment(String[] values,int selected,java.util.function.IntConsumer select){
        LinearLayout group=row();
        group.setBackground(background(container,dp(19)));
        group.setPadding(dp(4),dp(4),dp(4),dp(4));
        for (int i=0;i<values.length;i++) {
            int index=i;
            TextView item=text(values[i],13,i==selected?accent:muted,true);
            item.setGravity(Gravity.CENTER);
            item.setSelected(i==selected);
            if(i==selected){ item.setBackground(background(surface,dp(15))); item.setElevation(dp(2)); }
            if(page&&values.length==2) {
                item.setOnClickListener(v->{
                    for(int j=0;j<group.getChildCount();j++){
                        TextView tab=(TextView)group.getChildAt(j);
                        tab.setSelected(j==index);
                        tab.setTextColor(j==index?accent:muted);
                        tab.setElevation(j==index?dp(2):0);
                        tab.setBackground(j==index?background(surface,dp(15)):null);
                    }
                    select.accept(index);
                });
            } else click(item,()->select.accept(index));
            group.addView(item,new LinearLayout.LayoutParams(0,dp(44),1));
        }
        model.segment(values,selected,index->group.getChildAt(index).performClick());
        body.addView(group,MATCH,WRAP);
    }
    void group(String[] titles,String[] symbols,Runnable... actions){
        for (int i=0;i<titles.length;i++){
            Runnable action=actions[i];
            model.link(titles[i],symbols[i],i==0,i==titles.length-1,()->invoke(action));
            LinearLayout line=row();
            int t=dp(i==0?19:5), b=dp(i==titles.length-1?19:5);
            GradientDrawable bg=background(container,0);
            bg.setCornerRadii(new float[]{t,t,t,t,b,b,b,b});
            line.setBackground(bg);
            line.setPadding(dp(13),0,dp(13),0);
            line.addView(icon(symbols[i],titles[i],accent,20),dp(22),dp(32));
            TextView copy=text(titles[i],15,ink,true);
            copy.setPadding(dp(12),dp(9),0,dp(9));
            line.addView(copy,weight());
            line.addView(icon("CHEVRON","Открыть",muted,12),dp(18),dp(22));
            line.setMinimumHeight(dp(56));
            click(line,actions[i]);
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(MATCH,WRAP);
            p.topMargin=dp(3);
            body.addView(line,p);
        }
    }
    void setting(String title,boolean initial,Consumer<Boolean> changed){
        LinearLayout line=row();
        line.setPadding(dp(5),dp(8),dp(4),0);
        TextView label=text(title,15,ink,false);
        line.addView(label,weight());
        CheckBox sw=SlintRender.toggle(screen);
        sw.setContentDescription(title); sw.setChecked(initial);
        sw.setOnCheckedChangeListener((v,b)->changed.accept(b));
        model.setting(title,initial,sw::setChecked);
        line.addView(sw,dp(48),dp(48));
        line.setOnClickListener(v->sw.toggle());
        body.addView(line,MATCH,WRAP);
    }
    void range(String title,int min,int max,int initial,java.util.function.IntConsumer changed){
        section(title);
        LinearLayout line=row();
        android.widget.SeekBar slider=SlintRender.slider(screen);
        slider.setContentDescription(title);
        slider.setMin(min);
        slider.setMax(max);
        slider.setProgress(initial);
        TextView value=text(initial+"%",14,ink,true);
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar b,int percent,boolean user){
                value.setText(percent+"%");
                if(user)changed.accept(percent);
            }
            public void onStartTrackingTouch(android.widget.SeekBar b){}
            public void onStopTrackingTouch(android.widget.SeekBar b){}
        });
        model.range(title,min,max,initial,next->{
            slider.setProgress(next);
            changed.accept(next);
        });
        line.addView(slider,weight());
        line.addView(value,dp(48),WRAP);
        body.addView(line,MATCH,WRAP);
    }
    void item(String title,String description,Runnable action){item(title,description,null,action,null);}
    void item(String title,String description,Boolean checked,Runnable action,Consumer<Boolean> changed){
        LinearLayout line=row();
        line.setMinimumHeight(dp(53));
        String glyph=mark(title);
        SlintRender.Item label=new SlintRender.Item(screen,title,description,glyph,Boolean.TRUE.equals(checked));
        line.addView(label,weight());
        if(checked!=null) {
            CheckBox sw=SlintRender.toggle(screen);
            sw.setContentDescription(title);
            sw.setChecked(checked);
            sw.setOnCheckedChangeListener((button,next)->{
                label.setActivated(next);
                label.invalidate();
                changed.accept(next);
            });
            model.item(title,description,glyph,checked,action==null?null:()->invoke(action),sw::setChecked);
            line.addView(sw,dp(48),dp(44));
            if(action==null)line.setOnClickListener(v->sw.toggle());
        } else {
            model.item(title,description,glyph,null,action==null?null:()->invoke(action),null);
            line.addView(icon("CHEVRON","Открыть",muted,14),dp(28),dp(44));
        }
        if(action!=null) click(line,action);
        body.addView(line,MATCH,WRAP);
    }
    private String mark(String title){
        if(title.contains("Питьевая вода"))return "WATER";
        if(title.contains("Слои GeoJSON"))return "LAYERS";
        if(title.contains("Слежение")) return "CLOCK";
        if(title.contains("Метро"))return "METRO";
        if(title.contains("транспорт") || title.contains("Транспорт") || title.contains("Автобус"))return "CITYBUS";
        if(title.contains("Маршрут") || title.contains("пути"))return "ROUTE";
        if(title.contains("Здания") || title.contains("здания"))return "BUILDING";
        if(title.contains("Тени"))return "SHADOW";
        if(title.contains("Ветер"))return "WIND";
        if(title.contains("скейта"))return "SKATE";
        if(title.contains("Закладки"))return "BOOKMARK";
        if(title.contains("интернета") || title.contains("Офлайн"))return "DOWNLOAD";
        if(title.contains("Время") || title.contains("Отправление"))return "CLOCK";
        if(title.contains("Сортировка"))return "SORT";
        if(title.contains("Фильтры"))return "FILTERS";
        if(title.contains("Выбрано"))return "CHECK";
        return "MAP";
    }
    private void click(View v,Runnable action){
        v.setOnClickListener(b->{dialog.dismiss();action.run();});
    }
    private LinearLayout.LayoutParams weight(){return new LinearLayout.LayoutParams(0,WRAP,1);}
    private int dp(int n){return Math.round(density*n);}
    private LinearLayout column(){LinearLayout v=new LinearLayout(screen);v.setOrientation(LinearLayout.VERTICAL);return v;}
    private LinearLayout row(){LinearLayout v=new LinearLayout(screen);v.setGravity(Gravity.CENTER_VERTICAL);return v;}
    private TextView text(String s,int size,int color,boolean medium){
        TextView v=SlintRender.text(screen);
        v.setText(s);v.setTextColor(color);v.setTextSize(size);
        v.setTypeface(Typeface.create(medium?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        v.setIncludeFontPadding(false);
        return v;
    }
    private static GradientDrawable roundedTop(int color,int r){
        GradientDrawable d=background(color,0);
        d.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});return d;
    }
    private static GradientDrawable background(int color,int r){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(r);return d;
    }
}
