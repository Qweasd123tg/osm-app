package app.sloi.map;

import android.app.TimePickerDialog;
import android.content.SharedPreferences;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.geometry.LatLng;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/** Apply the same saved transport preferences to network and device plans. */
final class NativeTripOptions {
    private static final String[] TYPES = {"bus", "tram", "trolley", "subway"};
    private static final String[] LABELS = {"Автобус", "Трамвай", "Троллейбус", "Метро"};
    private static final List<String> SORTS = Arrays.asList("recommended", "duration", "walk", "transfers");
    private static final ZoneOffset MSK = ZoneOffset.ofHours(3);
    private final NativeMapActivity activity;
    private final NativeOffline offline;
    private final SharedPreferences prefs;
    private final Runnable changed;
    private volatile Options options;
    private volatile Instant departure;
    private record Key(String mode, double ax, double ay, double bx, double by, Options filters, Instant start) {}
    private record Saved(long time, List<LabRouter.Route> routes) {}
    private final LinkedHashMap<Key,Saved> cache = new LinkedHashMap<>(8,.75f,true);

    record Options(boolean direct, boolean local, String sort, List<String> types) {
        static Options read(JSONObject o) {
            if (o == null) o = new JSONObject();
            String sort = o.optString("sort");
            JSONArray types = o.optJSONArray("transportTypes");
            Set<String> allowed = new HashSet<>();
            if (types != null) for (int i=0;i<types.length();i++) allowed.add(types.optString(i));
            List<String> result = new ArrayList<>();
            for (String type:TYPES) if (allowed.contains(type)) result.add(type);
            if (result.isEmpty()) Collections.addAll(result,TYPES);
            return new Options(o.optBoolean("directOnly"),o.optBoolean("localOnly"),
                SORTS.contains(sort) ? sort : SORTS.get(0),Collections.unmodifiableList(result));
        }

        JSONObject json() {
            try {
                JSONObject obj = new JSONObject().put("directOnly",direct).put("sort",sort)
                    .put("transportTypes",new JSONArray(types));
                if (local) obj.put("localOnly",true);
                return obj;
            } catch (JSONException bad) { throw new IllegalStateException(bad); }
        }

        boolean accepts(LabRouter.Route route) {
            for (LabTimeline.Segment s:route.timeline()) {
                String type = s.mode().equals("metro") ? "subway" : s.mode();
                if (Arrays.asList(TYPES).contains(type) && !types.contains(type)) return false;
            }
            return !direct || boardings(route) <= 1;
        }
    }

    NativeTripOptions(NativeMapActivity activity, NativeOffline offline, Runnable changed) {
        this.activity=activity;
        this.offline=offline;
        this.changed=changed;
        prefs=activity.getSharedPreferences("vulkan-map",0);
        try { options = Options.read(new JSONObject(prefs.getString("trip-options","{}"))); }
        catch (JSONException invalid) { options = Options.read(null); }
    }

    void load(JSONObject saved) { options = Options.read(saved); departure = null; }
    JSONObject json() { return options.json(); }

    private static int boardings(LabRouter.Route route) {
        int n=0;
        for (LabTimeline.Segment s:route.timeline()) if (!s.mode().equals("walk") && !s.mode().equals("wait")) n++;
        return n;
    }
    private static double seconds(LabRouter.Route route, boolean walk) {
        double sum=0;
        for (LabTimeline.Segment s:route.timeline()) if (!walk || s.mode().equals("walk")) sum+=s.seconds();
        return sum;
    }

