package app.sloi.map;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.CompoundButton;
import android.widget.TextView;

import java.util.function.Consumer;

/** Material surfaces shared by the map layers, settings and picker dialogs. */
final class NativeSheet {
    private static final int MATCH = -1, WRAP = -2;
    private final NativeMapActivity screen;
    private final Dialog dialog;
    private final LinearLayout body;
    private final LinearLayout header;
    private final boolean dark;
    private final int ink, muted, accent, surface, container;
    private final float density;

    NativeSheet(NativeMapActivity screen, String title) {
        this.screen = screen;
        density = screen.getResources().getDisplayMetrics().density;
        dark = screen.night();
        ink = dark ? 0xffeef1f7 : 0xff202735;
        muted = dark ? 0xffb8c5d8 : 0xff54637b;
        accent = dark ? 0xffa8c5ff : 0xff2457bb;
        surface = dark ? 0xff1b2029 : Color.WHITE;
        container = dark ? 0xff2b3543 : 0xffeff3fa;
        dialog = new Dialog(screen, theme(dark));
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = column();
        root.setBackground(background(surface,dp(27)));
        root.setPadding(dp(16),dp(10),dp(16),dp(14));
        View handle = new View(screen);
        handle.setBackground(background(dark ? 0xff62708a : 0xffc0c8d5,dp(3)));
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(dp(36),dp(4));
        hp.gravity = Gravity.CENTER_HORIZONTAL;
        root.addView(handle,hp);
        header = row();
        TextView label = text(title,21,ink,true);
        header.addView(label, weight());
        root.addView(header, MATCH,dp(56));
        header.setOnTouchListener(new View.OnTouchListener() {
            float start;
            public boolean onTouch(View v,MotionEvent event) {
                switch(event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN -> start = event.getRawY();
                    case MotionEvent.ACTION_MOVE -> root.setTranslationY(Math.max(0,event.getRawY()-start));
                    case MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (event.getActionMasked()==MotionEvent.ACTION_UP && event.getRawY()-start>dp(65)) dialog.dismiss();
                        else root.animate().translationY(0).setDuration(140).start();
                    }
                }
                return true;
            }
        });
        ScrollView scroll = new ScrollView(screen) {
            @Override protected void onMeasure(int w,int h) {
                int max = Math.max(dp(100), screen.mapView().getHeight() * 72 / 100);
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(Math.min(MeasureSpec.getSize(h),max), MeasureSpec.AT_MOST));
            }
        };
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        body = column();
        scroll.addView(body);
        root.addView(scroll,MATCH,WRAP);
        dialog.setContentView(root);
        dialog.setCanceledOnTouchOutside(true);
    }

    static int theme(boolean dark) {
        return dark ? android.R.style.Theme_Material_Dialog_Alert : android.R.style.Theme_Material_Light_Dialog_Alert;
    }

    static void present(Activity a, AlertDialog dialog, boolean dark) {
        if (a.isFinishing() || a.isDestroyed()) return;
        dialog.show();
        Window w = dialog.getWindow();
        if (w == null) return;
        int radius = Math.round(26 * a.getResources().getDisplayMetrics().density);
        w.setBackgroundDrawable(background(dark ? 0xff20252e : Color.WHITE, radius));
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        configure(a,w);
        for (int which : new int[]{-1,-2,-3}) if (dialog.getButton(which)!=null) {
            android.widget.Button b = dialog.getButton(which);
            b.setTextColor(dark ? 0xffb6ceff : 0xff2457bb);
            b.setAllCaps(false);
        }
    }

    private static void configure(Activity a, Window w) {
        w.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        w.setDimAmount(.28f);
        w.setWindowAnimations(android.R.style.Animation_Dialog);
        w.setLayout(Math.min(a.getResources().getDisplayMetrics().widthPixels,
            Math.round(560*a.getResources().getDisplayMetrics().density)), WRAP);
    }

    void headerAction(String title, Runnable callback) {
        if ("Настройки".equals(title)) {
            View settings = new Pictogram(screen,title,muted);
            settings.setContentDescription(title);
            click(settings,callback);
            header.addView(settings,dp(37),dp(37));
            return;
        }
        TextView b = text(title,14,accent,true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(7),0,dp(7),0);
        b.setMinWidth(dp(44));
        click(b,callback);
        header.addView(b, WRAP,dp(48));
    }

    void show() {
        if (screen.isFinishing() || screen.isDestroyed()) return;
        TextView close = text("×",26,muted,false);
        close.setContentDescription("Закрыть");
        close.setGravity(Gravity.CENTER);
        click(close,()->{});
        header.addView(close,dp(40),dp(48));
        dialog.show();
        Window w=dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            configure(screen,w);
            w.getDecorView().setTranslationY(dp(36));
            w.getDecorView().animate().translationY(0).setDuration(210).setInterpolator(
                new android.view.animation.DecelerateInterpolator()).start();
        }
    }

    void routes(java.util.List<LabRouter.Route> routes,int selected,java.util.function.IntConsumer select) {
        android.widget.EditText search=new android.widget.EditText(screen);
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
            row.addView(new LabTimeline(screen,r.timeline(),dark),line);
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
        TextView v = text(label,13,muted,true);
        v.setPadding(dp(2),dp(14),0,dp(7));
        body.addView(v);
    }

    void note(String label) {
        TextView v = text(label,13,muted,false);
        v.setPadding(dp(2),dp(9),dp(4),dp(8));
        body.addView(v);
    }

    void segment(String[] values, int index, java.util.function.IntConsumer select) {
        LinearLayout group = row();
        group.setBackground(background(container,dp(19)));
        group.setPadding(dp(5),dp(5),dp(5),dp(5));
        for (int i=0; i<values.length; i++) {
            int n=i;
            TextView v=text(values[i],14,i==index?accent:muted,true);
            v.setGravity(Gravity.CENTER);
            if (i==index) { v.setBackground(background(surface,dp(15))); v.setElevation(dp(2)); }
            click(v,()->select.accept(n));
            group.addView(v,new LinearLayout.LayoutParams(0,dp(44),1));
        }
        body.addView(group,MATCH,WRAP);
    }

    void item(String title,String description, Runnable action) { item(title,description,null,action,null); }

    void item(String title,String description,Boolean checked,Runnable action,Consumer<Boolean> changed) {
        LinearLayout line = row();
        line.setPadding(dp(4),dp(7),dp(6),dp(7));
        line.setMinimumHeight(dp(53));
        View icon = new Pictogram(screen,title,checked!=null && !checked ? muted : accent);
        icon.setBackground(background(checked!=null && checked ? (dark?0xff304568:0xffdae7ff) : container,dp(11)));
        line.addView(icon,dp(34),dp(34));
        LinearLayout labels=column();
        labels.setPadding(dp(12),0,dp(5),0);
        labels.addView(text(title,15,ink,true));
        if (!description.isEmpty()) {
            TextView subtitle=text(description,12,muted,false);
            subtitle.setPadding(0,dp(3),0,0);
            labels.addView(subtitle);
        }
        line.addView(labels,weight());
        if (checked!=null) {
            Toggle sw = new Toggle(screen,dark);
            sw.setContentDescription(title);
            sw.setChecked(checked);
            sw.setMinimumHeight(dp(40));
            sw.setOnCheckedChangeListener((button,next)->changed.accept(next));
            line.addView(sw,dp(48),dp(44));
            if(action==null) line.setOnClickListener(v->sw.toggle());
        } else {
            TextView next=text("›",22,muted,false);
            next.setGravity(Gravity.CENTER);
            line.addView(next,dp(26),dp(38));
        }
        if(action!=null) click(line,action);
        body.addView(line,MATCH,WRAP);
    }

    private void click(View v, Runnable action) {
        v.setOnClickListener(b -> { dialog.dismiss(); action.run(); });
    }
    private LinearLayout.LayoutParams weight(){ return new LinearLayout.LayoutParams(0,WRAP,1); }
    private int dp(int d){return Math.round(d*density);}
    private LinearLayout column(){LinearLayout v=new LinearLayout(screen);v.setOrientation(LinearLayout.VERTICAL);return v;}
    private LinearLayout row(){LinearLayout v=new LinearLayout(screen);v.setGravity(Gravity.CENTER_VERTICAL);return v;}
    private TextView text(String s,int size,int color,boolean medium){
        TextView v=new TextView(screen);
        v.setText(s); v.setTextColor(color);v.setTextSize(size);
        v.setTypeface(Typeface.create(medium?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        v.setIncludeFontPadding(false);
        return v;
    }
    private static GradientDrawable background(int color,int radius){
        GradientDrawable d=new GradientDrawable();d.setColor(color);
        d.setCornerRadii(new float[]{radius,radius,radius,radius,0,0,0,0});
        if (radius<24 || color!=Color.WHITE && color!=0xff1b2029 && color!=0xff20252e)
            d.setCornerRadius(radius);
        return d;
    }

    /** Retain the system switch semantics with the shape and colour of the map controls. */
    private static final class Toggle extends CompoundButton {
        private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean dark;
        private float progress;
        private final android.animation.ArgbEvaluator colors=new android.animation.ArgbEvaluator();
        private android.animation.ValueAnimator animation;
        Toggle(Activity activity,boolean dark) {
            super(activity);
            this.dark=dark;
            setButtonDrawable((android.graphics.drawable.Drawable)null);
            setBackground(null);
            setClickable(true);
            setFocusable(true);
        }
        @Override public CharSequence getAccessibilityClassName() { return "android.widget.Switch"; }
        @Override public void setChecked(boolean checked) {
            if (isChecked()==checked) return;
            super.setChecked(checked);
            float target=checked?1:0;
            if (animation!=null) animation.cancel();
            if (!isLaidOut()) { progress=target; return; }
            animation=android.animation.ValueAnimator.ofFloat(progress,target);
            animation.setDuration(165);
            animation.addUpdateListener(a->{progress=(float)a.getAnimatedValue();invalidate();});
            animation.start();
        }
        private int tint(int off,int on) {
            return (int)colors.evaluate(progress,off,on);
        }
        @Override protected void onDraw(Canvas c) {
            float d=getWidth()/48f;
            c.save();c.translate(0,getHeight()/2f);c.scale(d,d);
            p.setColor(tint(dark?0xff404955:0xffdce2ec,dark?0xffa8c5ff:0xff2856bb));
            c.drawRoundRect(3,-13,45,13,13,13,p);
            p.setColor(tint(dark?0xffc0cadb:0xff687689,dark?0xff172e57:Color.WHITE));
            c.drawCircle(16+16*progress,0,7+2.7f*progress,p);
            c.restore();
        }
    }
    private static final class Pictogram extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Path path = new Path();
        final LabIcon icon;
        final String title;
        Pictogram(Activity screen,String title,int color) {
            super(screen);this.title=title;paint.setColor(color);
            paint.setStrokeWidth(2);paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
            LabIcon.Kind kind = title.contains("Транспорт") || title.contains("транспорт") ? LabIcon.Kind.BUS
                : title.contains("Параметры пути") || title.contains("Маршрут") || title.contains("маршрут") ? LabIcon.Kind.ROUTE
                : title.contains("Закладки") ? LabIcon.Kind.BOOKMARK : title.contains("Поиск") ? LabIcon.Kind.SEARCH
                : title.contains("место") ? LabIcon.Kind.LOCATION : null;
            icon=kind==null?null:new LabIcon(kind,22,color);
        }
        @Override protected void onDraw(Canvas c) {
            float d=getWidth()/34f; c.save(); c.scale(d,d); c.translate(6,6);
            paint.setStyle(Paint.Style.STROKE);
            path.rewind();
            if(icon!=null) icon.draw(c);
            else if(title.contains("Метро")) {
                path.moveTo(2,17);path.lineTo(6,5);path.lineTo(11,14);path.lineTo(16,5);path.lineTo(20,17);c.drawPath(path,paint);
            } else if(title.contains("Здания")||title.contains("здания")) {
                paint.setStyle(Paint.Style.FILL);
                c.drawRect(3,7,9,19,paint);c.drawRect(11,2,16,19,paint);c.drawRect(17,12,20,19,paint);
            } else if(title.contains("Тени")||title.contains("Солнце")){
                c.drawCircle(11,11,8,paint);paint.setStyle(Paint.Style.FILL);c.drawArc(3,3,19,19,90,180,true,paint);
            } else if(title.contains("Ветер")){
                path.moveTo(2,7); path.lineTo(12,7); path.cubicTo(18,7,14,-1,10,4);
                path.moveTo(4,11); path.lineTo(17,11); path.cubicTo(22,11,21,5,18,6);
                path.moveTo(2,15); path.lineTo(12,15); path.cubicTo(18,15,14,23,10,18);
                c.drawPath(path,paint);
            } else if(title.contains("скейта")) {
                path.moveTo(1,11); path.quadTo(3,15,7,15); path.lineTo(15,15); path.quadTo(19,15,21,11);
                c.drawPath(path,paint);
                c.drawCircle(6,18,1.3f,paint); c.drawCircle(16,18,1.3f,paint);
                c.drawLine(11,2,11,10,paint);c.drawLine(7,6,15,6,paint);
            } else if(title.contains("энергии")) {
                c.drawRoundRect(2,6,18,16,2,2,paint); c.drawLine(21,9,21,13,paint);
                paint.setStyle(Paint.Style.FILL);c.drawRect(5,9,11,13,paint);
            } else if(title.contains("плавность")) {
                path.moveTo(2,12);path.lineTo(6,12);path.lineTo(9,4);path.lineTo(13,18);
                path.lineTo(16,12);path.lineTo(20,12);c.drawPath(path,paint);
            } else if(title.contains("Офлайн") || title.contains("без интернета")){
                c.drawLine(11,2,11,14,paint);path.moveTo(6,9);path.lineTo(11,14);path.lineTo(16,9);
                c.drawPath(path,paint);c.drawLine(4,19,18,19,paint);
            } else if(title.contains("Настройки")||title.contains("Дальность")){
                for(int i=0;i<2;i++) {
                    int x=i==0?8:14, y=7+i*8;
                    c.drawLine(3,y,x-2,y,paint); c.drawLine(x+2,y,19,y,paint); c.drawCircle(x,y,2.3f,paint);
                }
            } else if(title.contains("Слежение")){
                c.drawCircle(11,11,8,paint); c.drawLine(11,11,11,5,paint);c.drawLine(11,11,15,13,paint);
            } else {
                path.moveTo(3,5);path.lineTo(9,3);path.lineTo(14,6);path.lineTo(19,4);
                path.lineTo(19,17);path.lineTo(14,19);path.lineTo(9,16);path.lineTo(3,18);path.close();
                c.drawPath(path,paint);c.drawLine(9,3,9,16,paint);c.drawLine(14,6,14,19,paint);
            }
            c.restore();
        }
    }
}
