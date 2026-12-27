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
import java.util.Objects;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.concurrent.TimeUnit;

/** Apply the same saved transport preferences to network and device plans. */
final class NativeTripOptions {
    private static final String[] TYPES = {"bus", "tram", "trolley", "subway"};
    private static final String[] LABELS = {"Автобус", "Трамвай", "Троллейбус", "Метро"};
    private static final String[] SORT_LABELS={"Рекомендуемые","Быстрее","Меньше пешком","Меньше пересадок"};
    private static final List<String> SORTS = Arrays.asList("recommended", "duration", "walk", "transfers");
    private static final ZoneOffset MSK = ZoneOffset.ofHours(3);
    private final NativeMapActivity activity;
    private final NativeOffline offline;
    private final SharedPreferences prefs;
    private final Runnable changed,reordered;
    private volatile Options options;
    private volatile Instant departure;
    private Draft activeDraft;
    private record Key(String mode,double ax,double ay,double bx,double by,
                       boolean direct,boolean local,List<String> types,Instant start){}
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
            if(!route.legs().isEmpty()){
                for(LabJourneyDetails.Leg leg:route.legs())if(!acceptsMode(leg.mode()))return false;
            }else{
                for(LabTimeline.Segment segment:route.timeline())if(!acceptsMode(segment.mode()))return false;
            }
            return !direct || boardings(route) <= 1;
        }

        private boolean acceptsMode(String mode) {
            String canonical=switch(mode){
                case "metro" -> "subway";
                case "trolleybus" -> "trolley";
                default -> mode;
            };
            return !Arrays.asList(TYPES).contains(canonical)||types.contains(canonical);
        }
    }

    NativeTripOptions(NativeMapActivity activity,NativeOffline offline,Runnable changed,Runnable reordered) {
        this.activity=activity;
        this.offline=offline;
        this.changed=changed;
        this.reordered=reordered;
        prefs=activity.getSharedPreferences("vulkan-map",0);
        try { options = Options.read(new JSONObject(prefs.getString("trip-options","{}"))); }
        catch (JSONException invalid) { options = Options.read(null); }
    }

    void load(JSONObject saved) { options = Options.read(saved); departure = null; }
    JSONObject json() { return options.json(); }

    private static int boardings(LabRouter.Route route) {
        int n=0;
        if(!route.legs().isEmpty()){
            for(LabJourneyDetails.Leg leg:route.legs())if(leg.transit())n++;
        }else{
            for(LabTimeline.Segment segment:route.timeline())if(LabJourneyDetails.isTransitMode(segment.mode()))n++;
        }
        return n;
    }
    private static double seconds(LabRouter.Route route, boolean walk) {
        double sum=0;
        for (LabTimeline.Segment s:route.timeline()) if (!walk || s.mode().equals("walk") || s.mode().equals("transfer")) sum+=s.seconds();
        return sum;
    }

    List<LabRouter.Route> plan(LabRouter router, String mode, LatLng a, LatLng b) throws IOException {
        Options filters=options;
        boolean transit="transit".equals(mode);
        Instant start=transit ? departure : null;
        if (start != null && start.isBefore(Instant.now())) start=null;
        Key key=new Key(mode,a.getLongitude(),a.getLatitude(),b.getLongitude(),b.getLatitude(),
            filters.direct,filters.local,filters.types,start);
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
        List<LabRouter.Route> matches=new ArrayList<>(routes);
        if(transit)matches.removeIf(r->!filters.accepts(r));
        if(matches.isEmpty())throw new IOException("Поездки не найдены. Измените фильтры");
        // Keep the provider's ordering in the plan cache. Sorting is a
        // view preference and can be changed without requesting the journey again.
        List<LabRouter.Route> original=List.copyOf(matches);
        if(!local&&original.stream().mapToLong(r->r.geoJson().length()).sum()<=700_000){
            cache.put(key,new Saved(System.nanoTime(),original));
            if(cache.size()>8)cache.remove(cache.keySet().iterator().next());
        }
        return original;
    }

    List<LabRouter.Route> order(List<LabRouter.Route> source){return ordered(source,options.sort);}

    static List<LabRouter.Route> ordered(List<LabRouter.Route> source,String sort){
        if(source.size()<2||sort.equals("recommended"))return source;
        Comparator<LabRouter.Route> comparator=switch(sort){
            case "walk" -> Comparator.comparingDouble(r->seconds(r,true));
            case "duration" -> Comparator.comparingDouble(r->seconds(r,false));
            case "transfers" -> Comparator.comparingInt(NativeTripOptions::boardings);
            default -> null;
        };
        if(comparator==null)return source;
        List<LabRouter.Route> copy=new ArrayList<>(source);
        copy.sort(comparator);
        return List.copyOf(copy);
    }

    static boolean samePlanFilters(Options first,Options second){
        return first.direct==second.direct&&first.local==second.local&&first.types.equals(second.types);
    }

    private boolean apply(Options next,Instant when){
        Options previous=options;
        Instant previousDeparture=departure;
        departure=when;
        options=next;
        prefs.edit().putString("trip-options",json().toString()).apply();
        boolean replan=!samePlanFilters(previous,next)||!Objects.equals(previousDeparture,when);
        if(replan)changed.run();
        else if(!previous.sort.equals(next.sort))reordered.run();
        return replan;
    }

    void sortMenu() {
        activeDraft=null;
        NativeSheet sheet=new NativeSheet(activity,"Сортировка");
        sheet.choices(SORT_LABELS,SORTS.indexOf(options.sort),index->{
            Options current=options;
            apply(new Options(current.direct,current.local,SORTS.get(index),current.types),departure);
        });
        sheet.show();
    }
    /** One uncommitted draft lives through the sorting and departure pages. */
    static final class Draft {
        boolean direct,local;
        String sort;
        Instant when;
        final Set<String> types;

        Draft(Options options,Instant when){
            direct=options.direct;
            local=options.local;
            sort=options.sort;
            types=new HashSet<>(options.types);
            this.when=when;
        }

        void selectType(String type,boolean selected){
            if(selected)types.add(type);
            else types.remove(type);
        }

        Options snapshot(){
            List<String> selected=new ArrayList<>();
            for(String type:TYPES)if(types.contains(type))selected.add(type);
            return new Options(direct,local,sort,List.copyOf(selected));
        }

        boolean valid(){return !snapshot().types.isEmpty();}
    }

    void menu(){menu(null);}

    void menu(Runnable reopen){
        if(!activityAlive())return;
        Draft draft=new Draft(options,departure);
        activeDraft=draft;
        showDraft(draft,reopen,false);
    }

    private boolean activityAlive(){
        return !activity.isFinishing()&&!activity.isDestroyed()&&!activity.isChangingConfigurations();
    }

    private boolean active(Draft draft){return activeDraft==draft&&activityAlive();}

    private void showDraft(Draft draft,Runnable reopen,boolean reverse){
        if(!active(draft))return;
        Runnable back=reopen==null?null:()->{
            if(active(draft)){
                activeDraft=null;
                reopen.run();
            }
        };
        NativeSheet sheet=new NativeSheet(activity,"Параметры пути",back,reverse,null);
        sheet.item("Сортировка",SORT_LABELS[SORTS.indexOf(draft.sort)],()->{
            if(!active(draft))return;
            NativeSheet list=new NativeSheet(activity,"Сортировка",()->showDraft(draft,reopen,true),false,null);
            list.choices(SORT_LABELS,SORTS.indexOf(draft.sort),index->{
                if(!active(draft))return;
                draft.sort=SORTS.get(index);
                showDraft(draft,reopen,true);
            });
            list.show();
        });
        String time=draft.when==null?"Сейчас":DateTimeFormatter.ofPattern("dd.MM · HH:mm").format(draft.when.atOffset(MSK));
        sheet.item("Отправление",time+" · московское время",()->showDeparture(draft,reopen));
        if(draft.when!=null)sheet.item("Выехать сейчас","",()->{
            if(!active(draft))return;
            draft.when=null;
            showDraft(draft,reopen,true);
        });
        sheet.section("Виды транспорта");
        for(int i=0;i<TYPES.length;i++){
            String type=TYPES[i];
            sheet.item(LABELS[i],"",draft.types.contains(type),null,on->draft.selectType(type,on));
        }
        sheet.section("Условия поездки");
        sheet.item("Без пересадок","",draft.direct,null,on->draft.direct=on);
        sheet.item("Без сети","Использовать только скачанные данные",draft.local,null,on->draft.local=on);
        sheet.headerAction("Готово",()->{
            if(!active(draft))return;
            if(!draft.valid()){
                Toast.makeText(activity,"Выберите вид транспорта",Toast.LENGTH_SHORT).show();
                showDraft(draft,reopen,true);
                return;
            }
            activeDraft=null;
            boolean replan=apply(draft.snapshot(),draft.when);
            // With unchanged plan filters, the list can reopen immediately with
            // its existing query. Changed filters require a new plan first.
            if(!replan&&reopen!=null&&activityAlive())reopen.run();
        });
        sheet.show();
    }

    private void showDeparture(Draft draft,Runnable reopen){
        if(!active(draft))return;
        OffsetDateTime shown=draft.when==null?OffsetDateTime.now(MSK):draft.when.atOffset(MSK);
        TimePickerDialog picker=new TimePickerDialog(activity,(v,h,m)->{
            if(active(draft))draft.when=nextDeparture(OffsetDateTime.now(MSK),h,m);
        },shown.getHour(),shown.getMinute(),true);
        // The parent sheet has been dismissed before opening the picker.
        // Both Back/outside cancellation and confirmation restore the same
        // draft once the picker actually leaves the screen.
        picker.setOnDismissListener(dialog->showDraft(draft,reopen,true));
        picker.show();
    }

    static Instant nextDeparture(OffsetDateTime now,int hour,int minute){
        OffsetDateTime target=now.withHour(hour).withMinute(minute).withSecond(0).withNano(0);
        return (target.isBefore(now)?target.plusDays(1):target).toInstant();
    }
}
