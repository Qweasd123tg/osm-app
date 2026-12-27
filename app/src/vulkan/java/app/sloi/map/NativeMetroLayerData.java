package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static app.sloi.map.NativePlacesStore.object;
import static app.sloi.map.NativePlacesStore.rows;

/** Immutable projection of the bundled OSM rail and entrance catalogue. */
final class NativeMetroLayerData {
    private static final String[][] INTERCHANGES = {
        {"Технологический институт","node:1669571976","node:1669571977"},
        {"","node:97036546","node:5369186762"},
        {"","node:5369186787","node:94858991"},
        {"","node:2194446558","node:2080777576"},
        {"","node:313476034","node:13408956405"},
        {"","node:291557399","node:249307183"},
        {"","node:94857612","node:92580819","node:1109163153"},
        {"Площадь Александра Невского","node:94890886","node:4946155636"}
    };
    record Coordinate(double lon,double lat) {
        JSONArray json(){return new JSONArray(Arrays.asList(lon,lat));}
        static Coordinate read(JSONArray xy) throws JSONException {
            if(xy==null||xy.length()!=2)throw new JSONException("Неверная координата метро");
            double lon=xy.getDouble(0),lat=xy.getDouble(1);
            if(!(lon>=29.3&&lon<=31.4&&lat>=59.45&&lat<=60.45))throw new JSONException("Метро за пределами города");
            return new Coordinate(lon,lat);
        }
    }
    record Station(String id,String name,String line,Coordinate point,boolean closed,String note) {}
    record Entrance(String id,String name,String station,String line,Coordinate point,String ref,String kind) {
        String label(){
            String prefix="entrance".equals(kind)?"Вход":"exit".equals(kind)?"Выход":"Вход/выход";
            return ref.isEmpty()?prefix:prefix+" №"+ref;
        }
    }
    record Line(String id,String name,String color,List<Station> stations,JSONObject geometry,Coordinate sw,Coordinate ne) {}
    record Group(String id,String name,List<Station> stations) {}
    record Sources(String lines,String stations,String entrances,Map<String,Group> groups) {}
    final Map<String,Line> lines=new LinkedHashMap<>();
    final Map<String,Station> stations=new LinkedHashMap<>();
    final Map<String,Entrance> entrances=new LinkedHashMap<>();

