package app.sloi.map;

import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.WindowInsets;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Full-screen preference pages and the classic layers sheet, using the same Slint controls. */
final class NativeSheet {
    private static final int MATCH=-1, WRAP=-2;
    private final NativeMapActivity screen;
    private final Dialog dialog;
    private final LinearLayout body,header,root;
    private final boolean dark,page,layers,reverse;
    private final Runnable returnTo;
    private boolean leaving;
    private static final java.util.WeakHashMap<NativeMapActivity,java.util.Map<String,Integer>> scrolls=new java.util.WeakHashMap<>();
    private final String scrollKey;
    private final ScrollView scroll;
    private int scrollPosition;
    private final SlintSheetModel model;
    private SlintScene scene;
    private FrameLayout insetHost;
    private boolean editable;
    private View visible;
    private SlintOptionsView options;
    private SlintOptionsView.SearchState optionsSearch;
    private java.util.List<LabRouter.Route> routeOptions;
    private int selectedOption;
    private java.util.function.IntConsumer chooseOption;
    private Runnable optionsHeader;
    private android.widget.EditText fallbackFilter;
    private final int ink,muted,accent,surface,container;
    private final MaterialPalette colors;
    private final float density;

    NativeSheet(NativeMapActivity screen,String title) { this(screen,title,null); }
    NativeSheet(NativeMapActivity screen,String title,Runnable back) { this(screen,title,back,false); }
    NativeSheet(NativeMapActivity screen,String title,Runnable back,boolean reverse) {
        this(screen,title,back,reverse,back!=null?"page/"+title:title.equals("Слои карты")?"sheet/"+title:null);
    }
    NativeSheet(NativeMapActivity screen,String title,Runnable back,boolean reverse,String scrollKey) {
        this.screen=screen;
        this.reverse=reverse;
        returnTo=back;
        page=back!=null;
        layers=title.equals("Слои карты");
        this.scrollKey=scrollKey;
        java.util.Map<String,Integer> positions=scrolls.get(screen);
        scrollPosition=scrollKey==null||positions==null?0:positions.getOrDefault(scrollKey,0);
        density=screen.getResources().getDisplayMetrics().density;
        dark=screen.night();
        colors=MaterialPalette.of(dark);
        ink=colors.ink;
        muted=colors.muted;
        accent=colors.accent;
        surface=colors.surface;
        container=colors.container;
        dialog=new SlintMotion.PanelDialog(screen,theme(dark)) {
            @Override public void cancel() {
                if (page) returnToParent();
                else super.cancel();
            }
        };
        model=new SlintSheetModel(title,page,layers,this::closeSheet);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        root=column();
        root.setBackground(page?new ColorDrawable(surface):roundedTop(surface,dp(26)));
        root.setPadding(dp(16),page?0:dp(7),dp(16),page?0:dp(9));
        header=row();
        if (page) {
            TextView prev=icon("BACK","Назад",ink,24);
            prev.setOnClickListener(v->returnToParent());
            header.addView(prev,dp(48),dp(48));
        } else {
            LinearLayout grip=row();
            grip.setGravity(Gravity.CENTER);
            View handle=new View(screen);
            handle.setBackground(background(colors.line,dp(3)));
            grip.addView(handle,dp(32),dp(4));
            root.addView(grip,MATCH,dp(6));
            View.OnTouchListener drag=SlintMotion.drag(dialog,root);
            grip.setOnTouchListener(drag);
            header.setOnTouchListener(drag);
        }
        TextView caption=text(title,page?22:20,ink,true);
        if(page) {
            caption.setPadding(dp(6),dp(8),0,dp(8));
        } else {
            caption.setSingleLine();
            caption.setEllipsize(android.text.TextUtils.TruncateAt.END);
        }
        header.addView(caption,weight());
        header.setMinimumHeight(dp(page?64:50));
        root.addView(header,MATCH,WRAP);
        if(page) divider();
        scroll=new ScrollView(screen) {
            @Override protected void onMeasure(int w,int h){
                if(page||layers){super.onMeasure(w,h);return;}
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
        root.addView(scroll,new LinearLayout.LayoutParams(MATCH,page||layers?0:WRAP,page||layers?1:0));
        if(layers) {
            divider();
            TextView note=text("OpenStreetMap",10,muted,false);
            note.setPadding(dp(2),dp(7),0,0);
            root.addView(note);
        }
        if(!page) attachScrim(screen,root,dark);
        dialog.setCanceledOnTouchOutside(!page);
    }
    // A modal opened by a full-screen editor must dim that editor, not
    // the map behind its Window. Keep the system bars clear in either case.
    // All callbacks run on the UI thread. Never keep an Activity alive.
    private static final java.util.List<java.lang.ref.WeakReference<FrameLayout>> pages=
        new java.util.ArrayList<>();

    static void registerPage(FrameLayout page) {
        var ref=new java.lang.ref.WeakReference<>(page);
        page.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View v){pages.add(ref);}
            @Override public void onViewDetachedFromWindow(View v){pages.remove(ref);}
        });
    }

    private static ViewGroup shadeParent(android.app.Activity activity) {
        for(int i=pages.size()-1;i>=0;i--){
            FrameLayout page=pages.get(i).get();
            if(page==null)pages.remove(i);
            else if(page.getContext()==activity && page.isAttachedToWindow() && page.isShown())return page;
        }
        return activity.findViewById(android.R.id.content);
    }

    static void attachScrim(android.app.Activity activity,View sheet,boolean dark) {
        View shade=new View(activity);
        shade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        shade.setBackgroundColor(MaterialPalette.of(dark).scrim);
        SlintMotion.shade(sheet,shade);
        sheet.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener(){
            @Override public void onViewAttachedToWindow(View view){
                if(shade.getParent()==null)shadeParent(activity).addView(shade,MATCH,MATCH);
            }
            @Override public void onViewDetachedFromWindow(View view){
                if(shade.getParent() instanceof ViewGroup parent)parent.removeView(shade);
            }
        });
    }
    private void divider(){
        View rule=new View(screen);
        rule.setBackgroundColor(colors.line);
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
        header.addView(b,settings?dp(48):WRAP,dp(48));
    }
    void show(){
        if (screen.isFinishing() || screen.isDestroyed()) return;
        if(!page){
            TextView close=icon("CLOSE","Закрыть",ink,18);
            close.setOnClickListener(v->SlintMotion.close(dialog,true));
            header.addView(close,dp(48),dp(48));
        }
        visible=root;
        if(editable) {
            options=SlintOptionsView.create(screen,routeOptions,selectedOption,dark,optionsSearch,
                ()->SlintMotion.close(dialog,true),optionsHeader==null?null:()->invoke(optionsHeader),
                index->invoke(()->chooseOption.accept(index)),this::fallbackOptions);
            if(options!=null) {
                visible=options;
                attachScrim(screen,options,dark);
                dialog.setContentView(options);
            } else dialog.setContentView(root);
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
            }
        }
        Window w=dialog.getWindow();
        if(w==null)return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        if(!editable) installInsetHost(w);
        boolean mobileOptions=options!=null && screen.getResources().getConfiguration().screenWidthDp<=600;
        w.setGravity(options!=null&&!mobileOptions?Gravity.CENTER:Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        if(options!=null){
            // The modal is docked on phones and centered on larger screens.
            w.setWindowAnimations(0);
            dialog.show();
            SlintMotion.enter(dialog,visible,true,true);
        } else SlintMotion.show(dialog,visible,page,reverse);
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        resizeWindow();
        if(visible==root)restoreScroll();
        View decor=w.getDecorView();
        int mask=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        decor.setSystemUiVisibility(dark?decor.getSystemUiVisibility()&~mask:decor.getSystemUiVisibility()|mask);
        if(insetHost==null) {
            if(page)w.setStatusBarColor(surface);
            w.setNavigationBarColor(surface);
        }
    }
    private void installInsetHost(Window window) {
        // Draw the surface behind transparent system bars. Android 35+
        // gesture navigation ignores setNavigationBarColor for these windows.
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS|
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS|
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        if(android.os.Build.VERSION.SDK_INT>=30) {
            window.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams attrs=window.getAttributes();
            attrs.setFitInsetsTypes(0);
            window.setAttributes(attrs);
        } else window.getDecorView().setSystemUiVisibility(window.getDecorView().getSystemUiVisibility()|
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if(android.os.Build.VERSION.SDK_INT>=28)window.setNavigationBarDividerColor(Color.TRANSPARENT);
        if(android.os.Build.VERSION.SDK_INT>=29)window.setNavigationBarContrastEnforced(false);

        insetHost=new FrameLayout(screen){
            private final Paint paint=new Paint();
            @Override protected void onDraw(Canvas canvas){
                super.onDraw(canvas);
                paint.setColor(surface);
                if(getPaddingTop()>0)canvas.drawRect(0,0,getWidth(),getPaddingTop(),paint);
                if(getPaddingBottom()>0)canvas.drawRect(0,getHeight()-getPaddingBottom(),getWidth(),getHeight(),paint);
                if(getPaddingLeft()>0)canvas.drawRect(0,getPaddingTop(),getPaddingLeft(),getHeight()-getPaddingBottom(),paint);
                if(getPaddingRight()>0)canvas.drawRect(getWidth()-getPaddingRight(),getPaddingTop(),
                    getWidth(),getHeight()-getPaddingBottom(),paint);
            }
        };
        if(page)registerPage(insetHost);
        insetHost.setWillNotDraw(false);
        insetHost.setOnApplyWindowInsetsListener((view,insets)->{
            applySheetInsets(insets);
            return android.os.Build.VERSION.SDK_INT>=30?WindowInsets.CONSUMED:insets.consumeSystemWindowInsets();
        });
        applySheetInsets(screen.getWindow().getDecorView().getRootWindowInsets());
        setInsetContent(visible);
        dialog.setContentView(insetHost);
        insetHost.requestApplyInsets();
    }
    private void applySheetInsets(WindowInsets insets) {
        if(insetHost==null||insets==null)return;
        int left=insets.getSystemWindowInsetLeft(),right=insets.getSystemWindowInsetRight();
        int top=page?insets.getSystemWindowInsetTop():0,bottom=insets.getSystemWindowInsetBottom();
        if(android.os.Build.VERSION.SDK_INT>=30) {
            android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            left=bars.left;right=bars.right;top=page?bars.top:0;bottom=bars.bottom;
        }
        if(left==insetHost.getPaddingLeft()&&top==insetHost.getPaddingTop()&&
                right==insetHost.getPaddingRight()&&bottom==insetHost.getPaddingBottom())return;
        insetHost.setPadding(left,top,right,bottom);
        insetHost.invalidate();
        if(dialog.isShowing())insetHost.post(()->{if(isShowing())resizeWindow();});
    }
    private void setInsetContent(View content) {
        insetHost.removeAllViews();
        boolean fill=page||layers||scene!=null;
        insetHost.addView(content,new FrameLayout.LayoutParams(MATCH,fill?MATCH:WRAP,Gravity.BOTTOM));
    }
    private void saveScroll(int dp) {
        scrollPosition=Math.max(0,dp);
        model.scrollStart(scrollPosition);
        if(scrollKey!=null) scrolls.computeIfAbsent(screen,ignored->new java.util.HashMap<>()).put(scrollKey,scrollPosition);
    }
    void startScrollDp(int position) {
        scrollPosition=Math.max(0,position);
        model.scrollStart(scrollPosition);
    }
    private void restoreScroll() {
        int position=scrollPosition;
        scroll.post(()->{
            if(visible==root && dialog.isShowing())scroll.scrollTo(0,dp(position));
        });
    }
    private void sceneAction(int value) {
        if(leaving||!dialog.isShowing()||!activityAlive())return;
        if((value>>>16)==32767){
            saveScroll(value&0xffff);
            return;
        }
        if(model.opensPage(value)) saveScroll(value&0xffff);
        model.dispatch(value);
        if(scene!=null && dialog.isShowing() && !leaving) scene.update(model.encode(),dark);
    }
    private void fallback() {
        if(scene==null || !dialog.isShowing()) return;
        scene=null;
        visible=root;
        if(insetHost!=null)setInsetContent(root);
        else dialog.setContentView(root);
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
        int bottom=insetHost==null?0:insetHost.getPaddingBottom();
        int widthPadding=insetHost==null?0:insetHost.getPaddingLeft()+insetHost.getPaddingRight();
        int height=page?MATCH:scene==null&&!layers?WRAP:
            dp(model.heightDp(Math.round((width-widthPadding)/density),Math.round(screen.mapView().getHeight()/density),
                Math.round(bottom/density),screen.getResources().getConfiguration().fontScale))+bottom;
        window.setLayout(width,height);
    }
    private void fallbackOptions(String query) {
        if(options==null || !dialog.isShowing())return;
        options=null;
        visible=root;
        dialog.setContentView(root);
        if(fallbackFilter!=null && !fallbackFilter.getText().toString().equals(query)){
            int position=optionsSearch.scroll;
            fallbackFilter.setText(query);
            optionsSearch.scroll=position;
        }
        startScrollDp(optionsSearch.scroll);
        resizeWindow();
        restoreScroll();
    }
    private boolean activityAlive() {
        return !screen.isFinishing() && !screen.isDestroyed();
    }
    private void rememberScroll() {
        if(visible==root && dialog.isShowing()) saveScroll(Math.round(scroll.getScrollY()/density));
    }
    private void returnToParent() {
        if(leaving || !dialog.isShowing()) return;
        dismiss();
        if(activityAlive()) returnTo.run();
    }
    private void closeSheet() {
        if(page) returnToParent();
        else SlintMotion.close(dialog,true);
    }
    private void invoke(Runnable action) {
        if(leaving) return;
        dismiss();
        if(activityAlive()) action.run();
    }
    void dismiss(){
        if(leaving) return;
        rememberScroll();
        leaving=true;
        SlintMotion.replace(dialog);
    }

    void routes(java.util.List<LabRouter.Route> routes,int selected,SlintOptionsView.SearchState searchState,
                java.util.function.IntConsumer select) {
        editable=true;
        optionsSearch=searchState;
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
        java.util.List<java.util.List<java.util.List<String>>> labels=new java.util.ArrayList<>();
        for (int i=0;i<routes.size();i++) {
            LabRouter.Route r=routes.get(i);
            labels.add(SlintOptionsView.routeLabels(r));
            int index=i;
            LinearLayout row=column();
            row.setPadding(dp(12),dp(11),dp(12),dp(11));
            row.setBackground(background(i==selected?(dark?0xff304568:0xffdae7ff):container,dp(17)));
            row.addView(text(r.title()+(i==selected?"  ·  На карте":""),15,ink,true));
            String arrival=LabJourneyDetails.arrival(r);
            if(!arrival.isEmpty())row.addView(text("К "+arrival,13,muted,false));
            LinearLayout.LayoutParams line=new LinearLayout.LayoutParams(MATCH,dp(32));
            line.setMargins(0,dp(6),0,dp(5));
            row.addView(LabTimeline.create(screen,r.timeline(),dark),line);
            String description=LabJourneyDetails.summary(r);
            if(description.isEmpty())description=r.description().split("\\n",2)[0];
            row.addView(text(description,13,muted,false));
            click(row,()->select.accept(index));
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(MATCH,WRAP);
            params.topMargin=dp(10);
            list.addView(row,params);
        }
        search.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s,int start,int count,int after) {}
            public void onTextChanged(CharSequence s,int start,int before,int count) {}
            public void afterTextChanged(android.text.Editable text) {
                String q=text.toString();
                optionsSearch.query=q;
                if(visible==root&&dialog.isShowing()){
                    optionsSearch.scroll=0;
                    scroll.scrollTo(0,0);
                }
                java.util.List<String> terms=SlintOptionsView.words(q);
                int count=0;
                for (int i=0;i<list.getChildCount();i++) {
                    View card=list.getChildAt(i);
                    boolean match=SlintOptionsView.matchesLabels(labels.get(i),terms);
                    card.setVisibility(match?View.VISIBLE:View.GONE);
                    if (match) count++;
                }
                status.setText(count==0?"Нет совпадений":"Найдено вариантов · "+count);
            }
        });
        search.setText(searchState.query);
        startScrollDp(searchState.scroll);
        scroll.setOnScrollChangeListener((view,x,y,oldX,oldY)->{
            if(visible==root&&dialog.isShowing()){
                saveScroll(Math.round(y/density));
                optionsSearch.scroll=Math.round(y/density);
            }
        });
    }

    void section(String label) {
        model.section(label);
        TextView item=text(label,page?13:12,page?accent:muted,!page);
        item.setPadding(dp(page?4:2),dp(page?(body.getChildCount()==0?2:22):body.getChildCount()==0?2:12),0,dp(6));
        body.addView(item,MATCH,WRAP);
    }
    Consumer<String> note(String label){
        Consumer<String> setModel=model.note(label);
        TextView item=text(label,13,muted,false);
        item.setPadding(dp(4),dp(8),dp(4),dp(10));
        item.setVisibility(label.isEmpty()?View.GONE:View.VISIBLE);
        body.addView(item);
        return next->{
            if(item.getText().toString().equals(next))return;
            setModel.accept(next);
            item.setText(next);
            item.setVisibility(next.isEmpty()?View.GONE:View.VISIBLE);
            refreshRows();
        };
    }
    void refreshRows() {
        if(scene!=null && isShowing()) scene.update(model.encode(),dark);
    }
    boolean isShowing() {return !leaving && dialog.isShowing() && activityAlive();}
    void onDismiss(Runnable callback) {dialog.setOnDismissListener(d->callback.run());}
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
        TextView button=text("Установить",13,colors.onPrimary,true);
        button.setGravity(Gravity.CENTER);
        button.setBackground(background(colors.primary,dp(24)));
        click(button,action);
        row.addView(button,dp(112),dp(48));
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
        for (int i=0;i<values.length;i++) {
            int index=i;
            TextView item=text(values[i],14,ink,true);
            item.setGravity(Gravity.CENTER);
            item.setPadding(dp(4),dp(5),dp(4),dp(5));
            item.setMinHeight(dp(48));
            item.setContentDescription(values[i]);
            item.setSelected(i==selected);
            styleSegment(item,i,values.length);
            item.setOnClickListener(v->{
                if(item.isSelected()) return;
                for(int j=0;j<group.getChildCount();j++){
                    TextView tab=(TextView)group.getChildAt(j);
                    tab.setSelected(j==index);
                    styleSegment(tab,j,values.length);
                }
                if(page) select.accept(index);
                else invoke(()->select.accept(index));
            });
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(0,WRAP,1);
            params.setMargins(i==0?0:dp(2),0,0,0);
            group.addView(item,params);
        }
        // Both representations use the same action. The model holds the
        // selected index and the fallback group mirrors it across updates.
        model.segment(values,selected,index->group.getChildAt(index).performClick());
        body.addView(group,MATCH,WRAP);
    }
    private void styleSegment(TextView item,int index,int count) {
        boolean selected=item.isSelected();
        int active=colors.selected;
        item.setTextColor(selected?colors.onSelected:ink);
        GradientDrawable fill=background(selected?active:container,0);
        float left=dp(selected||index==0?24:4),right=dp(selected||index==count-1?24:4);
        fill.setCornerRadii(new float[]{left,left,right,right,right,right,left,left});
        item.setBackground(fill);
    }

    void choices(String[] values,int selected,java.util.function.IntConsumer select) {
        model.choices(values,selected,index->invoke(()->select.accept(index)));
        for(int i=0;i<values.length;i++) {
            int index=i;
            boolean checked=index==selected;
            int fill=checked?colors.selected:container;
            int color=checked?colors.onSelected:ink;
            LinearLayout line=settingGroupRow(i==0,i==values.length-1,fill);
            TextView label=text(values[i],16,color,checked);
            label.setPadding(0,dp(10),0,dp(10));
            line.addView(label,weight());
            if(checked) line.addView(icon("CHECK","Выбрано",color,24),dp(32),dp(40));
            line.setSelected(checked);
            click(line,()->select.accept(index));
        }
    }
    void valueLink(String title,String value,boolean first,boolean last,Runnable action) {
        valueRow(title,value,first,last,action,true);
    }
    Consumer<String> valueControl(String title,String value,boolean first,boolean last,Runnable action) {
        return valueRow(title,value,first,last,action,false);
    }
    private Consumer<String> valueRow(String title,String value,boolean first,boolean last,Runnable action,boolean navigate) {
        Runnable selectedAction=navigate?()->invoke(action):action;
        Consumer<String> setModel=model.valueLink(title,value,first,last,selectedAction);
        LinearLayout line=settingGroupRow(first,last,container);
        TextView name=text(title,16,ink,false);
        name.setPadding(0,dp(10),dp(8),dp(10));
        line.addView(name,weight());
        TextView selected=text(value,13,accent,true);
        selected.setMaxWidth(dp(126));
        selected.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        line.addView(selected,WRAP,WRAP);
        line.addView(icon("CHEVRON","Открыть",muted,18),dp(26),dp(44));
        line.setOnClickListener(v->{if(isShowing())selectedAction.run();});
        return next->{
            if(selected.getText().toString().equals(next))return;
            setModel.accept(next);
            selected.setText(next);
            refreshRows();
        };
    }

    void action(String title,String glyph,Runnable callback) {
        model.action(title,glyph,callback);
        TextView button=text(title,14,colors.onSelected,true);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(16),dp(8),dp(16),dp(8));
        button.setMinHeight(dp(48));
        button.setBackground(background(colors.selected,dp(24)));
        if(!glyph.isEmpty())SlintRender.icon(button,glyph,colors.onSelected,dp(20));
        button.setOnClickListener(v->{if(isShowing())callback.run();});
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(MATCH,WRAP);
        params.topMargin=dp(4);params.bottomMargin=dp(4);
        body.addView(button,params);
    }
    private LinearLayout settingGroupRow(boolean first,boolean last,int color) {
        LinearLayout line=row();
        GradientDrawable bg=background(color,0);
        float t=dp(first?20:4),b=dp(last?20:4);
        bg.setCornerRadii(new float[]{t,t,t,t,b,b,b,b});
        line.setBackground(bg);
        line.setPadding(dp(16),0,dp(10),0);
        line.setMinimumHeight(dp(56));
        LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(MATCH,WRAP);
        params.topMargin=first?0:dp(3);
        body.addView(line,params);
        return line;
    }
    void group(String[] titles,String[] symbols,Runnable... actions){
        for (int i=0;i<titles.length;i++){
            Runnable action=actions[i];
            model.link(titles[i],symbols[i],i==0,i==titles.length-1,()->invoke(action));
            LinearLayout line=row();
            int t=dp(i==0?20:4), b=dp(i==titles.length-1?20:4);
            GradientDrawable bg=background(container,0);
            bg.setCornerRadii(new float[]{t,t,t,t,b,b,b,b});
            line.setBackground(bg);
            line.setPadding(dp(13),0,dp(13),0);
            line.addView(icon(symbols[i],titles[i],accent,24),dp(24),dp(32));
            TextView copy=text(titles[i],16,ink,true);
            copy.setPadding(dp(12),dp(9),0,dp(9));
            line.addView(copy,weight());
            line.addView(icon("CHEVRON","Открыть",muted,18),dp(24),dp(24));
            line.setMinimumHeight(dp(56));
            click(line,actions[i]);
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(MATCH,WRAP);
            p.topMargin=i==0?0:dp(3);
            body.addView(line,p);
        }
    }
    Consumer<Boolean> setting(String title,boolean initial,Consumer<Boolean> changed){
        LinearLayout line=row();
        line.setPadding(dp(5),dp(8),dp(4),0);
        TextView label=text(title,16,ink,false);
        line.setMinimumHeight(dp(64));
        line.addView(label,weight());
        CheckBox sw=SlintRender.toggle(screen);
        sw.setContentDescription(title);sw.setChecked(initial);
        boolean[] reflecting={false};
        sw.setOnCheckedChangeListener((v,b)->{if(!reflecting[0])changed.accept(b);});
        Consumer<Boolean> setModel=model.setting(title,initial,sw::setChecked);
        line.addView(sw,dp(56),dp(48));
        line.setOnClickListener(v->sw.toggle());
        body.addView(line,MATCH,WRAP);
        return next->{
            setModel.accept(next);
            reflecting[0]=true;
            try {sw.setChecked(next);} finally {reflecting[0]=false;}
            refreshRows();
        };
    }
    void range(String title, int min, int max, int initial, IntConsumer changed) {
        range(title, min, max, initial, null, changed);
    }

    void range(String title, int min, int max, int initial,
               IntFunction<String> format, IntConsumer changed) {
        section(title);
        LinearLayout line = row();
        android.widget.SeekBar slider = SlintRender.slider(screen);
        slider.setContentDescription(title);
        slider.setMax(max);
        slider.setMin(min);
        slider.setProgress(initial);
        IntFunction<String> display = format == null ? progress -> progress + "%"
            : progress -> java.util.Objects.toString(format.apply(progress), "");
        TextView value = text(display.apply(slider.getProgress()), 14, ink, true);
        Consumer<String> accessibleValue = label -> {
            if (format == null) return;
            if (android.os.Build.VERSION.SDK_INT >= 30) slider.setStateDescription(label);
            else slider.setContentDescription(title + ". " + label);
        };
        accessibleValue.accept(value.getText().toString());
        if (format != null) {
            value.setGravity(Gravity.CENTER);
            value.setMaxLines(2);
            value.setEllipsize(android.text.TextUtils.TruncateAt.END);
            // The value text is exposed as the seek bar's state, rather than
            // a second accessibility focus stop without any action.
            value.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        IntConsumer select = model.range(title, min, max, slider.getProgress(), format, next -> {
            slider.setProgress(next);
            changed.accept(next);
        });
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar b, int progress, boolean user) {
                String label = display.apply(progress);
                value.setText(label);
                accessibleValue.accept(label);
                if (user) select.accept(progress);
            }
            public void onStartTrackingTouch(android.widget.SeekBar b) {}
            public void onStopTrackingTouch(android.widget.SeekBar b) {}
        });
        line.addView(slider, weight());
        float fontScale = screen.getResources().getConfiguration().fontScale;
        int width = format == null ? dp(48) : Math.min(dp(Math.round(110 * Math.max(1f, fontScale))),
            Math.max(dp(80), Math.round(screen.getResources().getDisplayMetrics().widthPixels * .36f)));
        line.addView(value, width, WRAP);
        body.addView(line, MATCH, WRAP);
    }
    void item(String title,String description,Runnable action){
        item(title,description,null,action,null);
    }
    void item(String title,String description,Boolean checked,Runnable action,Consumer<Boolean> changed){
        item(title,description,mark(title),0,checked,action,changed);
    }
    void tintedItem(String title,String description,String glyph,int tint,Runnable action) {
        item(title,description,glyph,tint,null,action,null);
    }
    private void item(String title,String description,String glyph,int tint,Boolean checked,Runnable action,Consumer<Boolean> changed){
        LinearLayout line=row();
        line.setMinimumHeight(dp(56));
        line.setPadding(dp(2),dp(8),0,dp(8));
        TextView mark=icon(glyph,"",muted,22);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        styleItemMark(mark,glyph,tint,Boolean.TRUE.equals(checked));
        line.addView(mark,dp(34),dp(34));
        LinearLayout labels=column();
        labels.setPadding(dp(12),0,dp(8),0);
        labels.addView(text(title,16,ink,true));
        if(!description.isEmpty()) {
            TextView sub=text(description,13,muted,false);
            sub.setPadding(0,dp(3),0,0);
            labels.addView(sub);
        }
        line.addView(labels,weight());
        if(checked!=null) {
            CheckBox sw=SlintRender.toggle(screen);
            sw.setContentDescription("Показывать "+title);
            sw.setChecked(checked);
            sw.setOnCheckedChangeListener((button,next)->{
                styleItemMark(mark,glyph,tint,next);
                changed.accept(next);
            });
            model.item(title,description,glyph,tint,checked,action==null?null:()->invoke(action),sw::setChecked);
            line.addView(sw,dp(56),dp(48));
            if(action==null)line.setOnClickListener(v->sw.toggle());
        } else {
            model.item(title,description,glyph,tint,null,action==null?null:()->invoke(action),null);
            if(action!=null) line.addView(icon("CHEVRON","Открыть",muted,18),dp(28),dp(48));
        }
        if(action!=null) click(line,action);
        body.addView(line,MATCH,WRAP);
    }
    private void styleItemMark(TextView view,String glyph,int tint,boolean checked) {
        int foreground=tint==0?(checked?colors.accent:colors.muted):tint;
        int fill=tint==0?(checked?colors.soft:colors.container):0x24000000|(tint&0xffffff);
        view.setBackground(background(fill,dp(13)));
        SlintRender.icon(view,glyph,foreground,dp(22));
    }
    private String mark(String title){
        String lower=title.toLowerCase(java.util.Locale.ROOT);
        if(lower.contains("питьевая вода"))return "WATER";
        if(lower.contains("слои geojson"))return "LAYERS";
        if(lower.contains("слежение"))return "CLOCK";
        if(lower.contains("метро"))return "METRO";
        if(lower.contains("трамва"))return "TRAM";
        if(lower.contains("троллей"))return "TROLLEY";
        if(lower.contains("транспорт")||lower.contains("автобус"))return "CITYBUS";
        if(lower.contains("пешком"))return "WALK";
        if(lower.contains("велосипед"))return "BIKE";
        if(lower.contains("маршрут")||lower.contains("пути")||lower.contains("пересадок"))return "ROUTE";
        if(lower.contains("здани"))return "BUILDING";
        if(lower.contains("тени"))return "SHADOW";
        if(lower.contains("ветер"))return "WIND";
        if(lower.contains("скейт"))return "SKATE";
        if(lower.contains("закладки"))return "BOOKMARK";
        if(lower.contains("интернета")||lower.contains("офлайн")||lower.contains("без сети"))return "DOWNLOAD";
        if(lower.contains("время")||lower.contains("отправление"))return "CLOCK";
        if(lower.contains("сортировка"))return "SORT";
        if(lower.contains("фильтры"))return "FILTERS";
        if(lower.contains("выбрано"))return "CHECK";
        return "MAP";
    }
    private void click(View v,Runnable action){
        v.setOnClickListener(b->invoke(action));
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
