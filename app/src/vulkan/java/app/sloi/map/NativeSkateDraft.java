package app.sloi.map;

import java.util.ArrayDeque;
import java.util.Locale;

import static app.sloi.map.NativeOutdoorRoads.Selection;

/** UI-thread selection history. Only completed snaps become undo steps. */
final class NativeSkateDraft {
    private static final int MAX_UNDO = 24;
    private record Step(Selection selection, boolean refined) {}
    private final ArrayDeque<Step> undo = new ArrayDeque<>();
    private Step current = new Step(null, false);
    private int generation;
    private boolean pending;

    Selection selection() { return current.selection; }
    boolean refined() { return current.refined; }
    boolean busy() { return pending; }
    boolean hasUndo() { return !undo.isEmpty(); }
    int generation() { return generation; }

    int begin() {
        pending = true;
        return ++generation;
    }

    void cancel() {
        pending = false;
        generation++;
    }

    boolean complete(int ticket, Selection value) {
        if (!pending || generation != ticket) return false;
        pending = false;
        if (value == null || value.points().size() < 2 || value.points().size() > 128) return false;
        change(new Step(value, selection() != null));
        return true;
    }

    private void change(Step next) {
        if (undo.size() == MAX_UNDO) undo.removeFirst();
        undo.addLast(current);
        current = next;
    }

    void undo() {
        cancel();
        if (hasUndo()) current = undo.removeLast();
    }

    void clear() {
        cancel();
        if (selection() != null) change(new Step(null, false));
    }

    void reset() {
        cancel();
        undo.clear();
        current = new Step(null, false);
    }

    static String distance(double metres) {
        if (metres < 999.5) return Math.max(1, Math.round(metres)) + " м";
        return String.format(Locale.forLanguageTag("ru"), "%.2f", metres / 1000)
            .replaceFirst(",?0+$", "") + " км";
    }

    static String kind(String key) {
        return "road".equals(key) ? "Проезжая часть" : "Тротуар";
    }

    static String grade(String structure, String bridge, String tunnel, String layer, String level) {
        if (structure.isEmpty()) structure = flagged(bridge) ? "bridge" : flagged(tunnel) ? "tunnel" : "";
        String value = layer.isEmpty() ? level : layer;
        if (value.isEmpty()) value = "0";
        try {
            double n = Double.parseDouble(value);
            if (Double.isFinite(n) && n == (int)n) value = Integer.toString((int)n);
        } catch (NumberFormatException ignored) { /* Keep distinct named levels separate. */ }
        return structure + ":" + value;
    }

    private static boolean flagged(String value) {
        return "true".equals(value) || "yes".equals(value) || "1".equals(value);
    }
}