    NativeMetroLayerData(JSONObject root)throws JSONException{
        JSONArray catalogue=root.getJSONArray("lines");
        if(root.optInt("version")!=1||catalogue.length()!=6)throw new JSONException("Неизвестная версия метро");
        for(int i=0;i<catalogue.length();i++){
            JSONObject row=catalogue.getJSONObject(i);
            String id=row.getString("id"),name=row.getString("name"),color=row.getString("color");
            if(!id.matches("[1-6]")||lines.containsKey(id)||!color.matches("#[0-9a-fA-F]{6}"))throw new JSONException("Неверная линия метро");
            List<Station> stops=new ArrayList<>();
            JSONArray stopRows=row.getJSONArray("stations");
            if(stopRows.length()<2||stopRows.length()>32)throw new JSONException("Неверный список станций");
            for(JSONObject stop:rows(stopRows)){
                Station station=new Station(stop.getString("id"),stop.getString("name"),id,
                    Coordinate.read(stop.getJSONArray("coordinates")),stop.optBoolean("closed"),stop.optString("note"));
                if(stations.put(station.id(),station)!=null)throw new JSONException("Повторяющаяся станция");
                stops.add(station);
            }
            JSONArray bounds=row.getJSONArray("bounds");
            lines.put(id,new Line(id,name,color,Collections.unmodifiableList(stops),displayGeometry(row.getJSONObject("geometry")),
                Coordinate.read(bounds.getJSONArray(0)),Coordinate.read(bounds.getJSONArray(1))));
        }
        JSONArray doors=root.getJSONArray("entrances");
        if(doors.length()>600)throw new JSONException("Слишком много входов");
        for(JSONObject row:rows(doors)){
            Entrance entrance=new Entrance(row.getString("id"),row.getString("name"),row.getString("stationId"),row.getString("line"),
                Coordinate.read(row.getJSONArray("coordinates")),row.optString("ref"),row.optString("entranceType"));
            if(!stations.containsKey(entrance.station())||!lines.containsKey(entrance.line())||entrances.put(entrance.id(),entrance)!=null)
                throw new JSONException("Вход метро без станции");
        }
    }
    static JSONObject displayGeometry(JSONObject geometry)throws JSONException{
        if(!"MultiLineString".equals(geometry.getString("type")))throw new JSONException("Неверная геометрия метро");
        JSONArray source=geometry.getJSONArray("coordinates");
        if(source.length()>400)throw new JSONException("Слишком много участков");
        List<List<Coordinate>> parts=new ArrayList<>();
        Set<Coordinate> track=new HashSet<>();
        boolean hasOpen=false;
        for(int i=0;i<source.length();i++){
            JSONArray row=source.getJSONArray(i);
            if(row.length()<2||row.length()>4000)throw new JSONException("Неверная геометрия пути");
            List<Coordinate> part=new ArrayList<>();
            for(int j=0;j<row.length();j++){
                Coordinate point=Coordinate.read(row.getJSONArray(j));
                if(part.isEmpty()||!part.get(part.size()-1).equals(point))part.add(point);
            }
            if(part.size()<2)continue;
            parts.add(part);
            if(!part.get(0).equals(part.get(part.size()-1))){track.addAll(part);hasOpen=true;}
        }
        List<List<Coordinate>> joined=new ArrayList<>();
        for(List<Coordinate> part:parts){
            if(hasOpen&&part.get(0).equals(part.get(part.size()-1))&&Collections.disjoint(track,part))continue;
            List<Coordinate> previous=joined.isEmpty()?null:joined.get(joined.size()-1);
            if(previous!=null&&previous.get(previous.size()-1).equals(part.get(0)))
                previous.addAll(part.subList(1,part.size()));
            else if(previous!=null&&previous.get(previous.size()-1).equals(part.get(part.size()-1))){
                Collections.reverse(part);previous.addAll(part.subList(1,part.size()));
            }else joined.add(part);
        }
        JSONArray result=new JSONArray();
        for(List<Coordinate> part:joined){
            JSONArray coordinates=new JSONArray();
            for(Coordinate point:part)coordinates.put(point.json());
            result.put(coordinates);
        }
        return result.length()>0?object("type","MultiLineString","coordinates",result):geometry;
    }
    Sources sources(String filter,boolean showEntrances){
        JSONArray track=new JSONArray(),stationFeatures=new JSONArray(),doorFeatures=new JSONArray();
        Map<String,Group> groups=new LinkedHashMap<>();
        for(Line line:lines.values()){
            if(!filter.isEmpty()&&!filter.equals(line.id()))continue;
            track.put(feature("line-"+line.id(),line.geometry(),object("line",line.id(),"color",line.color())));
            for(Station station:line.stations())groups.put(station.id(),new Group(station.id(),station.name(),Collections.singletonList(station)));
        }
        if(filter.isEmpty())for(int i=0;i<INTERCHANGES.length;i++){
            String[] interchange=INTERCHANGES[i];
            List<Station> members=new ArrayList<>();
            for(int j=1;j<interchange.length;j++){
                Station station=stations.get(interchange[j]);if(station!=null)members.add(station);
            }
            if(members.size()<2)continue;
            List<String> names=new ArrayList<>();
            for(Station station:members){groups.remove(station.id());names.add(station.name());}
            String id="interchange-"+i,name=interchange[0].isEmpty()?String.join(" / ",names):interchange[0];
            groups.put(id,new Group(id,name,Collections.unmodifiableList(members)));
        }
        for(Group group:groups.values()){
            Station station=group.stations().get(0);
            boolean open=false;
            for(Station member:group.stations())if(!member.closed())open=true;
            stationFeatures.put(feature(group.id(),point(station.point()),object("name",group.name(),"opacity",open?1:.5,
                "color",lines.get(station.line()).color())));
        }
        if(showEntrances)for(Entrance entrance:entrances.values()){
            if(!filter.isEmpty()&&!filter.equals(entrance.line())&&!("1".equals(filter)&&"node:1669571977".equals(entrance.station())))continue;
            doorFeatures.put(feature(entrance.id(),point(entrance.point()),object("name",entrance.name(),"ref",entrance.ref(),
                "color",lines.get(entrance.line()).color())));
        }
        return new Sources(collection(track),collection(stationFeatures),collection(doorFeatures),Collections.unmodifiableMap(groups));
    }
    static JSONObject point(Coordinate p){return object("type","Point","coordinates",p.json());}
    static JSONObject feature(String id,JSONObject geometry,JSONObject props){
        NativePlacesStore.put(props,"id",id);
        return object("type","Feature","id",id,"geometry",geometry,"properties",props);
    }
    static String collection(JSONArray features){return object("type","FeatureCollection","features",features).toString();}
    List<Entrance> entrances(Station station){
        List<Entrance> result=new ArrayList<>();
        for(Entrance entrance:entrances.values()){
            if(station.id().equals(entrance.station())||"node:1669571976".equals(station.id())&&"node:1669571977".equals(entrance.station()))
                result.add(entrance);
        }
        result.sort(java.util.Comparator.comparingInt(e -> {
            try{return Integer.parseInt(e.ref());}catch(NumberFormatException ex){return Integer.MAX_VALUE;}
        }));
        return result;
    }
}
