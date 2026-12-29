package app.sloi.map;

import android.app.Activity;
import android.app.Dialog;
import android.content.DialogInterface;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.FrameLayout;
import org.json.JSONArray;
import org.json.JSONObject;
import static app.sloi.map.NativePlacesStore.object;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.text.Editable;
import android.text.TextWatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Bottom sheet host shared by forms, pickers and confirmation dialogs.
 * Android handles the window, focus, keyboard, scrolling and accessibility.
 * Every text and interactive control is rendered by SlintRender.
 */
final class SlintAlert extends SlintMotion.PanelDialog {
    private View animatedRoot;
    private FrameLayout insetHost;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    private record Action(CharSequence title, DialogInterface.OnClickListener listener) {}

    private final Activity activity;
    private final boolean dark;
    private final boolean fullScreen;
    private final boolean scrollContent;
    private final CharSequence title;
    private final CharSequence message;
    private final CharSequence[] items;
    private final boolean singleChoice;
    private int checkedItem;
    private final DialogInterface.OnClickListener itemListener;
    private final View content;
    private final CharSequence filterHint;
    private final CharSequence[] groups;
    private final int[] itemGroups;
    private int selectedGroup;
    private final Action positive;
    private final Action negative;
    private final Action neutral;
    private final MaterialPalette colors;
    private final int surface;
    private final int text;
    private final int accent;
    private final int muted;
    private final int selected;
    private final int container;
    private boolean cancellable;
    private Button positiveButton;
    private Button negativeButton;
    private Button neutralButton;

    private SlintAlert(Builder b) {
        super(b.activity, b.dark ? android.R.style.Theme_Material_Dialog_Alert
            : android.R.style.Theme_Material_Light_Dialog_Alert);
        activity = b.activity;
        dark = b.dark;
        fullScreen = b.fullScreen;
        scrollContent = b.scrollContent;
        title = b.title;
        message = b.message;
        items = b.items;
        singleChoice = b.singleChoice;
        checkedItem = b.checkedItem;
        itemListener = b.itemListener;
        content = b.content;
        filterHint = b.filterHint;
        groups = b.groups;
        itemGroups = b.itemGroups;
        selectedGroup = b.selectedGroup;
        positive = b.positive;
        negative = b.negative;
        neutral = b.neutral;
        colors=MaterialPalette.of(dark);
        surface=colors.surface;
        text=colors.ink;
        accent=colors.accent;
        muted=colors.muted;
        selected=colors.selected;
        container=colors.container;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        setCancelable(b.cancellable);
        setCanceledOnTouchOutside(b.cancellable);
        setOnCancelListener(b.cancelListener);
        setOnDismissListener(b.dismissListener);
    }

    @Override public void setCancelable(boolean flag) {
        super.setCancelable(flag);
        cancellable = flag;
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Slint menus cannot mix descriptive text and actions. Use a scrolling list header instead.
        if (!fullScreen && content==null && (items==null || !hasMessage()) && SlintRender.available(activity)) {
            SlintScene scene=SlintScene.create(activity,SlintScene.MENU,this::menuAction,this::restoreAndroid);
            if(scene!=null) {
                installMenu(scene);
                return;
            }
        }
        installAndroid();
    }

    private void installAndroid(){
        LinearLayout root = new LinearLayout(activity) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int limit = Math.round(activity.getResources().getDisplayMetrics().heightPixels * .90f);
                if (!fullScreen && MeasureSpec.getMode(heightSpec) != MeasureSpec.EXACTLY) {
                    if (MeasureSpec.getMode(heightSpec) != MeasureSpec.UNSPECIFIED) {
                        limit = Math.min(limit, MeasureSpec.getSize(heightSpec));
                    }
                    heightSpec = MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST);
                }
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        animatedRoot=root;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(fullScreen ? new ColorDrawable(surface) : sheetBackground());
        root.setPadding(dp(14), dp(8), dp(14), dp(12));

