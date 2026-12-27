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
    private final boolean dark,page;
    private final int ink,muted,accent,surface,container;
    private final float density;

    NativeSheet(NativeMapActivity screen,String title) { this(screen,title,null); }
    NativeSheet(NativeMapActivity screen,String title,Runnable back) {
        this.screen=screen;
        page=back!=null;
        boolean layers=title.equals("Слои карты");
        density=screen.getResources().getDisplayMetrics().density;
        dark=screen.night();
        ink=dark?0xffe7eaf1:0xff1e2430;
        muted=dark?0xffabb6c6:0xff606a7b;
        accent=dark?0xffa5c4ff:0xff224f9e;
        surface=dark?0xff1f232b:Color.WHITE;
        container=dark?0xff2b323d:0xfff0f3f8;
        dialog=new Dialog(screen,theme(dark));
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
            prev.setOnClickListener(v->dialog.cancel());
            header.addView(prev,dp(42),dp(48));
        } else {
            LinearLayout grip=row();
            grip.setGravity(Gravity.CENTER);
            View handle=new View(screen);
            handle.setBackground(background(dark?0xff424a58:0xffdee4ee,dp(3)));
            grip.addView(handle,dp(32),dp(4));
            root.addView(grip,MATCH,dp(6));
            View.OnTouchListener drag=new View.OnTouchListener(){
                float start;
                public boolean onTouch(View v,MotionEvent e){
                    switch(e.getActionMasked()){
                        case MotionEvent.ACTION_DOWN -> {root.animate().cancel();start=e.getRawY();}
                        case MotionEvent.ACTION_MOVE -> root.setTranslationY(Math.max(0,e.getRawY()-start));
                        case MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> {
                            if(e.getActionMasked()==MotionEvent.ACTION_UP && e.getRawY()-start>dp(64))dialog.cancel();
                            else root.animate().translationY(0).setDuration(150).start();
                        }
                    }
                    return true;
                }
            };
            grip.setOnTouchListener(drag);
            header.setOnTouchListener(drag);
        }
        TextView caption=text(title,20,ink,true);
        if(page) caption.setPadding(dp(11),0,0,0);
        header.addView(caption,weight());
        root.addView(header,MATCH,dp(page?64:50));
        if(page) divider();
        ScrollView scroll=new ScrollView(screen) {
            @Override protected void onMeasure(int w,int h){
                if(page){super.onMeasure(w,h);return;}
                int limit=Math.round(screen.mapView().getHeight()*(layers?.55f:.72f));
                int max=Math.max(dp(96),Math.min(MeasureSpec.getSize(h),limit));
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));
            }
        };
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(false);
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
            close.setOnClickListener(v->dialog.cancel());
            header.addView(close,dp(44),dp(44));
        }
        Window w=dialog.getWindow();
        if(w==null)return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        dialog.show();
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE|WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        w.setLayout(page?MATCH:Math.min(screen.getResources().getDisplayMetrics().widthPixels,dp(560)),page?MATCH:WRAP);
        View decor=w.getDecorView();
        int mask=View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        decor.setSystemUiVisibility(dark?decor.getSystemUiVisibility()&~mask:decor.getSystemUiVisibility()|mask);
        if (page) w.setStatusBarColor(surface);
        w.setNavigationBarColor(surface);
        if (page) root.setTranslationX(dp(18)); else root.setTranslationY(dp(28));
        root.animate().translationX(0).translationY(0).setDuration(180)
            .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }
    void dismiss(){dialog.dismiss();}

    void routes(java.util.List<LabRouter.Route> routes,int selected,java.util.function.IntConsumer select) {
        android.widget.EditText search=SlintRender.edit(screen);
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
        TextView item=text(label,page?13:12,page?accent:muted,!page);
        item.setPadding(dp(page?4:2),dp(page?(body.getChildCount()==0?2:22):body.getChildCount()==0?2:12),0,dp(6));
        body.addView(item,MATCH,WRAP);
    }
    void note(String label){
        TextView item=text(label,13,muted,false);
        item.setPadding(dp(4),dp(8),dp(4),dp(10));
        body.addView(item);
    }
    void install(String title,String info,Runnable action){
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
        body.addView(group,MATCH,WRAP);
    }
    void group(String[] titles,String[] symbols,Runnable... actions){
        for (int i=0;i<titles.length;i++){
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
            line.addView(sw,dp(48),dp(44));
            if(action==null)line.setOnClickListener(v->sw.toggle());
        } else {
            line.addView(icon("CHEVRON","Открыть",muted,14),dp(28),dp(44));
        }
        if(action!=null) click(line,action);
        body.addView(line,MATCH,WRAP);
    }
    private String mark(String title){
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
        if(title.contains("Сортировка") || title.contains("Фильтры"))return "FILTERS";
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
