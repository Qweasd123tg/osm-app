package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Small itinerary information retained independently from the route's geometry. */
final class LabJourneyDetails {
    static final ZoneOffset MOSCOW=ZoneOffset.ofHours(3);
    private static final DateTimeFormatter CLOCK=DateTimeFormatter.ofPattern("HH:mm");
    record Stop(String id,String name,double lon,double lat) {
        String displayName(){return LabTransit.displayName(name);}
        JSONObject json() throws JSONException {
            return new JSONObject().put("id",id).put("name",name).put("longitude",lon).put("latitude",lat);
        }
    }
    record Leg(String mode,String number,String routeId,String color,String label,double seconds,
               double metres,double waitSeconds,long boardingTime,long arrivalTime,
               double headwaySeconds,List<Stop> stops,double startGap,double endGap,boolean drawbridge) {
        boolean transit() {
            return switch(mode){
                case "bus","tram","trolley","trolleybus","metro","subway","train","rail","ferry" -> true;
                default -> false;
            };
        }
        boolean canLoadHeadway(){
            return boardingTime>=0 && ("bus".equals(mode)||"tram".equals(mode)||"trolley".equals(mode))
                && !stops.isEmpty() && stops.get(0).id.matches("[1-9]\\d{0,15}") && routeId.matches("[1-9]\\d{0,15}")
                && !number.trim().isEmpty();
        }
        String title(){
            if(!label.isEmpty())return label;
            String kind=switch(mode){
                case "walk" -> "Пешком";
                case "bike","bicycle" -> "Велосипед";
                case "transfer" -> "Переход";
                case "tram" -> "Трамвай";
                case "trolley","trolleybus" -> "Троллейбус";
                case "metro","subway" -> "Метро";
                case "bus" -> "Автобус";
                case "train","rail" -> "Поезд";
                case "ferry" -> "Паром";
                default -> "Участок пути";
            };
            return number.isEmpty()?kind:kind+" "+number;
        }
    }

    static List<Leg> fromFeatures(JSONArray features) throws JSONException {
        List<Leg> result=new ArrayList<>(features.length());
        for(int i=0;i<features.length();i++){
            JSONObject p=features.getJSONObject(i).getJSONObject("properties");
            JSONArray rows=p.optJSONArray("stops");
            List<Stop> stops=new ArrayList<>();
            if(rows!=null)for(int j=0;j<Math.min(rows.length(),500);j++){
                JSONObject row=rows.optJSONObject(j);
                if(row==null)continue;
                double lon=row.optDouble("longitude"),lat=row.optDouble("latitude");
                if(!LabRouter.coordinate(new LabRouter.Point(lon,lat)))continue;
                stops.add(new Stop(clean(row.optString("id"),64),clean(row.optString("name","Остановка"),200),lon,lat));
            }
            result.add(new Leg(p.optString("mode"),p.optString("number"),p.optString("routeId"),p.optString("color"),
                p.optString("label"),p.optDouble("duration"),p.optDouble("distance"),p.optDouble("waitBefore"),
                p.optLong("boardingTime",-1),p.optLong("arrivalTime",-1),p.optDouble("headwaySeconds"),
                List.copyOf(stops),p.optDouble("startGap",0),p.optDouble("endGap",0),p.optBoolean("drawbridge")));
        }
        return List.copyOf(result);
    }

    static JSONArray portalStops(JSONArray rows) throws JSONException {
        JSONArray stops=new JSONArray();
        if(rows!=null)for(int i=0;i<Math.min(rows.length(),500);i++){
            JSONObject source=rows.optJSONObject(i);
            if(source==null)continue;
            double lon=source.optDouble("stopLongitude"),lat=source.optDouble("stopLatitude");
            if(!LabRouter.coordinate(new LabRouter.Point(lon,lat)))continue;
            String id=source.isNull("stopID")?"":clean(source.optString("stopID"),64);
            String name=clean(source.optString("stopName","Остановка"),200);
            stops.put(new Stop(id,name.isEmpty()?"Остановка":name,lon,lat).json());
        }
        return stops;
    }

    private static String clean(String value,int limit){
        String safe=value.replaceAll("[\\p{Cntrl}]"," ").trim().replaceAll("\\s+"," ");
        return safe.substring(0,Math.min(limit,safe.length()));
    }
    static String duration(double seconds){
        if(!Double.isFinite(seconds)||seconds<0)return "";
        if(seconds>0&&seconds<60)return "<1 мин";
        long minutes=Math.round(seconds/60);
        return minutes<60?minutes+" мин":minutes/60+" ч "+minutes%60+" мин";
    }
    static String distance(double metres){
        if(!Double.isFinite(metres)||metres<=0)return "";
        return metres<1000?Math.round(metres)+" м":
            String.format(Locale.forLanguageTag("ru-RU"),"%.1f км",metres/1000);
    }
    static String clock(long time) {return time<0?"":CLOCK.format(Instant.ofEpochMilli(time).atOffset(MOSCOW));}
    static String arrival(LabRouter.Route route){
        List<Leg> legs=route.legs();
        return legs.isEmpty()?"":clock(legs.get(legs.size()-1).arrivalTime);
    }
    static String summary(LabRouter.Route route){
        double walk=0,walkTime=0,wait=0;
        int rides=0;
        boolean allMetres=true,completeWait=true;
        for(Leg leg:route.legs()){
            if(leg.transit()){
                rides++;
                if(Double.isFinite(leg.waitSeconds)&&leg.waitSeconds>=0)wait+=leg.waitSeconds;
                else completeWait=false;
            }else if("walk".equals(leg.mode)||"transfer".equals(leg.mode)){
                if(Double.isFinite(leg.metres)&&leg.metres>=0)walk+=leg.metres;
                else allMetres=false;
                if(Double.isFinite(leg.seconds)&&leg.seconds>0)walkTime+=leg.seconds;
            }
        }
        if(rides==0)return "";
        String walking=walk>0&&allMetres?distance(walk)+" пешком":walkTime>0?"Пешком "+duration(walkTime):"Без подхода";
        int transfers=rides-1;
        String change=transfers==0?"Без пересадок":transfers+" "+(transfers%100>=11&&transfers%100<=14?"пересадок":
            transfers%10==1?"пересадка":transfers%10>=2&&transfers%10<=4?"пересадки":"пересадок");
        String waiting=completeWait?wait>0?"Ждать "+duration(wait):"Без ожидания":
            route.description().contains("По расписанию")?"Ожидание неизвестно":"Без расписания";
        return walking+" · "+change+" · "+waiting;
    }
    static String boarding(Leg leg){
        String time=leg.boardingTime>=0?"Посадка в "+clock(leg.boardingTime):"";
        String wait=Double.isFinite(leg.waitSeconds)&&leg.waitSeconds>=0
            ?leg.waitSeconds==0?"Без ожидания":"Ждать ≈ "+duration(leg.waitSeconds):"";
        return time.isEmpty()?wait.isEmpty()?"Время посадки неизвестно":wait:wait.isEmpty()?time:time+" · "+wait;
    }
    static String interval(double seconds){
        return Double.isFinite(seconds)&&seconds>0?"Интервал ≈ "+duration(seconds):"Интервал неизвестен";
    }
}