    List<LabRouter.Route> plan(LabRouter router, String mode, LatLng a, LatLng b) throws IOException {
        Options filters=options;
        boolean transit="transit".equals(mode);
        Instant start=transit ? departure : null;
        if (start != null && start.isBefore(Instant.now())) start=null;
        Key key=new Key(mode,a.getLongitude(),a.getLatitude(),b.getLongitude(),b.getLatitude(),filters,start);
        Saved stored=cache.get(key);
        if (!filters.local && stored!=null && System.nanoTime()-stored.time < TimeUnit.SECONDS.toNanos(transit?45:300))
            return stored.routes;
        List<LabRouter.Route> routes=null;
        IOException remote=null;
        if (!filters.local) {
            try {
                routes=router.plan(mode,key.ax,key.ay,key.bx,key.by,true,String.join(",",filters.types),start);
            } catch (IOException e) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                remote=e;
            }
        }
        boolean noMatches=routes!=null && (routes.isEmpty() || (transit && routes.stream().noneMatch(filters::accepts)));
        boolean local=routes==null || noMatches;
        if (local) {
            try { routes=offline.plan(mode,key.ax,key.ay,key.bx,key.by); }
            catch(IOException failure) {
                if (!(failure instanceof InterruptedIOException)) {
                    if (remote!=null) throw remote;
                    if (noMatches) throw new IOException("Поездки не найдены. Измените фильтры");
                }
                throw failure;
            }
        }
        List<LabRouter.Route> sorted=new ArrayList<>(routes);
        if (transit) sorted.removeIf(r -> !filters.accepts(r));
        if (sorted.isEmpty()) throw new IOException("Поездки не найдены. Измените фильтры");
        switch(filters.sort) {
            case "walk" -> sorted.sort(Comparator.comparingDouble(r->seconds(r,true)));
            case "transfers" -> sorted.sort(Comparator.comparingInt(NativeTripOptions::boardings));
            case "duration" -> sorted.sort(Comparator.comparingDouble(r->seconds(r,false)));
        }
        if (!local && sorted.stream().mapToLong(r -> r.geoJson().length()).sum() <= 700_000) {
            cache.put(key,new Saved(System.nanoTime(), sorted));
            if(cache.size()>8) cache.remove(cache.keySet().iterator().next());
        }
        return sorted;
    }

    void sortMenu() {
        String[] titles={"Рекомендуемые","Быстрее","Меньше пешком","Меньше пересадок"};
        NativeSheet sheet=new NativeSheet(activity,"Порядок");
        for (int i=0;i<titles.length;i++){
            String next=SORTS.get(i);
            sheet.item(titles[i],next.equals(options.sort)?"Выбрано":"",()->{
                Options current=options;
                options=new Options(current.direct,current.local,next,current.types);
                prefs.edit().putString("trip-options",json().toString()).apply();
                changed.run();
            });
        }
        sheet.show();
    }
    void menu() { menu(options,departure); }

    private void menu(Options current,Instant when) {
        boolean[] flags={current.direct,current.local};
        Set<String> selected=new HashSet<>(current.types);
        NativeSheet sheet=new NativeSheet(activity,"Параметры пути");
        sheet.section("Способ сортировки");
        String[] sorts={"Рекомендуемые","Быстрее","Меньше пешком","Меньше пересадок"};
        sheet.item(sorts[SORTS.indexOf(current.sort)],"",()-> {
            NativeSheet list=new NativeSheet(activity,"Сортировка");
            for(int i=0;i<sorts.length;i++) {
                String choice=SORTS.get(i);
                list.item(sorts[i],"",()->menu(from(flags,choice,selected),when));
            }
            list.show();
        });
        String time=when==null?"Сейчас":DateTimeFormatter.ofPattern("dd.MM · HH:mm").format(when.atOffset(MSK));
        sheet.item("Отправление",time+" · московское время",()-> {
            OffsetDateTime now=OffsetDateTime.now(MSK);
            new TimePickerDialog(activity,(v,h,m)->{
                OffsetDateTime target=now.withHour(h).withMinute(m).withSecond(0).withNano(0);
                Instant chosen=(target.isBefore(now)?target.plusDays(1):target).toInstant();
                menu(from(flags,current.sort,selected),chosen);
            },now.getHour(),now.getMinute(),true).show();
        });
        if(when!=null) sheet.item("Выехать сейчас","",()->menu(from(flags,current.sort,selected),null));
        sheet.section("Виды транспорта");
        for(int i=0;i<TYPES.length;i++){
            String type=TYPES[i];
            sheet.item(LABELS[i],"",selected.contains(type),null,on->{if(on)selected.add(type);else selected.remove(type);});
        }
        sheet.item("Без пересадок","",flags[0],null,on->flags[0]=on);
        sheet.item("Без сети","Использовать только скачанные данные",flags[1],null,on->flags[1]=on);
        sheet.headerAction("Готово",()->{
            if (selected.isEmpty()) {
                Toast.makeText(activity,"Выберите вид транспорта",Toast.LENGTH_SHORT).show();
                menu(current,when);
                return;
            }
            departure=when;
            options=from(flags,current.sort,selected);
            prefs.edit().putString("trip-options",json().toString()).apply();
            changed.run();
        });
        sheet.show();
    }
    private Options from(boolean[] flags,String sort,Set<String> selected) {
        List<String> types=new ArrayList<>();
        for(String type:TYPES) if (selected.contains(type)) types.add(type);
        return types.isEmpty()?options:new Options(flags[0],flags[1],sort,Collections.unmodifiableList(types));
    }
}
