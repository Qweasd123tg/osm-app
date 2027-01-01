package app.sloi.map;

import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import org.json.JSONObject;

import java.util.Locale;
import java.util.function.Consumer;

import static app.sloi.map.NativePlacesStore.object;
import static app.sloi.map.NativeOutdoorWindField.Model;
import static app.sloi.map.NativeWindMesh.Mode;

/** Shared persisted parameters; the forecast and the last manual experiment remain independent. */
final class NativeWindOptions {
    private static final String[] POINTS = {"С", "СВ", "В", "ЮВ", "Ю", "ЮЗ", "З", "СЗ"};
    private static final String[] FROM = {"С севера","С северо-востока","С востока","С юго-востока",
        "С юга","С юго-запада","С запада","С северо-запада"};
    private final NativeMapActivity screen;
    private final NativeModuleState modules;
    private final Runnable changed, inspect, retry;
    private final Consumer<Runnable> chooseDistance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable commit = this::save;
    private boolean dirty;
    private NativeSheet page;
    private SlintAlert popup;
    boolean enabled, manual, realtime;
    int distance;
    double speed = 5, from = 270;
    Mode mode = Mode.FLOW;
    Model model = Model.CLASSIC;

    NativeWindOptions(NativeMapActivity screen, Runnable changed, Runnable inspect,
                      Consumer<Runnable> chooseDistance, Runnable retry) {
        this.screen = screen;
        this.changed = changed;
        this.inspect = inspect;
        this.chooseDistance = chooseDistance;
        this.retry = retry;
        modules = new NativeModuleState(screen);
    }

    void read() {
        NativeModuleState.Entry saved = modules.read("wind");
        enabled = saved != null && saved.enabled();
        JSONObject settings = saved == null ? new JSONObject() : saved.settings();
        manual = settings.optBoolean("manual");
        speed = bounded(settings.optDouble("speed", 5), 140, 5);
        from = bounded(settings.optDouble("from", 270), 360, 270);
        realtime = settings.optBoolean("realtime");
        model = Model.fromSetting(settings.optString("model"));
        mode = switch (settings.optString("view")) {
            case "speed" -> Mode.SPEED;
            case "arrows" -> Mode.ARROWS;
            default -> Mode.FLOW;
        };
    }

    private static double bounded(double value, double max, double fallback) {
        return Double.isFinite(value) ? Math.max(0, Math.min(max, value)) : fallback;
    }

    private void adjust() {
        main.removeCallbacks(commit);
        dirty = true;
        main.postDelayed(commit, 190);
    }

    void flush() { if (dirty) save(); }

    private void save() {
        main.removeCallbacks(commit);
        dirty = false;
        if (!modules.save("wind", enabled, object("manual", manual, "speed", speed, "from", from,
                "view", mode.name().toLowerCase(Locale.ROOT), "realtime", realtime,
                "model", model.name().toLowerCase(Locale.ROOT)))) {
            read();
            Toast.makeText(screen, "Не удалось сохранить настройки ветра", Toast.LENGTH_SHORT).show();
        }
        changed.run();
    }

    void enabled(boolean value) { enabled = value; save(); }

    void show(Runnable back) { show(back, false); }

    private void show(Runnable back, boolean reverse) {
        if (screen.isFinishing() || screen.isDestroyed()) return;
        if (page != null) page.dismiss();
        NativeSheet owner = new NativeSheet(screen, "Ветер", back == null ? () -> {} : back, reverse);
        page = owner;
        owner.onDismiss(() -> { flush(); if (page == owner) page = null; });
        owner.setting("Показывать на карте", enabled, this::enabled);
        owner.action("Посмотреть на карте", "WIND", () -> {
            flush();
            owner.dismiss();
            inspect.run();
        });
        owner.section("Отображение");
        owner.segment(new String[]{"Поток","Скорость","Стрелки"}, mode.ordinal(), index -> {
            mode = Mode.values()[index];
            save();
        });
        owner.setting("Движение в реальном времени", realtime, on -> { realtime = on; save(); });
        owner.note("Стрелки закреплены на карте. В режимах «Поток» и «Скорость» частицы движутся и при перемещении карты. Без реального времени на общем плане они движутся быстрее.");
        owner.section("Ветер у домов");
        owner.segment(new String[]{"Как в 0.7.26", "Как в 0.7.36"}, model.ordinal(), index -> {
            model = Model.values()[index];
            save();
        });
        owner.note("Меняется расчёт потока вокруг зданий. Прогноз на высоте 10 м одинаков для обеих моделей.");
        owner.section("Источник ветра");
        owner.segment(new String[]{"Прогноз", "Вручную"}, manual ? 1 : 0, index -> {
            manual = index == 1;
            save();
            owner.dismiss();
            show(back, false);
        });
        if (manual) {
            owner.range("Скорость", 0, Math.max(50, (int) Math.ceil(speed * 2)), (int) Math.round(speed * 2),
                n -> decimal(n * .5) + " м/с", n -> { speed = n * .5; adjust(); });
            owner.range("Откуда дует", 0, 360, (int) Math.round(from),
                n -> POINTS[(int) Math.round(n/45.) % 8] + " · " + n + "°", n -> { from = n; adjust(); });
            owner.valueLink("Направление", "По сторонам света", true, false, () -> directions(back));
            owner.valueLink("Точные значения", "м/с и градусы", false, true, () -> exact(back));
        } else {
            owner.note("Open-Meteo получает округлённый центр карты. Прогноз на высоте 10 м обновляется каждые 15 минут. Уже загруженные часы доступны без сети до суток.");
            owner.action("Обновить прогноз", "CLOCK", () -> {
                owner.dismiss();
                inspect.run();
                retry.run();
            });
        }
        owner.section("На карте");
        owner.valueLink("Скрывать при отдалении", NativeFeatures.label(distance), true, false,
            () -> chooseDistance.accept(() -> show(back, true)));
        owner.valueControl("Как рассчитан ветер", "", false, true, this::about);
        owner.show();
    }

