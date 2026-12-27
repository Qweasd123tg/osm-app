package app.sloi.map;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputFilter;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Full-screen offline settings. Only its inventory and progress change during a download. */
final class NativeOfflineScreen {
    private final Activity activity;
    private final NativeOffline offline;
    private final OfflineBasemapStore.Bounds visible;
    private final SlintAlert dialog;
    private final boolean dark;
    private final int ink, muted, accent, accentStrong, container, high, surface, line, danger, primaryText;
    private final TextView areaStatus, coverage, cityTitle, cityStatus, placeStatus, streetStatus, routeStatus, transitStatus, transitTitle;
    private final EditText name;
    private final LinearLayout areaList;
    private final Button areaDownload, automatic, cityDownload, cityImport, cityRemove, placeRetry, routeRetry,
        streetOpen, streetRetry, transitDownload, transitImport, transitRemove;
    private final ProgressBar areaProgress, cityProgress, transitProgress;
    private NativeOffline.ScreenState state;
    private final LinearLayout androidRoot;
    private final ScrollView androidScroll;
    private final FrameLayout page;
    private SlintScene scene;
    private SlintOfflineModel sceneModel;
    private boolean editingName, imeSeen;
    private int previewCounter=100;
    private final java.util.Map<String,Integer> areaActions=new java.util.HashMap<>();

    private List<NativeOffline.Area> listed;
    private final List<Button> areaRefreshButtons = new ArrayList<>(), areaRemoveButtons = new ArrayList<>();
    private Button armed;
    private String armedLabel;
    private boolean armedArea;
    private boolean adding;

