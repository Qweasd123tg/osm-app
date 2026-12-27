package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;

/** Model and action IDs for the complete Slint settings/layers window. */
final class SlintSheetModel {
    private final List<IntConsumer> actions = new ArrayList<>();
    private final BitSet navigationActions = new BitSet();
    private final List<Row> rows = new ArrayList<>();
    private final String title;
    private final boolean page, layers;
    private final int backAction;
    private String headerTitle = "";
    private int headerAction;
    private int scrollStart;

    SlintSheetModel(String title, boolean page, boolean layers, Runnable close) {
        this.title = title;
        this.page = page;
        this.layers = layers;
        backAction = navigation(close);
    }

    static String transportFilterCaption(boolean[] types,java.util.Set<String> numbers) {
        if (!numbers.isEmpty()) return "Маршрутов в фильтре · "+numbers.size();
        List<String> labels=new java.util.ArrayList<>();
        String[] names={"Автобусы","Трамваи","Троллейбусы"};
        for(int i=0;i<Math.min(types.length,names.length);i++) if(types[i]) labels.add(names[i]);
        return labels.isEmpty() || labels.size()==names.length ? "" : String.join(" · ",labels);
    }

    void section(String title) {
        Row row = row(0, title);
        row.first = rows.size() == 1;
    }

    void link(String title, String glyph, boolean first, boolean last, Runnable callback) {
        Row row = row(1, title);
        row.glyph = glyph;
        row.first = first;
        row.last = last;
        row.action = navigation(callback);
    }

    void item(String title, String detail, String icon, Boolean checked, Runnable callback,
              java.util.function.Consumer<Boolean> changed) {
        item(title,detail,icon,0,checked,callback,changed);
    }

    void item(String title, String detail, String icon, int tint, Boolean checked, Runnable callback,
              java.util.function.Consumer<Boolean> changed) {
        Row row = row(2, title);
        row.detail = detail;
        row.glyph = icon;
        row.tint = tint;
        if (callback != null) row.action = navigation(callback);
        if (checked != null) toggle(row, checked, changed);
    }

    java.util.function.Consumer<Boolean> setting(String title, boolean checked, java.util.function.Consumer<Boolean> changed) {
        Row row=row(3, title);
        toggle(row, checked, changed);
        return next->row.value=next?1:0;
    }

    private void toggle(Row row, boolean checked, java.util.function.Consumer<Boolean> changed) {
        row.value = checked ? 1 : 0;
        row.alternate = action(value -> {
            if (row.value == value) return;
            row.value = value == 1 ? 1 : 0;
            changed.accept(row.value == 1);
        });
    }

    void segment(String[] values, int selected, IntConsumer changed) {
        Row row = row(4, "");
        row.options = values.clone();
        row.value = selected;
        row.action = action(value -> {
            if (value < 0 || value >= values.length || value == row.value) return;
            row.value = value;
            changed.accept(value);
        });
    }

    void choices(String[] values, int selected, IntConsumer changed) {
        for (int i = 0; i < values.length; i++) {
            int index = i;
            Row row = row(9, values[i]);
            row.first = i == 0;
            row.last = i == values.length - 1;
            row.value = i == selected ? 1 : 0;
            row.action = navigation(() -> changed.accept(index));
        }
    }

    java.util.function.Consumer<String> valueLink(String title, String value, boolean first, boolean last, Runnable callback) {
        Row row = row(10, title);
        row.detail = value;
        row.first = first;
        row.last = last;
        row.action = navigation(callback);
        return next->row.detail=next;
    }

    void action(String title,String icon,Runnable callback) {
        Row row=row(11,title);
        row.glyph=icon;
        row.action=action(value->callback.run());
    }

    java.util.function.Consumer<String> note(String title) {
        Row row = row(5, title);
        return next -> row.title = next;
    }

    void install(String title, String detail, Runnable callback) {
        Row row = row(6, title);
        row.detail = detail;
        row.action = navigation(callback);
    }

    void version(String title, Runnable callback) {
        Row row = row(7, title);
        row.action = navigation(callback);
    }

    void range(String title, int min, int max, int initial, IntConsumer changed) {
        range(title, min, max, initial, null, changed);
    }

    // Slider actions carry the bounded integer in the command's lower word.
    // The host formats just that value; no table of all formatted values is needed.
    IntConsumer range(String title, int min, int max, int initial,
                      IntFunction<String> format, IntConsumer changed) {
        Row row = row(8, title);
        row.minimum = min;
        row.maximum = max;
        row.value = Math.min(max, Math.max(min, initial));
        row.formattedRange = format != null;
        if (row.formattedRange) row.detail = Objects.toString(format.apply(row.value), "");
        IntConsumer select = value -> {
            int next = Math.min(row.maximum, Math.max(row.minimum, value));
            if (next == row.value) return;
            row.value = next;
            if (row.formattedRange) row.detail = Objects.toString(format.apply(next), "");
            changed.accept(next);
        };
        row.action = action(select);
        return select;
    }

