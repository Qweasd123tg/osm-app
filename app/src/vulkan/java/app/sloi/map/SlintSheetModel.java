package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/** Model and action IDs for the complete Slint settings/layers window. */
final class SlintSheetModel {
    private final List<IntConsumer> actions = new ArrayList<>();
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
        backAction = action(value -> close.run());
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
        row.action = action(value -> callback.run());
    }

    void item(String title, String detail, String icon, Boolean checked, Runnable callback,
              java.util.function.Consumer<Boolean> changed) {
        Row row = row(2, title);
        row.detail = detail;
        row.glyph = icon;
        if (callback != null) row.action = action(value -> callback.run());
        if (checked != null) toggle(row, checked, changed);
    }

    void setting(String title, boolean checked, java.util.function.Consumer<Boolean> changed) {
        toggle(row(3, title), checked, changed);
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

    void note(String title) {
        row(5, title);
    }

    void install(String title, String detail, Runnable callback) {
        Row row = row(6, title);
        row.detail = detail;
        row.action = action(value -> callback.run());
    }

    void version(String title, Runnable callback) {
        Row row = row(7, title);
        row.action = action(value -> callback.run());
    }

    void range(String title, int min, int max, int initial, IntConsumer changed) {
        Row row = row(8, title);
        row.minimum = min;
        row.maximum = max;
        row.value = initial;
        row.action = action(value -> {
            int next = Math.min(row.maximum, Math.max(row.minimum, value));
            if (next == row.value) return;
            row.value = next;
            changed.accept(next);
        });
    }

    void header(String title, Runnable callback) {
        headerTitle = title;
        headerAction = action(value -> callback.run());
    }

    void scrollStart(int offset) {scrollStart=Math.max(0,offset);}

    int headerButtonWidth() {
        return headerAction == 0 ? 44 : "Настройки".equals(headerTitle) ? 92 : 124;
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

    private int action(IntConsumer callback) {
        if (actions.size() >= 32766) throw new IllegalStateException("Too many sheet actions");
        actions.add(callback);
        return actions.size();
    }

    // The layer sheet is a fixed-height panel in 0.7.26. Other bottom sheets
    // use the size of their initial contents up to the available viewport.
    int heightDp(int widthDp, int availableDp, int navigationDp) {
        int limit = Math.min(566, Math.round(availableDp * .82f));
        if (layers) return Math.max(96,limit-navigationDp);
        int height = 83;
        for (Row row : rows) {
            height += switch (row.kind) {
                case 0 -> row.first ? 24 : 43;
                case 1 -> row.first ? 56 : 59;
                case 2 -> row.detail.isEmpty() ? 53 : 62;
                case 3 -> 66;
                case 4 -> 52;
                case 5 -> 20 + 17 * Math.max(1,(int)Math.ceil(row.title.length()*7.0/Math.max(1,widthDp-40)));
                case 6 -> 70;
                case 7 -> 62;
                default -> 48;
            };
        }
        return Math.min(limit,height);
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
        final String title;
        String detail = "", glyph = "";
        int action, alternate, value, minimum, maximum;
        boolean first, last;
        String[] options = new String[0];

        Row(int kind, String title) {
            this.kind = kind;
            this.title = title;
        }

        JSONObject json() throws JSONException {
            JSONObject json = new JSONObject();
            json.put("kind", kind).put("title",title).put("detail",detail).put("glyph",glyph)
                .put("action",action).put("alternate",alternate).put("value",value)
                .put("minimum",minimum).put("maximum",maximum).put("first",first).put("last",last);
            JSONArray labels = new JSONArray();
            for(String label : options) labels.put(label);
            return json.put("options", labels);
        }
    }
}