    NativeOfflineScreen(Activity activity, NativeOffline offline, OfflineBasemapStore.Bounds visible, Runnable back) {
        this.activity = activity;
        this.offline = offline;
        this.visible = visible;
        dark = activity instanceof NativeMapActivity map && map.night();
        ink = dark ? 0xffe7e9ed : 0xff1e2430;
        muted = dark ? 0xffa6adb9 : 0xff606a7b;
        accent = dark ? 0xff9abbf5 : 0xff305fbc;
        accentStrong = dark ? 0xffbdd2f8 : 0xff224f9e;
        container = dark ? 0xff2a2f38 : 0xfff0f3f8;
        high = dark ? 0xff343a45 : 0xffe7ebf2;
        surface = dark ? 0xff1e2127 : Color.WHITE;
        line = dark ? 0xff373e49 : 0xffdde2eb;
        danger = dark ? 0xffffb4aa : 0xffa4372d;
        primaryText = dark ? 0xff142d54 : Color.WHITE;
        LinearLayout root = column();
        androidRoot=root;
        root.setFocusableInTouchMode(true);
        root.setPadding(dp(2), 0, dp(2), 0);
        LinearLayout header = row();
        TextView backButton = glyph("BACK", "Назад", ink);
        backButton.setOnClickListener(v -> back());
        header.addView(backButton, dp(42), dp(48));
        TextView title = text("Офлайн-карты", 21, ink, true);
        title.setPadding(dp(11), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, -1, 1));
        root.addView(header, -1, dp(56));
        View divider = new View(activity);
        divider.setBackgroundColor(line);
        root.addView(divider, -1, Math.max(1, dp(1)));
        ScrollView scroll = new ScrollView(activity);
        androidScroll=scroll;
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = column();
        body.setPadding(0, dp(12), 0, dp(20));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        section(body, "Карта");
        LinearLayout areaCard = card(body);
        areaStatus = text("Проверяю сохранённую карту…", 15, ink, false);
        append(areaCard, areaStatus, 0);
        coverage = text("", 13, muted, false);
        append(areaCard, coverage, 3);
        name = SlintRender.edit(activity);
        name.setTextSize(16);
        name.setPadding(dp(14), dp(12), dp(14), dp(12));
        name.setBackground(round(surface, 16));
        name.setSingleLine(true);
        name.setHint("Название области");
        name.setHintTextColor(muted);
        name.setTextColor(ink);
        name.setFilters(new InputFilter[]{new InputFilter.LengthFilter(52)});
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        name.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            InputMethodManager keyboard = activity.getSystemService(InputMethodManager.class);
            if (keyboard != null) keyboard.hideSoftInputFromWindow(name.getWindowToken(), 0);
            root.requestFocus();
            return true;
        });
        append(areaCard, name, 8);
        areaDownload = button("Скачать область на экране", true, false, () -> {
            if (state == null) return;
            if (state.mapWorking()) offline.cancel(false);
            else { adding = true; offline.downloadArea(name.getText().toString(), visible); }
        });
        LinearLayout.LayoutParams areaAction = new LinearLayout.LayoutParams(dp(235), dp(44));
        areaAction.topMargin = dp(10);
        areaCard.addView(areaDownload, areaAction);
        areaProgress = progress("Загрузка карты");
        appendProgress(areaCard, areaProgress, 4);
        automatic = button("Автоматический выбор карты", false, false, offline::automaticSource);
        append(areaCard, automatic, 6);
        areaList = column();
        append(body, areaList, 6);

        section(body, "Пакет города");
        LinearLayout cityCard = card(body);
        cityTitle = text("Проверяю доступные пакеты…", 16, ink, true);
        append(cityCard, cityTitle, 0);
        cityStatus = text("", 13, muted, false);
        append(cityCard, cityStatus, 4);
        LinearLayout cityActions = column();
        cityDownload = button("Скачать", true, false, () -> {
            if (state == null) return;
            if (state.mapWorking()) offline.cancel(false); else offline.downloadCity();
        });
        cityImport = button("Из файла", false, false, () -> offline.openDocument(false));
        cityRemove = button("Удалить", false, true, null);
        cityRemove.setOnClickListener(v -> arm(cityRemove, cityRemove.getText().toString(), () -> offline.removeCity(installed(state.city()))));
        actions(cityActions, cityDownload, cityImport, cityRemove);
        append(cityCard, cityActions, 10);
        cityProgress = progress("Загрузка пакета города");
        appendProgress(cityCard, cityProgress, 6);
        placeStatus = note(body);
        placeRetry = secondary(body, "Повторить подготовку поиска", offline::prepareCity);
        streetStatus = note(body);
        routeStatus = note(body);
        routeRetry = secondary(body, "Повторить подготовку маршрутов", offline::prepareCity);
        streetOpen = secondary(body, "Показать город", offline::openCity);
        streetRetry = secondary(body, "Повторить подготовку улиц", offline::prepareCity);

        section(body, "Общественный транспорт");
        LinearLayout transitCard = card(body);
        transitTitle=text("Наземный транспорт Петербурга",16,ink,true);
        append(transitCard, transitTitle, 0);
        transitStatus = text("Проверяю пакет…", 13, muted, false);
        append(transitCard, transitStatus, 4);
        transitProgress = progress("Подготовка транспорта");
        appendProgress(transitCard, transitProgress, 6);
        LinearLayout transitActions = column();
        transitDownload = button("Скачать", true, false, () -> {
            if (state == null) return;
            if (state.transitWorking()) offline.cancel(true); else offline.downloadTransit();
        });
        transitImport = button("Из файла", false, false, () -> offline.openDocument(true));
        transitRemove = button("Удалить", false, true, null);
        transitRemove.setOnClickListener(v -> arm(transitRemove, "Удалить", offline::removeTransit));
        actions(transitActions, transitDownload, transitImport, transitRemove);
        append(transitCard, transitActions, 10);

        page=new FrameLayout(activity);
        page.addView(root,new FrameLayout.LayoutParams(-1,-1));
        scene=SlintScene.create(activity,SlintScene.OFFLINE,id->{
            if(sceneModel!=null)sceneModel.dispatch(id);
            syncScene();
        },this::fallback);
        if(scene!=null){
            page.addView(scene,new FrameLayout.LayoutParams(-1,-1));
            root.setVisibility(View.GONE);
        }
        name.setOnFocusChangeListener((v,focused)->{
            if(!focused&&editingName)finishName();
        });
        page.getViewTreeObserver().addOnGlobalLayoutListener(()->{
            if(!editingName||scene==null)return;
            boolean keyboard=keyboardVisible();
            if(keyboard)imeSeen=true;
            else if(imeSeen) {
                root.requestFocus();
                finishName();
            }
        });
        dialog = new SlintAlert.Builder(activity, dark).setFullScreen(true).setView(page).setScrollContent(false)
            .setOnCancelListener(d -> {
                if (!activity.isFinishing() && !activity.isDestroyed()) back.run();
            }).setOnDismissListener(d -> { disarm(); offline.dismissMenu(this); }).create();
    }

    private void back() { dialog.cancel(); }
    void show() { dialog.show(); }
    void dismiss() { dialog.dismiss(); }
    OfflineBasemapStore.Bounds visible() { return visible; }

    void render(NativeOffline.ScreenState next) {
        boolean addingDone = adding && state != null && state.mapWorking() && !next.mapWorking();
        if (addingDone) {
            if (next.areas().size() > state.areas().size() || "Готово".equals(next.status())) name.setText("");
            adding = false;
        }
        state = next;
        boolean areaBusy = next.mapWorking() && next.section() == NativeOffline.Section.AREA;
        long totalBytes = 0;
        for (NativeOffline.Area area : next.areas()) totalBytes += area.size();
        set(areaStatus, areaBusy ? next.status() : !next.mapReady() ? "Проверяю сохранённую карту…"
            : next.section() == NativeOffline.Section.AREA && error(next.status()) ? next.status()
            : next.areas().isEmpty() ? "Область на экране" : "На устройстве · " + NativeOffline.size(totalBytes));
        showText(coverage, next.coverage());
        show(name, next.online() || name.length() != 0 || areaBusy);
        name.setEnabled(!next.mapWorking());
        control(areaDownload, areaBusy && !next.mapDeleting() ? "Отмена" : !next.online() ? "Для загрузки нужна сеть" : "Скачать область на экране",
            areaBusy && !next.mapDeleting() || next.mapReady() && !next.mapWorking() && next.online(), true);
        updateProgress(areaProgress, areaBusy && !next.mapDeleting(), next.mapDone(), next.mapTotal());
        show(automatic, next.manualSource());
        if (listed != next.areas()) populateAreas(next.areas());
        for (Button refresh : areaRefreshButtons) enable(refresh, next.online() && !next.mapWorking());
        for (Button remove : areaRemoveButtons) enable(remove, !next.mapWorking());

        JSONObject city = next.city(), indexes = next.indexes();
        boolean cityBusy = next.mapWorking() && next.section() == NativeOffline.Section.CITY;
        boolean indexBusy = next.mapWorking() && next.section() == NativeOffline.Section.INDEX;
        boolean installed = installed(city);
        long resume = city == null ? 0 : city.optLong("resumeBytes");
        set(cityTitle, city == null ? next.mapWorking() ? "Проверяю доступные пакеты…" : "Пакеты недоступны" : city.optString("name", "Санкт-Петербург"));
        boolean cityError = next.section() == NativeOffline.Section.CITY && error(next.status()) && !cityBusy;
        String cityInfo = city == null ? (next.mapWorking() ? "" : "Проверьте соединение и откройте меню снова") : cityDetails(city, indexes);
        if (cityError) cityInfo = next.status() + (cityInfo.isEmpty() ? "" : "\n" + cityInfo);
        showText(cityStatus, cityBusy ? next.status() : cityInfo);
        control(cityDownload, cityBusy && !next.mapDeleting() ? "Отмена" : resume > 0 ? "Продолжить" : cityError ? "Повторить" : installed ? "Обновить" : "Скачать",
            cityBusy && !next.mapDeleting() || city != null && !next.mapWorking() && next.online(), city != null || cityBusy);
        control(cityImport, "Из файла", city != null && !next.mapWorking(), city != null);
        control(cityRemove, installed ? "Удалить" : "Сбросить", !next.mapWorking(), !cityBusy && (installed || resume > 0));
        updateProgress(cityProgress, cityBusy && !next.mapDeleting(), next.mapDone(), next.mapTotal());

        if (indexes == null) {
            showText(placeStatus, indexBusy ? next.status() : "");
            showText(streetStatus, ""); showText(routeStatus, "");
            show(placeRetry, false); show(streetOpen, false); show(streetRetry, false); show(routeRetry, false);
        } else {
            long rows = indexes.optLong("rows");
            String phase = indexes.optString("phase");
            showText(placeStatus, "indexing".equals(phase) ? indexing("Готовлю поиск на устройстве", indexes, "current", "total")
                : "error".equals(phase) ? "Поиск на устройстве: " + indexes.optString("error", "не удалось подготовить данные")
                : rows > 0 ? "Поиск · " + count(rows, "объект", "объекта", "объектов")
                : "Адреса и места будут доступны после установки данных города.");
            show(placeRetry, "error".equals(phase));
            String streetPhase = indexes.optString("streetPhase"), routePhase = indexes.optString("routePhase");
            JSONObject streets = indexes.optJSONObject("streetMap"), routes = indexes.optJSONObject("routeGraph");
            showText(streetStatus, "indexing".equals(streetPhase) ? indexing("Готовлю улицы", indexes, "streetCurrent", "streetTotal")
                : "error".equals(streetPhase) ? "Улицы · " + indexes.optString("streetError", "Не удалось подготовить карту")
                : streets == null ? "" : "Улицы без сети · " + NativeOffline.size(streets.optLong("bytes")));
            showText(routeStatus, "indexing".equals(routePhase) ? indexing("Готовлю маршруты", indexes, "routeCurrent", "routeTotal")
                : "error".equals(routePhase) ? "Маршруты · " + indexes.optString("routeError", "Не удалось подготовить данные")
                : routes == null ? "" : "Пешком и на велосипеде без сети · " + NativeOffline.size(routes.optLong("bytes")));
            show(streetOpen, streets != null); show(streetRetry, "error".equals(streetPhase)); show(routeRetry, "error".equals(routePhase));
        }
        enable(placeRetry, !next.mapWorking()); enable(streetRetry, !next.mapWorking()); enable(routeRetry, !next.mapWorking());
        // An interrupted index build can be resumed without reinstalling the city package.
        if (indexBusy && !cityBusy) {
            control(cityDownload, "Отмена", true, true);
        } else if (installed && indexes != null && !next.mapWorking() && ("Отменено".equals(next.status()) || error(next.status()))) {
            if (indexes.optJSONObject("streetMap") == null) show(streetRetry, true);
            if (indexes.optJSONObject("routeGraph") == null) show(routeRetry, true);
        }

        JSONObject transit = next.transit();
        boolean transportBusy = next.transitReady() && next.transitWorking() && !next.transitDeleting();
        String info = transit == null ? "Автобусы, троллейбусы и трамваи · около 34 МБ"
            : count(transit.optLong("routes"), "маршрут", "маршрута", "маршрутов") + " · " + NativeOffline.size(transit.optLong("bytes"))
                + dateSuffix(transit.optLong("savedAt"));
        set(transitStatus, next.transitWorking() ? next.transitStatus() : error(next.transitStatus()) ? info + "\n" + next.transitStatus() : info);
        control(transitDownload, transportBusy ? "Отмена" : transit != null ? "Обновить" : "Скачать", transportBusy || !next.transitWorking() && next.online(), true);
        control(transitImport, "Из файла", !next.transitWorking(), !next.transitWorking());
        control(transitRemove, "Удалить", !next.transitWorking(), !next.transitWorking() && transit != null);
        updateProgress(transitProgress, transportBusy, next.transitDone(), next.transitTotal());
        syncScene();
    }

    private boolean keyboardVisible(){
        if(android.os.Build.VERSION.SDK_INT>=30&&page.getRootWindowInsets()!=null)
            return page.getRootWindowInsets().isVisible(android.view.WindowInsets.Type.ime());
        android.graphics.Rect visible=new android.graphics.Rect();
        page.getWindowVisibleDisplayFrame(visible);
        return activity.getResources().getDisplayMetrics().heightPixels-visible.bottom>dp(120);
    }
    private void fallback(){
        if(scene!=null)page.removeView(scene);
        scene=null;editingName=false;imeSeen=false;
        androidRoot.setVisibility(View.VISIBLE);
    }
    private void editName(){
        if(scene==null||!name.isEnabled())return;
        editingName=true;imeSeen=false;
        scene.setVisibility(View.GONE);
        androidRoot.setVisibility(View.VISIBLE);
        androidScroll.scrollTo(0,0);
        name.requestFocus();
        name.setSelection(name.length());
        name.post(()->{
            if(!editingName||!name.hasFocus())return;
            InputMethodManager keyboard=activity.getSystemService(InputMethodManager.class);
            if(keyboard!=null)keyboard.showSoftInput(name,InputMethodManager.SHOW_IMPLICIT);
        });
    }
    private void finishName(){
        if(!editingName)return;
        editingName=false;imeSeen=false;
        if(scene==null)return;
        InputMethodManager keyboard=activity.getSystemService(InputMethodManager.class);
        if(keyboard!=null)keyboard.hideSoftInputFromWindow(name.getWindowToken(),0);
        name.clearFocus();
        syncScene();
        androidRoot.setVisibility(View.GONE);
        scene.setVisibility(View.VISIBLE);
        page.requestFocus();
    }
    private void syncScene(){
        if(scene==null||state==null)return;
        SlintOfflineModel model=new SlintOfflineModel();
        model.on(1,this::back);
        model.group("Карта",true);
        model.label(areaStatus,false);model.label(coverage,false);
        model.input(name,2,this::editName);
        model.buttons(model.button(areaDownload,3,1));
        model.progress(areaProgress);
        model.buttons(model.button(automatic,4,0));
        if(!state.areas().isEmpty()){
            model.group("",false);
            for(int i=0;i<state.areas().size();i++){
                NativeOffline.Area area=state.areas().get(i);
                int base=areaActions.computeIfAbsent(area.id(),key->{int value=previewCounter;previewCounter+=3;return value;});
                model.area(area.name(),NativeOffline.size(area.size()),base,()->offline.openArea(area),
                    model.button(areaRefreshButtons.get(i),base+1,3),
                    model.button(areaRemoveButtons.get(i),base+2,4));
            }
        }
        model.group("Пакет города",true);
        model.label(cityTitle,true);model.label(cityStatus,false);
        model.buttons(model.button(cityDownload,5,1),model.button(cityImport,6,0),model.button(cityRemove,7,2));
        model.progress(cityProgress);
        model.group("",false);
        model.label(placeStatus,false);model.buttons(model.button(placeRetry,8,0));
        model.label(streetStatus,false);model.label(routeStatus,false);
        model.buttons(model.button(routeRetry,9,0));
        model.buttons(model.button(streetOpen,10,0));
        model.buttons(model.button(streetRetry,11,0));
        model.group("Общественный транспорт",true);
        model.label(transitTitle,true);
        model.label(transitStatus,false);
        model.progress(transitProgress);
        model.buttons(model.button(transitDownload,12,1),model.button(transitImport,13,0),model.button(transitRemove,14,2));
        sceneModel=model;
        scene.update(model.json(),dark);
    }

    private void populateAreas(List<NativeOffline.Area> areas) {
        disarm();
        listed = areas;
        areaList.removeAllViews(); areaRefreshButtons.clear(); areaRemoveButtons.clear();
        for (NativeOffline.Area area : areas) {
            LinearLayout item = row();
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(0, dp(5), 0, dp(5));
            LinearLayout open = row();
            open.setGravity(Gravity.CENTER_VERTICAL);
            TextView icon = glyph("MAP", "На карте · " + area.name(), accentStrong);
            open.addView(icon, dp(42), dp(48));
            LinearLayout copy = column();
            append(copy, text(area.name(), 15, ink, false), 0);
            append(copy, text(NativeOffline.size(area.size()), 12, muted, false), 2);
            open.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
            open.setOnClickListener(v -> offline.openArea(area));
            icon.setOnClickListener(v -> offline.openArea(area));
            item.addView(open, new LinearLayout.LayoutParams(0, -2, 1));
            Button refresh = button("", false, false, () -> offline.updateArea(area));
            refresh.setContentDescription("Обновить · " + area.name());
            SlintRender.icon(refresh, "REFRESH", muted, dp(20));
            refresh.setPadding(dp(12), 0, dp(12), 0);
            refresh.setBackground(transparentAction());
            item.addView(refresh, dp(44), dp(44));
            Button remove = button("", false, true, null);
            remove.setContentDescription("Удалить · " + area.name());
            remove.setBackground(transparentAction());
            trash(remove);
            remove.setOnClickListener(v -> arm(remove, "", () -> offline.removeArea(area)));
            item.addView(remove, dp(44), dp(44));
            areaRefreshButtons.add(refresh); areaRemoveButtons.add(remove);
            append(areaList, item, 0);
            View divider = new View(activity); divider.setBackgroundColor(line);
            areaList.addView(divider, -1, Math.max(1, dp(1)));
        }
    }

    private String cityDetails(JSONObject city, JSONObject indexes) {
        long resume = city.optLong("resumeBytes"), bytes = city.optLong("downloadBytes");
        String attribution = city.isNull("source") || city.isNull("license") ? "" : city.optBoolean("imported") ? " · OSM / ODbL" : " · BBBike / ODbL";
        String detail = "";
        if (installed(city)) {
            long total = city.optLong("installedBytes");
            if (indexes != null) {
                total += indexBytes(city, indexes.optJSONObject("streetMap"));
                total += indexBytes(city, indexes.optJSONObject("routeGraph"));
                JSONArray packs = indexes.optJSONArray("packs");
                if (packs != null) for (int i = 0; i < packs.length(); i++) total += indexBytes(city, packs.optJSONObject(i));
            }
            detail = "На устройстве · " + NativeOffline.size(total) + dateSuffix(city.optString("updatedAt")) + attribution;
        }
        if (resume > 0) return (detail.isEmpty() ? "" : detail + "\n") + "Загружено " + NativeOffline.size(resume) + " из " + NativeOffline.size(bytes);
        if (!detail.isEmpty()) return detail;
        return "Скачать ≈ " + NativeOffline.size(bytes) + (city.optLong("expectedInstalledBytes") > 0
            ? " · на диске ≈ " + NativeOffline.size(city.optLong("expectedInstalledBytes")) : "") + attribution;
    }

    private static long indexBytes(JSONObject city, JSONObject index) {
        return index != null && city.optString("id").equals(index.optString("id")) ? index.optLong("bytes") : 0;
    }
    private static boolean installed(JSONObject city) { return city != null && "installed".equals(city.optString("status")); }
    private static boolean error(String status) { return !"Готово".equals(status) && !"Отменено".equals(status); }
    private static String indexing(String text, JSONObject state, String current, String total) {
        return text + (state.optLong(total) > 0 ? " · " + Math.min(100, (int)(100d * state.optLong(current) / state.optLong(total))) + "%" : "…");
    }
    private static String count(long value, String one, String few, String many) {
        long mod = value % 10, two = value % 100;
        return String.format(Locale.forLanguageTag("ru"), "%,d", value) + " " + (two >= 11 && two <= 14 ? many : mod == 1 ? one : mod >= 2 && mod <= 4 ? few : many);
    }
    private static String dateSuffix(long time) {
        return time > 0 ? " · " + DateFormat.getDateInstance(DateFormat.SHORT, Locale.forLanguageTag("ru")).format(new Date(time)) : "";
    }
    private static String dateSuffix(String stamp) {
        try { return dateSuffix(Instant.parse(stamp).toEpochMilli()); }
        catch (RuntimeException invalid) {
            try { return dateSuffix(ZonedDateTime.parse(stamp, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()); }
            catch (RuntimeException ignored) { return ""; }
        }
    }

    private void arm(Button button, String label, Runnable confirm) {
        if (armed == button) { disarm(); confirm.run(); return; }
        disarm();
        armed = button; armedLabel = label;
        armedArea = label.isEmpty();
        if (armedArea) {
            button.setCompoundDrawables(null, null, null, null);
            button.setPadding(dp(8), 0, dp(8), 0);
            button.getLayoutParams().width = dp(84);
            button.requestLayout();
            button.setBackground(round(high, 16));
            set(button, "Удалить?");
        } else set(button, label + "?");
        button.postDelayed(() -> { if (armed == button) { disarm();syncScene(); } }, 4200);
    }
    private void disarm() {
        if (armed == null) return;
        set(armed, armedLabel);
        if (armedArea) {
            trash(armed);
            armed.getLayoutParams().width = dp(44);
            armed.requestLayout();
            armed.setBackground(transparentAction());
        }
        armedArea = false; armed = null; armedLabel = null;
    }
    private void updateProgress(ProgressBar bar, boolean active, long done, long total) {
        int visibility = active ? View.VISIBLE : View.GONE;
        if (bar.getVisibility() != visibility) bar.setVisibility(visibility);
        if (!active) return;
        bar.setIndeterminate(total <= 0);
        if (total > 0) bar.setProgress((int)Math.max(0, Math.min(1000, 1000d * done / total)));
    }
    private ProgressBar progress(String description) {
        ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setMinimumHeight(dp(4));
        bar.setProgressTintList(ColorStateList.valueOf(accent));
        bar.setIndeterminateTintList(ColorStateList.valueOf(accent));
        bar.setContentDescription(description);
        return bar;
    }
    private void control(Button button, String label, boolean enabled, boolean visible) {
        if (armed != button) set(button, label);
        else if (!visible || !enabled || !label.equals(armedLabel)) { disarm(); set(button, label); }
        show(button, visible); enable(button, enabled);
    }
    private void enable(View view, boolean enabled) { view.setEnabled(enabled); view.setAlpha(enabled ? 1 : .48f); }
    private void show(View view, boolean visible) { view.setVisibility(visible ? View.VISIBLE : View.GONE); }
    private void showText(TextView view, String value) { set(view, value); show(view, !value.isEmpty()); }
    private static void set(TextView view, String value) { if (!value.contentEquals(view.getText())) view.setText(value); }
    private int dp(float value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }
    private GradientDrawable round(int color, int radius) {
        GradientDrawable fill = new GradientDrawable(); fill.setColor(color); fill.setCornerRadius(dp(radius)); return fill;
    }
    private LinearLayout column() { LinearLayout result = new LinearLayout(activity); result.setOrientation(LinearLayout.VERTICAL); return result; }
    private LinearLayout row() { LinearLayout result = new LinearLayout(activity); result.setOrientation(LinearLayout.HORIZONTAL); result.setGravity(Gravity.CENTER_VERTICAL); return result; }
    private TextView text(String value, int size, int color, boolean strong) {
        TextView view = SlintRender.text(activity); view.setText(value); view.setTextSize(size); view.setTextColor(color);
        view.setGravity(Gravity.CENTER_VERTICAL | Gravity.START); view.setIncludeFontPadding(false);
        if (strong) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }
    private TextView glyph(String name, String description, int color) {
        TextView view = text("", 16, color, false); view.setGravity(Gravity.CENTER);
        SlintRender.icon(view, name, color, dp(22)); view.setContentDescription(description); return view;
    }
    private void section(LinearLayout body, String title) {
        TextView label = text(title, 13, accentStrong, true); label.setPadding(dp(4), 0, 0, 0);
        append(body, label, body.getChildCount() == 0 ? 0 : 23);
    }
    private LinearLayout card(LinearLayout body) {
        LinearLayout card = column(); card.setBackground(round(container, 20)); card.setPadding(dp(14), dp(14), dp(14), dp(14));
        append(body, card, 8); return card;
    }
    private TextView note(LinearLayout body) {
        TextView note = text("", 13, muted, false); note.setPadding(dp(6), 0, dp(6), 0);
        append(body, note, 8); return note;
    }
    private Button secondary(LinearLayout body, String title, Runnable callback) {
        Button button = button(title, false, false, callback); append(body, button, 6); return button;
    }
    private Button button(String title, boolean primary, boolean destructive, Runnable callback) {
        Button button = SlintRender.button(activity);
        button.setText(title); button.setTextSize(13); button.setGravity(Gravity.CENTER); button.setSingleLine(true);
        button.setPadding(dp(14), dp(4), dp(14), dp(4));
        button.setTextColor(primary ? primaryText : destructive ? danger : ink);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(dark ? 0x33ffffff : 0x22303447),
            round(primary ? accent : destructive ? high : surface, 16), null));
        if (callback != null) button.setOnClickListener(v -> { disarm(); callback.run(); });
        return button;
    }
    private void actions(LinearLayout container, Button primary, Button choose, Button remove) {
        LinearLayout row = row();
        boolean narrow = activity.getResources().getConfiguration().screenWidthDp <= 379;
        if (narrow) container.addView(primary, -1, dp(44));
        else row.addView(primary, -2, dp(44));
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(narrow ? 0 : -2, dp(44), narrow ? 1 : 0);
        if (!narrow) chooseParams.leftMargin = dp(8);
        row.addView(choose, chooseParams);
        LinearLayout.LayoutParams removeParams = new LinearLayout.LayoutParams(narrow ? 0 : -2, dp(44), narrow ? 1 : 0);
        removeParams.leftMargin = dp(8);
        row.addView(remove, removeParams);
        if (narrow) {
            LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(-1, -2);
            second.topMargin = dp(8); container.addView(row, second);
        } else container.addView(row, -1, -2);
    }
    private void appendProgress(LinearLayout parent, ProgressBar bar, int height) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, dp(height));
        layout.topMargin = dp(8); parent.addView(bar, layout);
    }
    private RippleDrawable transparentAction() {
        return new RippleDrawable(ColorStateList.valueOf(high), null, round(Color.WHITE, 16));
    }
    private void trash(Button button) {
        // The old area list uses a 20 dp trash outline. This icon-only action
        // uses a drawable until the shared Slint icon set includes that glyph.
        Drawable icon = new Drawable() {
            final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override public void draw(Canvas canvas) {
                Rect b = getBounds(); canvas.save(); canvas.translate(b.left, b.top);
                canvas.scale(b.width() / 24f, b.height() / 24f);
                paint.setColor(muted); paint.setStrokeWidth(1.7f); paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
                canvas.drawLine(3, 6, 21, 6, paint);
                canvas.drawLine(9, 3, 15, 3, paint);
                canvas.drawLine(9, 3, 9, 6, paint); canvas.drawLine(15, 3, 15, 6, paint);
                canvas.drawRoundRect(5, 6, 19, 21, 2, 2, paint);
                canvas.drawLine(10, 10, 10, 17, paint); canvas.drawLine(14, 10, 14, 17, paint);
                canvas.restore();
            }
            @Override public void setAlpha(int value) { paint.setAlpha(value); }
            @Override public void setColorFilter(ColorFilter value) { paint.setColorFilter(value); }
            @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
        };
        icon.setBounds(0, 0, dp(20), dp(20));
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setCompoundDrawables(icon, null, null, null);
    }
    private void append(LinearLayout parent, View view, int top) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2); layout.topMargin = dp(top);
        parent.addView(view, layout);
    }
}