    void header(String title, Runnable callback) {
        headerTitle = title;
        headerAction = navigation(callback);
    }

    void scrollStart(int offset) {scrollStart=Math.max(0,offset);}

    int headerButtonWidth() {
        return headerAction == 0 ? 48 : "Настройки".equals(headerTitle) ? 100 : 144;
    }

    // Navigation carries the current scroll offset in the lower word. This
    // is separate from the state payload of switches, segments and sliders.
    boolean opensPage(int packed) {
        return navigationActions.get(packed >>> 16);
    }

    void dispatch(int packed) {
        int id = packed >>> 16;
        if (id > 0 && id <= actions.size()) actions.get(id-1).accept(packed & 0xffff);
    }

    private Row row(int kind, String title) {
        Row row = new Row(kind, title);
        rows.add(row);
        return row;
    }

    private int navigation(Runnable callback) {
        int id = action(value -> callback.run());
        navigationActions.set(id);
        return id;
    }

    private int action(IntConsumer callback) {
        if (actions.size() >= 32766) throw new IllegalStateException("Too many sheet actions");
        actions.add(callback);
        return actions.size();
    }

    // Size the sheet to its contents within the map's visible height.
    // On a typical portrait screen the layer directory fits before scrolling.
    int heightDp(int widthDp, int availableDp, int navigationDp) {
        return heightDp(widthDp, availableDp, navigationDp, 1f);
    }

    int heightDp(int widthDp, int availableDp, int navigationDp, float fontScale) {
        int limit=Math.max(96,Math.min(layers?650:566,Math.round(availableDp*(layers?.84f:.82f)))-navigationDp);
        int contentWidth = Math.max(120, widthDp - 36);
        int height = layers?95:83;
        for (Row row : rows) {
            int titleWidth = contentWidth - switch (row.kind) {
                case 1 -> 90;
                case 2 -> row.alternate == 0 ? 82 : 118;
                case 3 -> 80;
                case 6 -> 142;
                case 9 -> 68;
                case 10 -> 68 + Math.min(contentWidth * 2 / 5, Math.round(row.detail.length() * 7 * fontScale));
                default -> 8;
            };
            int titleLines = lines(row.title, titleWidth, 16 * fontScale);
            int detailLines = lines(row.detail, titleWidth, 13 * fontScale);
            int titleHeight = Math.round(titleLines * 20 * fontScale);
            int copyHeight = titleHeight + (detailLines == 0 ? 0 : Math.round(detailLines * 16 * fontScale) + 3);
            height += switch (row.kind) {
                case 0 -> Math.round(20 * fontScale) + (row.first ? 6 : 20);
                case 1 -> Math.max(56, titleHeight + 20) + (row.first ? 0 : 3);
                case 2 -> Math.max(56, copyHeight + 16);
                case 3 -> Math.max(64, titleHeight + 20);
                case 4 -> Math.max(48, Math.round(38 * fontScale + 4));
                case 5 -> row.title.isEmpty()?0:20 + Math.round(lines(row.title, contentWidth - 8, 13 * fontScale) * 16 * fontScale);
                case 6 -> Math.max(72, copyHeight + 24);
                case 7 -> Math.max(56, titleHeight + 24);
                case 9, 10 -> Math.max(56, titleHeight + 16) + (row.first ? 0 : 3);
                case 11 -> Math.max(56,titleHeight + 16);
                default -> 56;
            };
        }
        return Math.min(limit, height);
    }

    private static int lines(String value, int width, float fontSize) {
        if (value.isEmpty()) return 0;
        int columns = Math.max(1, (int)(width / Math.max(1f, fontSize * .58f)));
        int total = 0;
        for (String line : value.split("\n", -1)) total += Math.max(1, (line.length() + columns - 1) / columns);
        return total;
    }

    String encode() {
        try {
            JSONObject model = new JSONObject();
            model.put("title", title).put("page", page).put("layers", layers).put("scroll",scrollStart);
            model.put("backAction", backAction).put("headerAction", headerAction).put("headerTitle",headerTitle);
            JSONArray entries = new JSONArray();
            for (Row row: rows) entries.put(row.json());
            model.put("rows",entries);
            return model.toString();
        } catch (JSONException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final class Row {
        final int kind;
        String title;
        String detail = "", glyph = "";
        int tint, action, alternate, value, minimum, maximum;
        boolean first, last, formattedRange;
        String[] options = new String[0];

        Row(int kind, String title) {
            this.kind = kind;
            this.title = title;
        }

        JSONObject json() throws JSONException {
            JSONObject json = new JSONObject();
            json.put("kind", kind).put("title",title).put("detail",detail).put("glyph",glyph).put("tint",tint)
                .put("action",action).put("alternate",alternate).put("value",value)
                .put("minimum",minimum).put("maximum",maximum).put("first",first).put("last",last);
            if (formattedRange) json.put("formattedRange", true);
            JSONArray labels = new JSONArray();
            for(String label : options) labels.put(label);
            return json.put("options", labels);
        }
    }
}
