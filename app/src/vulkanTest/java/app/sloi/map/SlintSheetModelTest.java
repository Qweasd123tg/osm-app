package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class SlintSheetModelTest {
    private static int command(JSONObject row,String field,int value) {
        return row.optInt(field) << 16 | value;
    }

    @Test public void navigationCarriesScrollAndNeverConfusesStatePayload() throws Exception {
        AtomicInteger opened=new AtomicInteger(), changed=new AtomicInteger();
        SlintSheetModel model=new SlintSheetModel("Слои карты",false,true,()->opened.set(-1));
        model.header("Настройки",()->opened.set(1));
        model.item("Транспорт сейчас","Трамваи","CITYBUS",false,()->opened.set(2),
            checked->changed.set(checked?1:-1));
        model.range("Прозрачность",10,100,65,changed::set);
        JSONObject encoded=new JSONObject(model.encode());
        JSONArray rows=encoded.getJSONArray("rows");
        int title=command(rows.getJSONObject(0),"action",218);
        int toggle=command(rows.getJSONObject(0),"alternate",1);
        int slider=command(rows.getJSONObject(1),"action",88);
        int back=(encoded.getInt("backAction") << 16) | 218;
        assertTrue(model.opensPage(title));
        assertTrue(model.opensPage(back));
        assertFalse(model.opensPage(toggle));
        assertFalse(model.opensPage(slider));
        model.dispatch(title);
        assertEquals(2,opened.get());
        model.dispatch(toggle);
        assertEquals(1,changed.get());
        model.dispatch(slider);
        assertEquals(88,changed.get());
        model.dispatch(back);
        assertEquals(-1,opened.get());
        model.scrollStart(218);
        assertEquals(218,new JSONObject(model.encode()).getInt("scroll"));
    }

    @Test public void formattedRangesCarryOnlyCurrentTextAndUseOneStateCallback() throws Exception {
        AtomicInteger formatted = new AtomicInteger(), callbacks = new AtomicInteger();
        AtomicInteger selected = new AtomicInteger(-1);
        SlintSheetModel model = new SlintSheetModel("Ветер", true, false, () -> {});
        var nativeSelect = model.range("Скорость", 0, 50, 25, value -> {
            formatted.incrementAndGet();
            return String.format(new java.util.Locale("ru"), "%.1f м/с", value * .5);
        }, value -> {
            selected.set(value);
            callbacks.incrementAndGet();
        });
        model.range("Направление", 0, 360, 270, value -> value + "°", value -> {});
        model.range("Прозрачность", 10, 100, 65, value -> {});

        var rows = new JSONObject(model.encode()).getJSONArray("rows");
        var speed = rows.getJSONObject(0);
        assertEquals("12,5 м/с", speed.getString("detail"));
        assertTrue(speed.getBoolean("formattedRange"));
        assertEquals(0, speed.getJSONArray("options").length());
        assertEquals("270°", rows.getJSONObject(1).getString("detail"));
        assertFalse(rows.getJSONObject(2).optBoolean("formattedRange"));
        assertEquals("", rows.getJSONObject(2).getString("detail"));
        assertEquals(1, formatted.get());

        // Slint and the Android fallback use the same callback and validation.
        model.dispatch(command(speed, "action", 24));
        assertEquals(24, selected.get());
        nativeSelect.accept(24);
        nativeSelect.accept(31);
        assertEquals(31, selected.get());
        assertEquals(2, callbacks.get());
        assertEquals(3, formatted.get());
        var current = new JSONObject(model.encode()).getJSONArray("rows").getJSONObject(0);
        assertEquals(31, current.getInt("value"));
        assertEquals("15,5 м/с", current.getString("detail"));
        assertEquals(speed.getInt("action"), current.getInt("action"));
        assertEquals(0, current.getJSONArray("options").length());
        assertEquals(3, formatted.get());
    }

    @Test public void formattedRangeClampsDirectionAndRetainsExplicitlyEmptyLabels() throws Exception {
        AtomicInteger selected = new AtomicInteger();
        SlintSheetModel model = new SlintSheetModel("Ветер", true, false, () -> {});
        var nativeSelect = model.range("Курс", 1, 360, 450,
            value -> value == 1 ? "" : value + "°", selected::set);
        assertEquals("360°", new JSONObject(model.encode()).getJSONArray("rows")
            .getJSONObject(0).getString("detail"));
        nativeSelect.accept(-1);
        assertEquals(1, selected.get());
        var row = new JSONObject(model.encode()).getJSONArray("rows").getJSONObject(0);
        assertTrue(row.getBoolean("formattedRange"));
        assertEquals(1, row.getInt("value"));
        assertEquals("", row.getString("detail"));
        model.dispatch(command(row, "action", 337));
        row = new JSONObject(model.encode()).getJSONArray("rows").getJSONObject(0);
        assertEquals("337°", row.getString("detail"));
        assertEquals(337, selected.get());
    }

    @Test public void choiceRowsKeepSelectedValueAndDistinctGroupEdges() throws Exception {
        AtomicInteger selected=new AtomicInteger(-1);
        SlintSheetModel model=new SlintSheetModel("Дальность показа",true,false,()->{});
        model.valueLink("Метро Петербурга","750 м",true,true,()->selected.set(99));
        model.choices(new String[]{"Авто","250 м","750 м"},2,selected::set);
        JSONArray rows=new JSONObject(model.encode()).getJSONArray("rows");
        assertEquals(10,rows.getJSONObject(0).getInt("kind"));
        assertEquals("750 м",rows.getJSONObject(0).getString("detail"));
        assertTrue(rows.getJSONObject(1).getBoolean("first"));
        assertFalse(rows.getJSONObject(1).getBoolean("last"));
        assertTrue(rows.getJSONObject(3).getBoolean("last"));
        assertEquals(1,rows.getJSONObject(3).getInt("value"));
        assertEquals(0,rows.getJSONObject(1).getInt("value"));
        int choice=command(rows.getJSONObject(2),"action",300);
        assertTrue(model.opensPage(choice));
        model.dispatch(choice);
        assertEquals(1,selected.get());
    }

    @Test public void sheetHeightRespectsWrappedCopyAndAvailableSpace() {
        SlintSheetModel model=new SlintSheetModel("Фильтры",false,false,()->{});
        model.item("Транспорт сейчас","Длинное описание фильтра по нескольким видам транспорта","CITYBUS",true,null,on->{});
        assertTrue(model.heightDp(268,900,24,1.23f)>model.heightDp(450,900,24,1f));
        assertTrue(model.heightDp(268,300,24,1.23f)<=Math.round(300*.82f));
    }

    @Test public void transportCaptionDoesNotClaimActivePositionsOrHideFormats() {
        assertEquals("",SlintSheetModel.transportFilterCaption(new boolean[]{true,true,true},Set.of()));
        assertEquals("Трамваи · Троллейбусы",SlintSheetModel.transportFilterCaption(new boolean[]{false,true,true},Set.of()));
        assertEquals("Маршрутов в фильтре · 2",SlintSheetModel.transportFilterCaption(
            new boolean[]{true,true,true},Set.of("tram:45","bus:45")));
    }

    @Test public void externalTimeAndStatusUpdateWithoutDispatchingStateAgain() throws Exception {
        AtomicInteger callbacks=new AtomicInteger();
        SlintSheetModel model=new SlintSheetModel("Солнце и тени",true,false,()->{});
        var live=model.setting("Сейчас",true,checked->callbacks.incrementAndGet());
        var date=model.valueLink("Дата","27.12.2026",true,true,()->callbacks.incrementAndGet());
        var status=model.note("Загрузка…");
        model.action("Обновить расчёт","REFRESH",callbacks::incrementAndGet);
        live.accept(false);
        date.accept("28.12.2026");
        status.accept("");
        JSONArray rows=new JSONObject(model.encode()).getJSONArray("rows");
        assertEquals(0,rows.getJSONObject(0).getInt("value"));
        assertEquals("28.12.2026",rows.getJSONObject(1).getString("detail"));
        assertEquals("",rows.getJSONObject(2).getString("title"));
        assertEquals(0,callbacks.get());
        int retry=command(rows.getJSONObject(3),"action",0);
        assertFalse(model.opensPage(retry));
        model.dispatch(retry);
        assertEquals(1,callbacks.get());
    }

    @Test public void commonPortraitLayerSheetFitsAllRowsBeforeScrolling() {
        SlintSheetModel model=new SlintSheetModel("Слои карты",false,true,()->{});
        model.section("Расширения");
        for(String name:new String[]{"Маршруты Петербурга","Транспорт сейчас","Метро Петербурга","Тени"})
            model.item(name,"","CITYBUS",false,()->{},checked->{});
        model.section("На карте");
        model.item("Закладки","","BOOKMARK",true,()->{},checked->{});
        model.item("Здания","","BUILDING",true,()->{},checked->{});
        model.section("Свои данные");
        model.item("Слои GeoJSON","Добавить или настроить","LAYERS",null,()->{},null);
        int portrait=model.heightDp(404,808,24,1f);
        assertTrue(portrait>=590);
        assertTrue(portrait+24<=Math.round(808*.84f));
        int compact=model.heightDp(320,320,24,1.23f);
        assertTrue(compact+24<=Math.round(320*.84f));
    }

}
