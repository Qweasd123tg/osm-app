package app.sloi.map;

import android.os.Handler;
import android.os.Looper;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.time.Instant;
import java.time.DayOfWeek;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleConsumer;

/** Departure intervals from the same stop timetable used by the classic interface.
 * Match the exact departure, route, service and direction before using any interval. */
final class LabJourneyHeadway {
    private static final HttpUrl ENDPOINT=HttpUrl.get("https://transport.orgp.spb.ru/api/visary/stop/");
    private static final int MAX_BYTES=1024*1024;
    private static final OkHttpClient HTTP=new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).callTimeout(8,TimeUnit.SECONDS).build();
    private static final ExecutorService WORKER=Executors.newFixedThreadPool(2,r->{
        Thread thread=new Thread(r,"journey-timetable");thread.setDaemon(true);return thread;
    });

    private record Key(String service,boolean direction){}
    static final class Plan {
        final Key key;
        final TreeSet<Integer> departures=new TreeSet<>();
        final Set<String> names=new HashSet<>();
        int departure;
        Plan(Key key){this.key=key;}
    }

    static final class RequestTask {
        private volatile boolean cancelled;
        private volatile Call active;
        private Future<?> future;
        void cancel(){
            cancelled=true;
            Call call=active;
            if(call!=null)call.cancel();
            if(future!=null)future.cancel(true);
        }
        void check() throws IOException {
            if(cancelled||Thread.currentThread().isInterrupted())throw new IOException("Cancelled");
        }
        Object get(HttpUrl url) throws Exception{
            check();
            Call call=HTTP.newCall(new Request.Builder().url(url).header("Accept","application/json").build());
            active=call;
            try{
                check();
                try(Response response=call.execute()){
                    if(!response.isSuccessful()||response.body()==null)throw new IOException("Timetable unavailable");
                    var body=response.body();
                    if(body.contentLength()>MAX_BYTES)throw new IOException("Timetable too large");
                    try(var stream=body.byteStream()){
                        java.io.ByteArrayOutputStream output=new java.io.ByteArrayOutputStream();
                        byte[] buffer=new byte[8192];
                        for(int count;(count=stream.read(buffer))!=-1;){
                            check();
                            if(output.size()+count>MAX_BYTES)throw new IOException("Timetable too large");
                            output.write(buffer,0,count);
                        }
                        return new org.json.JSONTokener(output.toString(java.nio.charset.StandardCharsets.UTF_8.name())).nextValue();
                    }
                }
            }finally{active=null;}
        }
    }

    static RequestTask load(LabJourneyDetails.Leg leg,DoubleConsumer callback){
        RequestTask task=new RequestTask();
        Handler main=new Handler(Looper.getMainLooper());
        task.future=WORKER.submit(()->{
            double result;
            try{result=interval(leg,task);}catch(Exception failure){result=Double.NaN;}
            double value=result;
            if(!task.cancelled)main.post(()->{if(!task.cancelled)callback.accept(value);});
        });
        return task;
    }

    private static HttpUrl.Builder query(String path,LabJourneyDetails.Leg leg){
        return ENDPOINT.newBuilder().addPathSegment(path)
            .addQueryParameter("stopId",leg.stops().get(0).id()).addQueryParameter("routeId",leg.routeId());
    }
    private static boolean id(String value){return value.matches("[1-9]\\d{0,15}");}
    private static String number(String value){
        return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC).trim().toUpperCase(Locale.ROOT).replaceAll("\\s+","");
    }
    private static boolean matches(JSONObject row,LabJourneyDetails.Leg leg,String id,String shortName){
        return row!=null&&leg.routeId().equals(row.optString(id))&&leg.mode().equals(row.optString("TransportType"))
            &&number(leg.number()).equals(number(row.optString(shortName)));
    }
    static int clock(String text){
        if(!text.matches("\\d{2}:[0-5]\\d:[0-5]\\d"))return -1;
        int seconds=Integer.parseInt(text.substring(0,2))*3600+Integer.parseInt(text.substring(3,5))*60+Integer.parseInt(text.substring(6));
        return seconds<=86400?seconds:-1;
    }
    static List<Plan> plans(JSONArray rows,LabJourneyDetails.Leg leg,double seconds){
        Map<Key,Plan> grouped=new HashMap<>();
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);
            if(!matches(row,leg,"RouteId","RouteNumber")||!(row.opt("Direction") instanceof Boolean direction))continue;
            String service=row.optString("ServiceId");
            int depart=clock(row.optString("Departure"));
            if(!id(service)||depart<0||depart>=86400)continue;
            Key key=new Key(service,direction);
            Plan plan=grouped.computeIfAbsent(key,Plan::new);
            plan.departures.add(depart);
            plan.names.add(row.optString("ServiceName").trim().toLowerCase(Locale.ROOT));
        }
        List<Plan> result=new ArrayList<>();
        for(Plan plan:grouped.values()){
            int found=0;
            for(int depart:plan.departures)if(Math.abs(depart-seconds)<=1){plan.departure=depart;found++;}
            if(found==1)result.add(plan);
        }
        return result;
    }
    private static Plan select(List<Plan> plans,LabJourneyDetails.Leg leg,OffsetDateTime boarding,RequestTask task)throws Exception{
        if(plans.size()<2)return plans.isEmpty()?null:plans.get(0);
        if(boarding.toLocalDate().equals(OffsetDateTime.now(LabJourneyDetails.MOSCOW).toLocalDate())){
            try{
                LabJourneyDetails.Stop stop=leg.stops().get(0);
                Object response=task.get(ENDPOINT.newBuilder().addPathSegment(stop.id()).build());
                if(response instanceof JSONObject data&&stop.id().equals(data.optString("Id"))){
                    double lon=data.optDouble("Longitude"),lat=data.optDouble("Latitude");
                    double metres=111320*Math.hypot((lon-stop.lon())*Math.cos(Math.toRadians((lat+stop.lat())/2)),lat-stop.lat());
                    JSONArray rows=data.optJSONArray("Routes");
                    if(metres<=75&&rows!=null){
                        Set<Key> active=new HashSet<>();
                        for(int i=0;i<rows.length();i++){
                            JSONObject row=rows.optJSONObject(i);
                            if(matches(row,leg,"Id","ShortName")&&row.opt("Direction") instanceof Boolean direction&&id(row.optString("ServiceId")))
                                active.add(new Key(row.optString("ServiceId"),direction));
                        }
                        if(!active.isEmpty()){
                            List<Plan> matched=plans.stream().filter(plan->active.contains(plan.key)).collect(java.util.stream.Collectors.toList());
                            return matched.size()==1?matched.get(0):null;
                        }
                    }
                }
            }catch(Exception error){task.check();}
        }
        String weekdays="будние дни",weekends="выходные дни";
        for(Plan plan:plans)if(plan.names.size()!=1||(!plan.names.contains(weekdays)&&!plan.names.contains(weekends)))return null;
        String expected=boarding.getDayOfWeek()==DayOfWeek.SATURDAY||boarding.getDayOfWeek()==DayOfWeek.SUNDAY?weekends:weekdays;
        List<Plan> matching=plans.stream().filter(plan->plan.names.contains(expected)).collect(java.util.stream.Collectors.toList());
        return matching.size()==1?matching.get(0):null;
    }
    private static double interval(LabJourneyDetails.Leg leg,RequestTask task)throws Exception{
        if(!leg.canLoadHeadway())return Double.NaN;
        OffsetDateTime boarding=Instant.ofEpochMilli(leg.boardingTime()).atOffset(LabJourneyDetails.MOSCOW);
        double seconds=boarding.toLocalTime().toSecondOfDay()+boarding.getNano()/1_000_000_000.0;
        Object data=task.get(query("plan",leg).build());
        if(!(data instanceof JSONArray rows))return Double.NaN;
        Plan plan=select(plans(rows,leg,seconds),leg,boarding,task);
        if(plan==null)return Double.NaN;
        JSONArray frequency=null;
        try{
            Object response=task.get(query("frequency",leg).addQueryParameter("direction",Boolean.toString(plan.key.direction))
                .addQueryParameter("skip","0").addQueryParameter("take","9999").build());
            if(response instanceof JSONArray rowsOfFrequency)frequency=rowsOfFrequency;
        }catch(Exception error){task.check();}
        return intervalFromPlan(plan,leg,frequency);
    }
    static double intervalFromPlan(Plan plan,LabJourneyDetails.Leg leg,JSONArray frequency){
        if(frequency!=null){
            Set<Double> intervals=new HashSet<>();
            for(int i=0;i<frequency.length();i++){
                JSONObject row=frequency.optJSONObject(i);
                if(!matches(row,leg,"RouteId","RouteNumber")||!leg.stops().get(0).id().equals(row.optString("StopId"))
                    ||!plan.key.service.equals(row.optString("ServiceId"))
                    ||(!row.isNull("Direction")&&!Boolean.valueOf(plan.key.direction).equals(row.opt("Direction"))))continue;
                int start=clock(row.optString("StartTime")),end=clock(row.optString("EndTime"));
                double value=row.optDouble("HeadwaySecs");
                if(start>=0&&end>=0&&plan.departure>=start&&plan.departure<end&&Double.isFinite(value)&&value>0&&value<=86400)
                    intervals.add(value);
            }
            if(!intervals.isEmpty())return intervals.size()==1?intervals.iterator().next():Double.NaN;
        }
        Integer next=plan.departures.higher(plan.departure);
        return next!=null&&next-plan.departure<=10800?next-plan.departure:Double.NaN;
    }
}
