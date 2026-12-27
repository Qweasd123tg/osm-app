package app.sloi.map;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Accessible, native rendering of the same search rows used by the Slint
 * scene. Query, filtering, search lifetime and actions belong to NativePlaces.
 */
final class NativeSearchPage extends LinearLayout {
    record Anchor(int row,int offset) {
        static final Anchor TOP=new Anchor(0,0);
    }

    interface Listener {
        void action(int id);
        void scroll(int revision,Anchor anchor,int estimatedOffset);
        void touch(int action);
    }

    private final Activity activity;
    private final MaterialPalette colors;
    private final boolean dark;
    private final Listener listener;
    private final float density;
    private final LinearLayout searchBar;
    private final ImageButton clear;
    private final Button[] tabs=new Button[3];
    private final View[] tabIndicators=new View[3];
    private final ListView list;
    private final Rows adapter=new Rows();
    private JSONArray lastRows;
    private int revision=-1;
    private int restoreToken;
    private boolean restoring;

    NativeSearchPage(Activity activity,boolean dark,EditText field,Listener listener) {
        super(activity);
        this.activity=activity;
        this.dark=dark;
        this.listener=listener;
        colors=MaterialPalette.of(dark);
        density=getResources().getDisplayMetrics().density;
        setOrientation(VERTICAL);
        setFocusableInTouchMode(true);
        int searchHeight=Math.max(56,Math.round(sp(20)/density)+20);
        int tabsHeight=Math.max(48,(int)Math.ceil(sp(14)/density*(getResources().getConfiguration().fontScale>1.4f?2.4:1.2))+10);

        LinearLayout header=row();
        header.addView(icon("BACK","Назад",colors.ink,1),new LayoutParams(dp(48),dp(48)));
        searchBar=row();
        searchBar.setBackground(shape(colors.high,searchHeight/2));
        searchBar.addView(icon("SEARCH","Поиск",colors.ink,4),new LayoutParams(dp(48),dp(48)));
        searchBar.addView(field,new LayoutParams(0,dp(searchHeight-8),1));
        clear=icon("CLOSE","Очистить запрос",colors.muted,3);
        searchBar.addView(clear,new LayoutParams(dp(48),dp(48)));
        header.addView(searchBar,new LayoutParams(0,dp(searchHeight),1));
        header.addView(icon("LOCATION","Моё место",colors.accent,2),new LayoutParams(dp(48),dp(48)));
        addView(header,new LayoutParams(-1,dp(searchHeight+8)));

        LinearLayout tabBar=row();
        String[] names={"Поиск","Закладки","История"};
        for(int i=0;i<names.length;i++){
            final int tab=i;
            LinearLayout item=new LinearLayout(activity);
            item.setOrientation(VERTICAL);
            Button button=new Button(activity);
            button.setText(names[i]);
            button.setTag("search-tab-"+i);
            button.setTextSize(14);
            button.setAllCaps(false);
            button.setMaxLines(2);
            button.setEllipsize(TextUtils.TruncateAt.END);
            button.setPadding(0,0,0,0);
            button.setMinimumWidth(0);
            button.setMinimumHeight(0);
            button.setStateListAnimator(null);
            button.setGravity(Gravity.CENTER);
            button.setBackground(ripple(Color.TRANSPARENT,16));
            button.setOnClickListener(v->listener.action(10+tab));
            item.addView(button,new LayoutParams(-1,0,1));
            View indicator=new View(activity);
            LayoutParams indicatorParams=new LayoutParams(dp(64),dp(3));
            indicatorParams.gravity=Gravity.CENTER_HORIZONTAL;
            item.addView(indicator,indicatorParams);
            tabs[i]=button;
            tabIndicators[i]=indicator;
            tabBar.addView(item,new LayoutParams(0,dp(tabsHeight),1));
        }
        addView(tabBar,new LayoutParams(-1,dp(tabsHeight)));
        View divider=new View(activity);
        divider.setBackgroundColor(colors.line);
        addView(divider,new LayoutParams(-1,dp(1)));

        list=new ListView(activity){
            @Override public boolean dispatchTouchEvent(MotionEvent event){
                if(event.getActionMasked()==MotionEvent.ACTION_DOWN){
                    restoreToken++;
                    restoring=false;
                }
                listener.touch(event.getActionMasked());
                return super.dispatchTouchEvent(event);
            }
        };
        list.setTag("search-results");
        list.setDivider(null);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setItemsCanFocus(true);
        list.setPadding(0,dp(6),0,dp(12));
        list.setClipToPadding(false);
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener(){
            @Override public void onScrollStateChanged(AbsListView view,int state){}
            @Override public void onScroll(AbsListView view,int first,int visible,int total){
                if(restoring||total==0)return;
                Anchor anchor=currentAnchor();
                listener.scroll(revision,anchor,adapter.offset(anchor));
            }
        });
        addView(list,new LayoutParams(-1,0,1));
    }

    void update(int tab,boolean hasQuery,boolean focused,JSONArray rows,int nextRevision,int scrollStart,Anchor anchor){
        clear.setVisibility(hasQuery?VISIBLE:GONE);
        searchBar.setBackground(shape(focused?colors.highest:colors.high,Math.max(28,Math.round(sp(20)/density+20)/2)));
        for(int i=0;i<tabs.length;i++){
            boolean selected=i==tab;
            tabs[i].setSelected(selected);
            tabs[i].setTextColor(selected?colors.accent:colors.muted);
            tabs[i].setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            tabIndicators[i].setBackground(shape(selected?colors.primary:Color.TRANSPARENT,3));
        }
        if(rows==lastRows&&revision==nextRevision)return;
        restoring=true;
        int token=++restoreToken;
        revision=nextRevision;
        if(rows!=lastRows){
            adapter.replace(rows);
            lastRows=rows;
        }
        Anchor target=anchor==null?adapter.anchor(scrollStart):anchor;
        restore(target);
        final int expected=revision;
        post(()->{
            if(expected!=revision||token!=restoreToken)return;
            // A new adapter may receive its children on the following layout.
            // Reapply only while this revision is current.
            restore(target);
            list.post(()->{
                if(expected!=revision||token!=restoreToken)return;
                restoring=false;
                Anchor actual=currentAnchor();
                listener.scroll(revision,actual,adapter.offset(actual));
            });
        });
    }

    Anchor currentAnchor() {
        View first=list.getChildAt(0);
        if(first==null)return Anchor.TOP;
        return new Anchor(Math.max(0,list.getFirstVisiblePosition()),
            Math.max(0,Math.round((list.getPaddingTop()-first.getTop())/density)));
    }

    private void restore(Anchor anchor) {
        if(adapter.getCount()==0)return;
        int row=Math.max(0,Math.min(adapter.getCount()-1,anchor.row()));
        int offset=row==anchor.row()?Math.max(0,anchor.offset()):0;
        list.setSelectionFromTop(row,-dp(offset));
    }

    private int dp(float value){return Math.round(value*density);}
    private float sp(float value){
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,value,getResources().getDisplayMetrics());
    }

    private LinearLayout row(){
        LinearLayout view=new LinearLayout(activity);
        view.setOrientation(HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private TextView copy(String value,int size,int ink,boolean medium){
        TextView text=new TextView(activity);
        text.setText(value);
        text.setTextColor(ink);
        text.setTextSize(size);
        text.setIncludeFontPadding(false);
        if(medium)text.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        return text;
    }

    private GradientDrawable shape(int fill,int radius){
        GradientDrawable background=new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private RippleDrawable ripple(int fill,int radius){
        int state=dark?0x24ffffff:0x18000000;
        return new RippleDrawable(ColorStateList.valueOf(state),shape(fill,radius),shape(Color.WHITE,radius));
    }

    private LabIcon glyph(String name,int size,int ink){
        return new LabIcon(name,dp(size),ink);
    }

    private ImageButton icon(String name,String description,int ink,int action){
        ImageButton button=new ImageButton(activity);
        button.setImageDrawable(glyph(name,24,ink));
        button.setScaleType(ImageView.ScaleType.CENTER);
        button.setContentDescription(description);
        button.setPadding(dp(12),dp(12),dp(12),dp(12));
        button.setBackground(ripple(Color.TRANSPARENT,24));
        bindAction(button,action);
        return button;
    }

    private void bindAction(View view,int action){
        view.setTag("search-action-"+action);
        view.setClickable(action>0);
        view.setFocusable(action>0);
        if(action>0)view.setOnClickListener(v->listener.action(action));
        else view.setOnClickListener(null);
    }

    private View badge(JSONObject data,int height,boolean marker){
        return placeBadge(activity,dark,data,height,marker);
    }

    static View placeBadge(Activity activity,boolean dark,JSONObject data,int height,boolean marker){
        MaterialPalette colors=MaterialPalette.of(dark);
        float density=activity.getResources().getDisplayMetrics().density;
        String custom=data.optString("badge");
        String icon=data.optString("icon");
        int fill=data.optInt("color");
        int count=data.optInt("badgeCount");
        boolean colored=fill!=0;
        int ink=colored?("METRO".equals(icon)?Color.WHITE:Color.luminance(fill)>.2f?0xff16181c:Color.WHITE):
            data.optBoolean("accented")?colors.accent:colors.muted;
        if(!colored)fill=data.optBoolean("accented")?colors.soft:colors.container;
        int width=marker&&count>2?height+(count>3?24:12):height;
        View view;
        if(!custom.isEmpty()){
            TextView label=new TextView(activity);
            label.setText(custom);
            label.setTextColor(ink);
            label.setTypeface(Typeface.create("sans-serif",Typeface.BOLD));
            label.setIncludeFontPadding(false);
            label.setGravity(Gravity.CENTER);
            label.setTextSize(TypedValue.COMPLEX_UNIT_DIP,count>2?height/3f:count==2?height*.36f:height/2f);
            label.setSingleLine(true);
            float advance=label.getPaint().measureText(custom);
            if(advance>(width-4)*density)label.setTextScaleX((width-4)*density/advance);
            view=label;
        }else{
            ImageView image=new ImageView(activity);
            image.setScaleType(ImageView.ScaleType.CENTER);
            int size=marker?(int)(height*.65f):20;
            int horizontal=Math.round((width-size)*density/2),vertical=Math.round((height-size)*density/2);
            image.setPadding(horizontal,vertical,horizontal,vertical);
            image.setImageDrawable(new LabIcon(icon,Math.round(size*density),ink));
            view=image;
        }
        GradientDrawable background=new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius((marker?height/2f:14)*density);
        view.setBackground(background);
        view.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        view.setLayoutParams(new LayoutParams(Math.round(width*density),Math.round(height*density)));
        return view;
    }

    private String sideDescription(String symbol,String title){
        return switch(symbol){
            case "DIRECTIONS" -> "Построить маршрут до "+title;
            case "CLOSE" -> "Удалить из истории · "+title;
            case "EDIT" -> "Изменить · "+title;
            default -> title;
        };
    }

    private final class Command extends LinearLayout {
        Command(int fill,int radius,int action,String description){
            super(activity);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setBackground(ripple(fill,radius));
            setContentDescription(description);
            bindAction(this,action);
        }
        @Override public CharSequence getAccessibilityClassName(){return Button.class.getName();}
        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info){
            super.onInitializeAccessibilityNodeInfo(info);
            info.setClassName(Button.class.getName());
        }
    }

    private View result(JSONObject entry,boolean route){
        LinearLayout outer=row();
        int action=entry.optInt("action");
        String title=entry.optString("title"), subtitle=entry.optString("subtitle");
        Command main=new Command(Color.TRANSPARENT,14,action,subtitle.isEmpty()?title:title+" · "+subtitle);
        main.setPadding(dp(4),dp(8),dp(4),dp(8));
        main.setMinimumHeight(dp(route?48:subtitle.isEmpty()?56:64));
        if(route){
            ImageView icon=new ImageView(activity);
            icon.setImageDrawable(glyph(entry.optString("icon"),24,colors.muted));
            icon.setScaleType(ImageView.ScaleType.CENTER);
            icon.setPadding(dp(6),dp(6),dp(6),dp(6));
            icon.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            main.addView(icon,new LayoutParams(dp(36),dp(36)));
        }else main.addView(badge(entry,36,entry.optInt("color")!=0&&!"METRO".equals(entry.optString("icon"))));
        LinearLayout labels=new LinearLayout(activity);
        labels.setOrientation(VERTICAL);
        labels.setGravity(Gravity.CENTER_VERTICAL);
        TextView name=copy(title,16,colors.ink,true);
        name.setMaxLines(subtitle.isEmpty()?3:2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        labels.addView(name,new LayoutParams(-1,-2));
        if(!subtitle.isEmpty()){
            TextView detail=copy(subtitle,14,colors.muted,false);
            detail.setMaxLines(2);
            detail.setEllipsize(TextUtils.TruncateAt.END);
            detail.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams detailParams=new LayoutParams(-1,-2);
            detailParams.topMargin=dp(2);
            labels.addView(detail,detailParams);
        }
        LayoutParams labelsParams=new LayoutParams(0,-2,1);
        labelsParams.leftMargin=dp(12);
        main.addView(labels,labelsParams);
        outer.addView(main,new LayoutParams(0,-2,1));
        for(String side:new String[]{"secondary","tertiary"}){
            int command=entry.optInt(side);
            if(command==0)continue;
            String symbol=entry.optString(side+"Icon");
            outer.addView(icon(symbol,sideDescription(symbol,title),"DIRECTIONS".equals(symbol)?colors.accent:colors.muted,command),
                new LayoutParams(dp(48),dp(48)));
        }
        return outer;
    }

    private View shortcut(JSONObject chip,boolean compact,int fill,int ink){
        String text=chip.optString("title");
        boolean plus=chip.optBoolean("plus");
        Command button=new Command(fill,24,chip.optInt("action"),plus?"Указать "+text.toLowerCase(java.util.Locale.ROOT):text);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(8),dp(6),dp(8),dp(6));
        button.setMinimumHeight(dp(44));
        String icon=chip.optString("icon");
        if(chip.optInt("color")!=0)button.addView(badge(chip,24,true));
        else if(!icon.isEmpty()){
            ImageView image=new ImageView(activity);
            image.setImageDrawable(glyph(icon,20,ink));
            image.setScaleType(ImageView.ScaleType.CENTER);
            image.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            button.addView(image,new LayoutParams(dp(20),dp(20)));
        }
        TextView caption=copy(text,compact?12:14,ink,true);
        caption.setGravity(Gravity.CENTER);
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams label=new LayoutParams(compact?0:-2,-2,compact?1:0);
        label.leftMargin=icon.isEmpty()?0:dp(5);
        button.addView(caption,label);
        if(plus&&(!compact||getResources().getConfiguration().screenWidthDp>=370)){
            ImageView add=new ImageView(activity);
            add.setImageDrawable(glyph("PLUS",14,colors.muted));
            add.setScaleType(ImageView.ScaleType.CENTER);
            add.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams trailing=new LayoutParams(dp(14),dp(14));
            trailing.leftMargin=dp(3);
            button.addView(add,trailing);
        }
        return button;
    }

    private View category(JSONObject entry){
        LinearLayout bar=row();
        bar.setPadding(0,dp(4),0,dp(4));
        String title=entry.optString("title");
        Command select=new Command(colors.container,16,entry.optInt("action"),"Категория · "+title);
        select.setPadding(dp(12),dp(6),dp(8),dp(6));
        select.setMinimumHeight(dp(44));
        if(entry.optInt("color")!=0){
            View dot=new View(activity);
            dot.setBackground(shape(entry.optInt("color"),6));
            LayoutParams dotParams=new LayoutParams(dp(12),dp(12));
            dotParams.rightMargin=dp(10);
            select.addView(dot,dotParams);
        }
        TextView caption=copy(title,16,colors.ink,false);
        caption.setMaxLines(2);
        caption.setEllipsize(TextUtils.TruncateAt.END);
        caption.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        select.addView(caption,new LayoutParams(0,-2,1));
        ImageView drop=new ImageView(activity);
        drop.setImageDrawable(glyph("DOWN",20,colors.muted));
        drop.setScaleType(ImageView.ScaleType.CENTER);
        drop.setPadding(dp(2),dp(2),dp(2),dp(2));
        select.addView(drop,new LayoutParams(dp(24),dp(24)));
        bar.addView(select,new LayoutParams(0,-2,1));
        int edit=entry.optInt("secondary"), add=entry.optInt("tertiary");
        if(edit>0)bar.addView(icon("EDIT","Изменить категорию "+title,colors.accent,edit),new LayoutParams(dp(48),dp(48)));
        if(add>0)bar.addView(icon("PLUS","Создать категорию",colors.accent,add),new LayoutParams(dp(48),dp(48)));
        return bar;
    }

    private View rowContent(JSONObject entry){
        int kind=entry.optInt("kind");
        switch(kind){
            case 0: return result(entry,false);
            case 8: return result(entry,true);
            case 1:{
                LinearLayout row=row();
                row.setPadding(0,dp(4),0,dp(4));
                boolean stacked=getResources().getConfiguration().fontScale>1.4f;
                if(stacked)row.setOrientation(VERTICAL);
                JSONArray chips=entry.optJSONArray("chips");
                if(chips!=null)for(int i=0;i<chips.length();i++){
                    JSONObject chip=chips.optJSONObject(i);
                    if(chip==null)continue;
                    LayoutParams params=stacked?new LayoutParams(-1,-2):new LayoutParams(0,-2,1);
                    if(i>0){
                        if(stacked)params.topMargin=dp(4);
                        else params.leftMargin=dp(6);
                    }
                    row.addView(shortcut(chip,!stacked,colors.container,colors.ink),params);
                }
                return row;
            }
            case 2:{
                TextView title=copy(entry.optString("title"),14,colors.muted,true);
                title.setPadding(dp(4),dp(8),dp(4),dp(4));
                if(Build.VERSION.SDK_INT>=28)title.setAccessibilityHeading(true);
                return title;
            }
            case 3: case 6: case 7:{
                LinearLayout row=row();
                row.setPadding(0,dp(4),0,dp(4));
                row.setGravity(kind==6?Gravity.END:Gravity.CENTER_VERTICAL);
                row.addView(shortcut(entry,false,kind==6?Color.TRANSPARENT:kind==7?colors.container:colors.soft,
                    kind==6?colors.muted:colors.accent),new LayoutParams(kind==6?-2:-1,-2));
                return row;
            }
            case 4: return category(entry);
            default:{
                TextView status=copy(entry.optString("title"),14,kind==9?colors.error:colors.muted,false);
                status.setPadding(dp(5),dp(8),dp(5),dp(8));
                status.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
                return status;
            }
        }
    }

    private final class Rows extends BaseAdapter {
        private JSONArray entries=new JSONArray();
        private int[] heights=new int[0];
        void replace(JSONArray rows){
            entries=rows;
            heights=new int[rows.length()];
            for(int i=0;i<heights.length;i++){
                JSONObject entry=rows.optJSONObject(i);
                int kind=entry==null?5:entry.optInt("kind");
                heights[i]=kind==0?(entry.optString("subtitle").isEmpty()?56:64):kind==2?32:kind==5||kind==9?40:52;
            }
            notifyDataSetChanged();
        }
        int offset(Anchor anchor){
            int total=anchor.offset();
            for(int i=0;i<anchor.row()&&i<heights.length;i++)total+=heights[i];
            return Math.max(0,total);
        }
        Anchor anchor(int offset){
            int row=0;
            while(row<heights.length-1&&offset>=heights[row])offset-=heights[row++];
            return new Anchor(row,Math.max(0,offset));
        }
        @Override public int getCount(){return entries.length();}
        @Override public JSONObject getItem(int position){return entries.optJSONObject(position);}
        @Override public long getItemId(int position){return position;}
        @Override public View getView(int position,View recycled,ViewGroup parent){
            JSONObject entry=getItem(position);
            LinearLayout shell=recycled instanceof LinearLayout existing?existing:new LinearLayout(activity);
            shell.setOrientation(VERTICAL);
            shell.removeAllViews();
            if(entry!=null)shell.addView(rowContent(entry),new LayoutParams(-1,-2));
            shell.setLayoutParams(new AbsListView.LayoutParams(-1,-2));
            // Preserve the scroll estimate for rows that have really been
            // measured, so switching renderer restores the nearest item.
            shell.setTag(position);
            if(recycled==null)shell.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob)->{
                if(view.getTag() instanceof Integer index&&index>=0&&index<heights.length&&b>t)
                    heights[index]=Math.round((b-t)/density);
            });
            return shell;
        }
    }
}