    private void directions(Runnable back) {
        NativeSheet owner = new NativeSheet(screen, "Откуда дует", () -> show(back, true));
        page = owner;
        owner.onDismiss(() -> { flush(); if (page == owner) page = null; });
        int index = from % 45 == 0 ? (int)(from / 45) % 8 : -1;
        String[] labels = new String[8];
        for (int i = 0; i < 8; i++) labels[i] = FROM[i] + " · " + (i*45) + "°";
        owner.choices(labels, index, i -> {
            from = i * 45;
            save();
            show(back, true);
        });
        owner.show();
    }

    private static String decimal(double value) {
        return value == Math.rint(value) ? Long.toString(Math.round(value))
            : java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString().replace('.', ',');
    }

    private void exact(Runnable back) {
        LinearLayout content = new LinearLayout(screen);
        int pad = Math.round(16 * screen.getResources().getDisplayMetrics().density);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(pad,0,pad,0);
        EditText velocity = number(content,"Скорость, м/с",speed);
        EditText direction = number(content,"Откуда дует, °",from);
        SlintAlert dialog = new SlintAlert.Builder(screen).setTitle("Ручной ветер").setView(content)
            .setNegativeButton("Отмена", null).setPositiveButton("Готово", null).create();
        popup = dialog;
        dialog.setOnDismissListener(d -> {
            if (popup == dialog) {
                popup = null;
                show(back, true);
            }
        });
        dialog.show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            double nextSpeed = input(velocity);
            if (!(nextSpeed >= 0 && nextSpeed <= 140)) {
                velocity.setError("Скорость от 0 до 140 м/с");
                velocity.requestFocus();
                return;
            }
            double nextDirection = input(direction);
            if (!(nextDirection >= 0 && nextDirection <= 360)) {
                direction.setError("Направление от 0 до 360°");
                direction.requestFocus();
                return;
            }
            speed = nextSpeed;
            from = nextDirection;
            save();
            dialog.dismiss();
        });
    }

    private EditText number(LinearLayout form, String label, double value) {
        TextView text = SlintRender.text(screen);
        text.setText(label);
        form.addView(text);
        EditText input = SlintRender.edit(screen);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setContentDescription(label);
        input.setText(decimal(value).replace(',', '.'));
        input.setSelectAllOnFocus(true);
        form.addView(input);
        return input;
    }

    private static double input(EditText view) {
        try { return Double.parseDouble(view.getText().toString().replace(',','.')); }
        catch (NumberFormatException invalid) { return Double.NaN; }
    }

    void about() {
        about(null, null, null);
    }

    void about(NativeOutdoorWindField.Result field, org.maplibre.android.geometry.LatLng point,
               NativeOutdoorWindField.Reading reading) {
        if (popup != null) popup.dismiss();
        String detail = "";
        if (field != null && field.local() && point != null && reading != null) {
            var local = field.sample(point.getLongitude(), point.getLatitude());
            if (local != null && !local.blocked()) {
                double angle = NativeOutdoorWindField.towards(local);
                boolean steady = reading.hasDirection(field.level(), local.ratio());
                detail = "На высоте " + NativeWindProfile.height(field.level()) + " здесь около "
                    + Math.round(100 * local.ratio()) + "% скорости на открытом месте"
                    + (steady ? ". Поток направлен на " + (Math.round(angle) % 360) + "° от севера по часовой стрелке" : "")
                    + ".\n";
            }
            double cell = field.model().grid().cell();
            detail += "Шаг сетки здесь около " + decimal(Math.round(cell * 10) / 10.) + " м. "
                + "Узкие проходы могут не попасть в расчёт.\n\n";
        }
        detail += (model == Model.CLASSIC
            ? "Расчёт 0.7.26 по принципам QES-Winds и URock. Скорость ограничена удвоенной скоростью на открытом месте."
            : "В расчёте 0.7.36 ветер за зданием смешивается с соседними потоками. Усиление может превышать двукратное.")
            + "\n\n";
        popup = new SlintAlert.Builder(screen).setTitle("Как рассчитан ветер")
            .setMessage(detail + "Коснитесь улицы или двора, чтобы увидеть линию тока. Стрелки показывают, куда дует ветер. Цвет сравнивает скорость с открытым местом на той же высоте.\n\n"
                + "Прогноз или ручная скорость относятся к высоте 10 м. На общем плане виден фоновый ветер. При приближении к улице карта учитывает здания и показывает ветер на высоте 1,75 м. Без контуров зданий остаётся фоновый ветер.\n\n"
                + "Коснитесь высоты в профиле. Карта покажет этот срез в проекции на землю. Длина полосы показывает скорость, риска отмечает открытое место на той же высоте. «Здание» означает, что точка внутри дома. При закрытии профиля вернётся уровень 1,75 м.\n\n"
                + "Модель учитывает высоты и проёмы домов в восьми слоях воздуха. Она не учитывает рельеф, деревья и отдельные порывы.\n\n"
                + "Прогноз · Open-Meteo, CC BY 4.0\nЗдания · OpenStreetMap")
            .setPositiveButton("Понятно", null).create();
        popup.show();
    }

    void close() {
        flush();
        if (page != null) page.dismiss();
        page = null;
        SlintAlert previous = popup;
        popup = null;
        if (previous != null) previous.dismiss();
    }
}