        // Both the handle and header can drag down the sheet without
        // interfering with scrolling the form or selecting its controls.
        View.OnTouchListener drag = cancellable ? SlintMotion.drag(this, root) : null;
        android.widget.FrameLayout handleArea = new android.widget.FrameLayout(activity);
        View grip = new View(activity);
        grip.setBackground(round(muted, 2));
        grip.setAlpha(.4f);
        handleArea.addView(grip, new android.widget.FrameLayout.LayoutParams(dp(32), dp(4), Gravity.CENTER));
        handleArea.setOnTouchListener(drag);
        if (!fullScreen) root.addView(handleArea, MATCH, dp(15));

        LinearLayout heading = new LinearLayout(activity);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        if (title != null && title.length() > 0) {
            TextView label = label(title, 20, true);
            label.setPadding(dp(8), dp(6), dp(4), dp(6));
            if (android.os.Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
            heading.addView(label, new LinearLayout.LayoutParams(0, WRAP, 1));
        } else {
            heading.addView(new View(activity), new LinearLayout.LayoutParams(0, 1, 1));
        }
        if (cancellable) {
            Button close = SlintRender.button(activity);
            SlintRender.icon(close,"CLOSE",muted,dp(24));
            close.setTextSize(25);
            close.setTextColor(muted);
            close.setContentDescription("Закрыть");
            close.setPadding(0, 0, 0, 0);
            close.setMinWidth(0);
            close.setMinimumWidth(0);
            close.setBackground(new ColorDrawable(Color.TRANSPARENT));
            close.setElevation(0);
            close.setStateListAnimator(null);
            close.setOnClickListener(v -> cancel());
            heading.addView(close, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }
        heading.setOnTouchListener(drag);
        if (!fullScreen) root.addView(heading, MATCH, WRAP);

        View body = null;
        if (items != null) {
            body = itemList();
        } else if ((content instanceof ScrollView || !scrollContent) && content != null && message == null) {
            body = content;
        } else {
            LinearLayout fields = new LinearLayout(activity);
            fields.setOrientation(LinearLayout.VERTICAL);
            if (hasMessage()) fields.addView(messageView(), MATCH, WRAP);
            if (content != null) fields.addView(content, MATCH, WRAP);
            ScrollView scroller = new ScrollView(activity);
            scroller.setFillViewport(false);
            scroller.addView(fields, MATCH, WRAP);
            body = scroller;
        }
        // Dialog bodies may contain a large list of stops or a form which
        // needs the soft keyboard. The title and footer stay outside scrolling.
        root.addView(body, new LinearLayout.LayoutParams(MATCH, 0, 1));

        if (neutral != null || negative != null || positive != null) {
            LinearLayout footer = new LinearLayout(activity);
            footer.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            footer.setPadding(dp(2), dp(9), dp(2), 0);
            int count = (neutral == null ? 0 : 1) + (negative == null ? 0 : 1) + (positive == null ? 0 : 1);
            neutralButton = appendButton(footer, neutral, BUTTON_NEUTRAL, count);
            negativeButton = appendButton(footer, negative, BUTTON_NEGATIVE, count);
            positiveButton = appendButton(footer, positive, BUTTON_POSITIVE, count);
            root.addView(footer, MATCH, WRAP);
        }
        root.setFocusableInTouchMode(true);
        if (!fullScreen) NativeSheet.attachScrim(activity, root, dark);
        if(fullScreen)installFullScreenHost(root);
        else setContentView(root);
        root.requestFocus();
    }

    private void installFullScreenHost(View root) {
        insetHost=new FrameLayout(activity){
            private final Paint paint=new Paint();
            @Override protected void onDraw(Canvas canvas){
                super.onDraw(canvas);
                paint.setColor(surface);
                canvas.drawRect(0,0,getWidth(),getPaddingTop(),paint);
                canvas.drawRect(0,getHeight()-getPaddingBottom(),getWidth(),getHeight(),paint);
                canvas.drawRect(0,getPaddingTop(),getPaddingLeft(),getHeight()-getPaddingBottom(),paint);
                canvas.drawRect(getWidth()-getPaddingRight(),getPaddingTop(),getWidth(),getHeight()-getPaddingBottom(),paint);
            }
        };
        NativeSheet.registerPage(insetHost);
        insetHost.setWillNotDraw(false);
        insetHost.setOnApplyWindowInsetsListener((view,insets)->{
            applyFullScreenInsets(insets);
            return android.os.Build.VERSION.SDK_INT>=30?WindowInsets.CONSUMED:insets.consumeSystemWindowInsets();
        });
        insetHost.addView(root,new FrameLayout.LayoutParams(MATCH,MATCH));
        applyFullScreenInsets(activity.getWindow().getDecorView().getRootWindowInsets());
        setContentView(insetHost);
        insetHost.requestApplyInsets();
    }

    private void applyFullScreenInsets(WindowInsets insets) {
        if(insets==null||insetHost==null)return;
        int left=insets.getSystemWindowInsetLeft(),top=insets.getSystemWindowInsetTop(),
            right=insets.getSystemWindowInsetRight(),bottom=insets.getSystemWindowInsetBottom();
        if(android.os.Build.VERSION.SDK_INT>=30){
            android.graphics.Insets bars=insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            left=bars.left;top=bars.top;right=bars.right;
            // An editable full-screen form keeps its list above the IME as
            // well as the navigation bar, without applying both heights.
            bottom=Math.max(bars.bottom,insets.getInsets(WindowInsets.Type.ime()).bottom);
        }
        if(left==insetHost.getPaddingLeft()&&top==insetHost.getPaddingTop()&&
            right==insetHost.getPaddingRight()&&bottom==insetHost.getPaddingBottom())return;
        insetHost.setPadding(left,top,right,bottom);
        insetHost.invalidate();
    }

    private void configureFullScreenWindow(Window window) {
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS|
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN);
        window.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS|
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        if(android.os.Build.VERSION.SDK_INT>=30){
            window.setDecorFitsSystemWindows(false);
            WindowManager.LayoutParams attrs=window.getAttributes();
            attrs.setFitInsetsTypes(0);
            window.setAttributes(attrs);
        }else{
            View decor=window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()|View.SYSTEM_UI_FLAG_LAYOUT_STABLE|
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if(android.os.Build.VERSION.SDK_INT>=28)window.setNavigationBarDividerColor(Color.TRANSPARENT);
        if(android.os.Build.VERSION.SDK_INT>=29)window.setNavigationBarContrastEnforced(false);
    }

    private SlintScene menu;
    private EditText filterField;
    private int menuHeader,menuFooter,menuWidth,revision;
    private int[] heights;

    private int textHeight(CharSequence value,int available,int size,int min,int padding) {
        if(value==null || value.length()==0)return min;
        android.text.TextPaint paint=new android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
            size,activity.getResources().getDisplayMetrics()));
        float scale=activity.getResources().getDisplayMetrics().density;
        android.text.StaticLayout lines=android.text.StaticLayout.Builder.obtain(value,0,value.length(),paint,
            Math.max(1,dp(available-4))).setIncludePad(false).build();
        float height=Math.max(lines.getHeight(),lines.getLineCount()*paint.getTextSize()*1.4f);
        return Math.max(min,(int)Math.ceil(height/scale)+padding);
    }

    private void installMenu(SlintScene scene){
        menu=scene;
        float density=activity.getResources().getDisplayMetrics().density;
        menuWidth=Math.min(560,Math.round(activity.getResources().getDisplayMetrics().widthPixels/density));
        menuHeader=textHeight(title,menuWidth-92,20,64,32);
        int count=(positive!=null?1:0)+(negative!=null?1:0)+(neutral!=null?1:0);
        menuFooter=12;
        for(Action item:new Action[]{neutral,negative,positive})if(item!=null)
            menuFooter=Math.max(menuFooter,textHeight(item.title,(menuWidth-44)/count-16,14,48,18)+20);
        heights=new int[items==null ? 0 : items.length];
        int body=0;
        if(items!=null){
            for(int i=0;i<items.length;i++) {
                heights[i]=textHeight(items[i],menuWidth-(singleChoice?100:64),15,56,20);
                body+=heights[i];
            }
        } else body=textHeight(message,menuWidth-54,15,0,20);
        int filterHeight=filterHint==null ? 0 : groups==null||groups.length==0 ? 58 : 126;
        int total=dp(menuHeader+body+filterHeight+menuFooter);
        FrameLayout root=new FrameLayout(activity){
            @Override protected void onMeasure(int w,int h){
                int available=Math.round(activity.getResources().getDisplayMetrics().heightPixels*.90f);
                if(MeasureSpec.getMode(h)!=MeasureSpec.UNSPECIFIED)available=Math.min(available,MeasureSpec.getSize(h));
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(Math.min(total,available),MeasureSpec.EXACTLY));
            }
        };
        animatedRoot=root;
        root.setFocusableInTouchMode(true);
        root.addView(scene,MATCH,MATCH);
        if(cancellable){
            View.OnTouchListener drag=SlintMotion.drag(this,root);
            scene.setOnTouchListener(new View.OnTouchListener(){
                boolean active;
                @Override public boolean onTouch(View v,MotionEvent e){
                    if(e.getActionMasked()==MotionEvent.ACTION_DOWN)
                        active=e.getY()<dp(menuHeader) && e.getX()<v.getWidth()-dp(62);
                    return active && drag.onTouch(v,e);
                }
            });
        }
        if(filterHint!=null){
            filterField=new EditText(activity);
            filterField.setTextColor(text);
            filterField.setHintTextColor(muted);
            filterField.setHint(filterHint);
            filterField.setContentDescription(filterHint);
            filterField.setBackground(null);
            filterField.setTextSize(14);
            filterField.setPadding(0,0,0,0);
            filterField.setSingleLine(true);
            filterField.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(MATCH,dp(48),Gravity.TOP);
            lp.setMargins(dp(59),dp(menuHeader+filterHeight-58),dp(64),0);
            root.addView(filterField,lp);
            filterField.addTextChangedListener(new TextWatcher(){
                public void beforeTextChanged(CharSequence s,int start,int count,int after){}
                public void onTextChanged(CharSequence s,int start,int before,int count){}
                public void afterTextChanged(Editable value){publishMenu();}
            });
        }
        NativeSheet.attachScrim(activity,root,dark);
        setContentView(root);
        root.requestFocus();
        publishMenu();
    }
    private void publishMenu(){
        if(menu==null)return;
        JSONArray directions=new JSONArray(),rows=new JSONArray(),actions=new JSONArray();
        String query=filterField==null?"":searchable(filterField.getText());
        if(groups!=null)for(int i=0;i<groups.length;i++){
            directions.put(object("command",100+i,"label",groups[i].toString(),"selected",selectedGroup==i));
        }
        if(positive!=null || negative!=null || neutral!=null){
            Action[] buttons={neutral,negative,positive};
            for(int i=0;i<buttons.length;i++)if(buttons[i]!=null){
                actions.put(object("command",10+i,"label",buttons[i].title.toString(),"selected",i==2));
            }
        }
        int scrollStart=0;
        if(items==null){
            if(message!=null)rows.put(object("label",message.toString(),
                "extent",textHeight(message,menuWidth-54,15,0,20)));
        }else for(int i=0;i<items.length;i++){
            if(itemGroups!=null && itemGroups[i]!=selectedGroup)continue;
            if(!query.isEmpty()&&!searchable(items[i]).contains(query))continue;
            if(i<checkedItem)scrollStart+=heights[i];
            rows.put(object("label",items[i].toString(),"extent",heights[i],"command",1000+i,"selected",checkedItem==i));
        }
        JSONObject data=object("title",title==null?"":title.toString(),"description",items==null,
            "header",menuHeader,"footer",menuFooter,"cancel",cancellable,"filter",filterField!=null,
            "query",filterField!=null && filterField.length()!=0,"start",scrollStart,"revision",++revision,
            "groups",directions,"items",rows,"actions",actions);
        menu.update(data.toString(),dark);
    }
    private void menuAction(int id){
        if(menu==null||!isShowing())return;
        if(id==1 && cancellable)cancel();
        else if(id==2 && filterField!=null)filterField.setText("");
        else if(id>=1000 && items!=null && id-1000<items.length){
            int index=id-1000;
            if(singleChoice)checkedItem=index;
            if(itemListener!=null)itemListener.onClick(this,index);
            if(!singleChoice)dismiss();
            else if(isShowing())publishMenu();
        }else if(id>=100 && groups!=null && id-100<groups.length){
            selectedGroup=id-100;publishMenu();
        }else if(id>=10 && id<=12){
            Action command=id==10?neutral:id==11?negative:positive;
            if(command==null)return;
            int which=id==10?BUTTON_NEUTRAL:id==11?BUTTON_NEGATIVE:BUTTON_POSITIVE;
            if(command.listener!=null)command.listener.onClick(this,which);
            if(isShowing()){
                if(command.listener==null)SlintMotion.close(this,false);else dismiss();
            }
        }
    }
    private void restoreAndroid(){
        if(!isShowing()||menu==null)return;
        menu=null;
        installAndroid();
        SlintMotion.enter(this,animatedRoot,false,false);
    }
    private TextView label(CharSequence value, int size, boolean bold) {
        TextView view = SlintRender.text(activity);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(text);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private boolean hasMessage() { return message != null && message.length() > 0; }

    private TextView messageView() {
        TextView summary = label(message, 16, false);
        summary.setPadding(dp(10), dp(9), dp(10), dp(13));
        return summary;
    }

    private View itemList() {
        ListView list = new ListView(activity);
        if (hasMessage()) list.addHeaderView(messageView(), null, false);
        list.setDivider(null);
        list.setPadding(0, dp(5), 0, dp(5));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        List<Integer> matching = new ArrayList<>(items.length);
        for (int i = 0; i < items.length; i++) matching.add(i);
        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return matching.size(); }
            @Override public CharSequence getItem(int position) { return items[matching.get(position)]; }
            @Override public long getItemId(int position) { return matching.get(position); }
            @Override public boolean hasStableIds() { return true; }

            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView row = recycled instanceof TextView ? (TextView) recycled : SlintRender.text(activity);
                row.setText(getItem(position));
                row.setTextSize(16);
                boolean chosen = matching.get(position) == checkedItem;
                row.setTextColor(chosen ? colors.onSelected : text);
                row.setCompoundDrawablePadding(dp(10));
                row.setCompoundDrawablesRelative(null,null,
                    chosen?new LabIcon("CHECK",dp(20),colors.onSelected):null,null);
                row.setSelected(chosen);
                row.setActivated(chosen);
                row.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf((colors.ink & 0x00ffffff)|0x1a000000),
                    round(chosen ? selected : surface,12),round(Color.WHITE,12)));
                row.setMinimumHeight(dp(56));
                row.setPadding(dp(14), dp(14), dp(14), dp(14));
                row.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
                row.setClickable(false);
                row.setFocusable(false);
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, row, position, id) -> {
            int index = position - list.getHeaderViewsCount();
            if (index < 0) return;
            int which = matching.get(index);
            if (singleChoice) {
                checkedItem = which;
                adapter.notifyDataSetChanged();
            }
            if (itemListener != null) itemListener.onClick(this, which);
            if (!singleChoice) dismiss();
        });
        if (checkedItem >= 0 && checkedItem < items.length) list.setSelection(checkedItem + list.getHeaderViewsCount());
        if (filterHint == null) return list;

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Button[] directionButtons = groups == null ? new Button[0] : new Button[groups.length];
        if (directionButtons.length > 0) {
            TextView direction = label("Направление",13,true);
            direction.setPadding(dp(4),dp(6),dp(4),dp(4));
            body.addView(direction,MATCH,WRAP);
            LinearLayout choices = new LinearLayout(activity);
            for (int i = 0; i < groups.length; i++) {
                Button button = SlintRender.button(activity);
                SlintRender.icon(button,"ROUTE",accent,dp(15));
                button.setText(groups[i]);
                button.setAllCaps(false);
                button.setTextSize(13);
                button.setMinWidth(0);
                button.setMinimumWidth(0);
                button.setPadding(dp(6),dp(6),dp(6),dp(6));
                button.setSingleLine(false);
                button.setMaxLines(3);
                LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0,WRAP,1);
                if (i > 0) params.setMarginStart(dp(6));
                choices.addView(button,params);
                directionButtons[i] = button;
            }
            body.addView(choices,MATCH,WRAP);
        }
        TextView stops = label("Остановки маршрута",13,true);
        stops.setPadding(dp(4),dp(9),dp(4),dp(7));
        body.addView(stops,MATCH,WRAP);
        LinearLayout header = new LinearLayout(activity);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackground(round(container, 20));
        EditText query = SlintRender.edit(activity);
        query.setSingleLine(true);
        query.setHint(filterHint);
        query.setContentDescription(filterHint);
        query.setPadding(dp(14), 0, dp(8), 0);
        query.setBackground(new ColorDrawable(Color.TRANSPARENT));
        header.addView(query, new LinearLayout.LayoutParams(0, dp(48), 1));
        Button clear = SlintRender.button(activity);
        SlintRender.icon(clear,"CLOSE",muted,dp(18));
        clear.setContentDescription("Очистить поиск");
        clear.setTextSize(20);
        clear.setBackground(new ColorDrawable(Color.TRANSPARENT));
        clear.setPadding(0, 0, 0, 0);
        clear.setMinWidth(0);
        clear.setMinimumWidth(0);
        clear.setElevation(0);
        clear.setVisibility(View.GONE);
        clear.setOnClickListener(v -> query.setText(""));
        header.addView(clear, dp(48), dp(48));
        body.addView(header, MATCH, WRAP);

        TextView empty = label("Остановки не найдены", 14, false);
        empty.setTextColor(muted);
        empty.setPadding(dp(14), dp(12), dp(14), dp(12));
        body.addView(empty, MATCH, WRAP);
        body.addView(list, new LinearLayout.LayoutParams(MATCH, 0, 1));
        Runnable refresh = () -> {
            String value = searchable(query.getText());
            clear.setVisibility(query.length() == 0 ? View.GONE : View.VISIBLE);
            matching.clear();
            for (int i = 0; i < items.length; i++) {
                if ((itemGroups == null || itemGroups[i] == selectedGroup)
                    && searchable(items[i]).contains(value)) matching.add(i);
            }
            for (int i = 0; i < directionButtons.length; i++) {
                boolean active = i == selectedGroup;
                Button button = directionButtons[i];
                button.setBackground(round(active ? selected : container,active?28:12));
                button.setTextColor(active ? colors.onSelected : text);
                button.setSelected(active);
            }
            adapter.notifyDataSetChanged();
            list.setVisibility(matching.isEmpty() ? View.GONE : View.VISIBLE);
            empty.setVisibility(matching.isEmpty() ? View.VISIBLE : View.GONE);
            list.setSelection(0);
        };
        for (int i = 0; i < directionButtons.length; i++) {
            final int index = i;
            directionButtons[i].setOnClickListener(v -> {
                selectedGroup = index;
                refresh.run();
            });
        }
        query.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) { refresh.run(); }
            public void afterTextChanged(Editable s) {}
        });
        refresh.run();
        return body;
    }

    private static String searchable(CharSequence source) {
        return source.toString().trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    private Button appendButton(LinearLayout footer, Action action, int which, int count) {
        if (action == null) return null;
        Button button = SlintRender.button(activity);
        boolean primary = which == BUTTON_POSITIVE;
        button.setText(action.title);
        button.setAllCaps(false);
        button.setTextSize(14);
        button.setTextColor(primary ? colors.onPrimary : accent);
        button.setBackground(round(primary ? colors.primary : container, 24));
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(dp(48));
        button.setMinimumWidth(dp(48));
        button.setSingleLine(false);
        button.setGravity(Gravity.CENTER);
        button.setPadding(dp(10), dp(10), dp(10), dp(10));
        button.setElevation(0);
        button.setStateListAnimator(null);
        button.setOnClickListener(v -> {
            if (action.listener != null) action.listener.onClick(this, which);
            dismiss();
        });
        LinearLayout.LayoutParams layout = count == 1
            ? new LinearLayout.LayoutParams(WRAP, WRAP)
            : new LinearLayout.LayoutParams(0, WRAP, 1);
        if (footer.getChildCount() > 0) layout.setMarginStart(dp(6));
        footer.addView(button, layout);
        return button;
    }

    Button getButton(int which) {
        return switch (which) {
            case BUTTON_POSITIVE -> positiveButton;
            case BUTTON_NEGATIVE -> negativeButton;
            case BUTTON_NEUTRAL -> neutralButton;
            default -> null;
        };
    }

    @Override public void show() {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Window window = getWindow();
        if (window == null) return;
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        if(fullScreen)configureFullScreenWindow(window);
        window.setWindowAnimations(0);
        boolean opening=!isShowing();
        super.show();
        if(opening) SlintMotion.enter(this,animatedRoot,fullScreen,fullScreen && title!=null);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        window.setLayout(fullScreen ? MATCH : Math.min(activity.getResources().getDisplayMetrics().widthPixels, dp(560)),
            fullScreen ? MATCH : WRAP);
        if(!fullScreen)window.setNavigationBarColor(surface);
        else if(insetHost!=null)insetHost.requestApplyInsets();
        View decor = window.getDecorView();
        int flags = decor.getSystemUiVisibility();
        int lightBars = View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
        decor.setSystemUiVisibility(dark ? flags & ~lightBars : flags | lightBars);
    }

    private int dp(float value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int fill, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        return drawable;
    }

    private GradientDrawable sheetBackground() {
        GradientDrawable drawable = new GradientDrawable();
        float radius = dp(28);
        drawable.setColor(surface);
        drawable.setCornerRadii(new float[]{radius, radius, radius, radius, 0, 0, 0, 0});
        return drawable;
    }

    /** Familiar builder API. Saving forms may replace their button click listener after show(). */
    static final class Builder {
        private final Activity activity;
        private final boolean dark;
        private CharSequence title;
        private CharSequence message;
        private CharSequence[] items;
        private int checkedItem = -1;
        private boolean singleChoice;
        private DialogInterface.OnClickListener itemListener;
        private View content;
        private CharSequence filterHint;
        private CharSequence[] groups;
        private int[] itemGroups;
        private int selectedGroup;
        private Action positive;
        private Action negative;
        private Action neutral;
        private boolean cancellable = true;
        private boolean fullScreen;
        private boolean scrollContent = true;
        private DialogInterface.OnCancelListener cancelListener;
        private DialogInterface.OnDismissListener dismissListener;

        Builder(Activity activity) {
            this(activity, activity instanceof NativeMapActivity map ? map.night()
                : activity.getSharedPreferences("vulkan-map", 0).getBoolean("dark", false));
        }

        Builder(Activity activity, boolean dark) {
            this.activity = activity;
            this.dark = dark;
        }

        Builder setFilterable(CharSequence hint) { filterHint = hint; return this; }
        Builder setItemGroups(CharSequence[] names,int[] rowGroups,int selected) {
            groups = names.clone();
            itemGroups = rowGroups.clone();
            selectedGroup = Math.max(0,Math.min(selected,names.length-1));
            return this;
        }
        Builder setTitle(CharSequence value) { title = value; return this; }
        Builder setMessage(CharSequence value) { message = value; return this; }
        Builder setView(View value) { content = value; return this; }
        Builder setFullScreen(boolean value) { fullScreen = value; return this; }
        Builder setScrollContent(boolean value) { scrollContent = value; return this; }
        Builder setItems(CharSequence[] rows, DialogInterface.OnClickListener handler) {
            items = rows.clone();
            singleChoice = false;
            checkedItem = -1;
            itemListener = handler;
            return this;
        }
        Builder setSingleChoiceItems(CharSequence[] rows, int checked, DialogInterface.OnClickListener handler) {
            items = rows.clone();
            singleChoice = true;
            checkedItem = checked;
            itemListener = handler;
            return this;
        }
        Builder setPositiveButton(CharSequence label, DialogInterface.OnClickListener listener) {
            positive = new Action(label, listener);
            return this;
        }
        Builder setNegativeButton(CharSequence label, DialogInterface.OnClickListener listener) {
            negative = new Action(label, listener);
            return this;
        }
        Builder setNeutralButton(CharSequence label, DialogInterface.OnClickListener listener) {
            neutral = new Action(label, listener);
            return this;
        }
        Builder setCancelable(boolean value) { cancellable = value; return this; }
        Builder setOnCancelListener(DialogInterface.OnCancelListener listener) { cancelListener = listener; return this; }
        Builder setOnDismissListener(DialogInterface.OnDismissListener listener) { dismissListener = listener; return this; }
        SlintAlert create() { return new SlintAlert(this); }
        SlintAlert show() { SlintAlert dialog = create(); dialog.show(); return dialog; }
    }
}
