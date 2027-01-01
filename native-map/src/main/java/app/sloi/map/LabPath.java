package app.sloi.map;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.geometry.LatLngBounds;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.expressions.Expression;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonOptions;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Point;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.maplibre.android.style.expressions.Expression.*;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** Route geometry is replaced only on selection. GPS updates never touch these sources. */
final class LabPath {
    static final String RIDE = "trip-ride", WALK = "trip-walk";
    static final String STOP_ICON = "trip-stop-icon", NAVIGATION_STOP_NAMES = "trip-navigation-names";
    private static final String STOP_CIRCLE = "trip-stops", STOP_NAMES = "trip-names";
    private static final String EMPTY = "{\"type\":\"FeatureCollection\",\"features\":[]}";
    static final String ENDS = "trip-ends";
    static final String LINE_START="trip-line-start", LINE_FINISH="trip-line-finish";
    private static final String BACKGROUND = "trip-background", LETTERS = "trip-letters";
    static final String[] LAYERS = {BACKGROUND, RIDE, WALK, STOP_CIRCLE, STOP_NAMES, STOP_ICON,
        NAVIGATION_STOP_NAMES, LINE_START, LINE_FINISH, ENDS, LETTERS};
    private static final float STOP_SIGN_ZOOM=15f;
    private static final String SHAPE = "trip-lines", POINTS = "trip-points", STATIONS = "trip-stations";
    private static final int LABEL_LIMIT=128;
    private final float density;
    private final int spriteScale;
    private GeoJsonSource shape, points, stations;
    private Style style;
    private boolean dark, circular;
    private String pathData = EMPTY, pointData = EMPTY;
    private List<LabTransit.Stop> stationStops = Collections.emptyList();
    private String stationType, stationColor = "#305cc1";
    private String markerSprite, markerKey;
    private final Map<LabelKey,String> labelSprites = new LinkedHashMap<>();
    private int spriteSerial, stationGeneration;
    private LatLngBounds bounds;

    private record LabelKey(String text,int color) {}

    LabPath(float density) {
        this.density = density;
        spriteScale=Math.max(2,Math.min(3,(int)Math.ceil(density)));
    }

    void attach(Style style, boolean dark) {
        this.style=style;
        this.dark=dark;
        markerSprite=markerKey=null;
        labelSprites.clear();
        shape = new GeoJsonSource(SHAPE, pathData, new GeoJsonOptions().withTolerance(0f).withMaxZoom(19));
        points = new GeoJsonSource(POINTS, pointData);
        stations = new GeoJsonSource(STATIONS, EMPTY);
        style.addSource(shape);
        style.addSource(points);
        style.addSource(stations);
        String edge = dark ? "#101924" : "#ffffff";
        style.addLayer(new LineLayer(BACKGROUND, SHAPE).withFilter(neq(get("mode"),"line")).withProperties(
            lineColor(edge), lineWidth(9f), lineOpacity(.88f), lineCap("round"), lineJoin("round")));
        style.addLayer(new LineLayer(RIDE, SHAPE).withFilter(neq(get("mode"), "walk")).withProperties(
            lineColor(rideColor()), lineWidth(switchCase(eq(get("mode"),"line"),literal(3),literal(6))),
            lineOpacity(switchCase(eq(get("mode"),"line"),literal(.95),literal(1))),
            lineJoin("round"), lineCap("round")));
        style.addLayer(new LineLayer(WALK, SHAPE).withFilter(eq(get("mode"), "walk")).withProperties(
            lineColor(dark ? "#94beff" : "#324f83"), lineWidth(4f), lineDasharray(new Float[]{.45f, 1.9f}),
            lineJoin("round"), lineCap("round")));

        // The original selected-line module replaces circles with the small
        // atlas signs. Names remain readable at an earlier zoom than signs.
        CircleLayer stops = new CircleLayer(STOP_CIRCLE, STATIONS).withFilter(eq(get("selected"),false)).withProperties(
            circleRadius(4.1f), circleColor(edge), circleStrokeWidth(2.2f),
            circleStrokeColor(dark ? "#a6c9ff" : "#274583"));
        stops.setMinZoom(10f);
        style.addLayer(stops);

        SymbolLayer labels = new SymbolLayer(STOP_NAMES, STATIONS).withFilter(neq(get("labelImage"),"")).withProperties(
            iconImage(get("labelImage")), iconOffset(new Float[]{0f,16f}), iconAnchor("top"),
            iconRotationAlignment("viewport"), iconPitchAlignment("viewport"),iconPadding(0f),
            iconAllowOverlap(false), iconOpacity(.95f));
        labels.setMinZoom(9f);
        style.addLayer(labels);

        SymbolLayer navigationLabels=new SymbolLayer(NAVIGATION_STOP_NAMES,STATIONS)
            .withFilter(eq(get("selected"),false)).withProperties(
                textField(get("name")),textFont(new String[]{"Noto Sans Regular"}),textSize(12f),
                textColor(dark?"#d4e3ff":"#193967"),textHaloColor(edge),textHaloWidth(1.6f),
                textAnchor("top"),textOffset(new Float[]{0f,.75f}),textMaxWidth(11f));
        navigationLabels.setMinZoom(14f);
        style.addLayer(navigationLabels);

        SymbolLayer icons=new SymbolLayer(STOP_ICON,STATIONS).withFilter(neq(get("icon"),"")).withProperties(
            iconImage(get("icon")),iconSize(.7f),iconAnchor("center"),iconRotate(0f),
            iconRotationAlignment("viewport"),iconPitchAlignment("viewport"),iconAllowOverlap(true),
            iconIgnorePlacement(false),iconPadding(0f),iconOpacity(.95f));
        icons.setMinZoom(STOP_SIGN_ZOOM);
        style.addLayer(icons);

        for(String id:List.of(LINE_START, LINE_FINISH)) {
            SymbolLayer endpoint=new SymbolLayer(id,STATIONS).withFilter(eq(get("terminal"),id)).withProperties(
                iconImage(get("terminalImage")),iconAnchor("center"),iconRotationAlignment("viewport"),
                iconPitchAlignment("viewport"),iconAllowOverlap(true),iconPadding(2f));
            endpoint.setMaxZoom(STOP_SIGN_ZOOM);
            style.addLayer(endpoint);
        }

        style.addLayer(new CircleLayer(ENDS, POINTS).withProperties(
            circleRadius(12f), circleStrokeWidth(2f), circleStrokeColor(edge), circleColor(toColor(get("color")))));
        style.addLayer(new SymbolLayer(LETTERS, POINTS).withProperties(
            textField(get("name")), textFont(new String[]{"Noto Sans Bold"}), textSize(14f),
            textColor("#ffffff"), textAllowOverlap(true), textIgnorePlacement(true)));
        renderStations();
    }

    void detach() {
        shape = points = stations = null;
        style=null;
        markerSprite=markerKey=null;
        labelSprites.clear();
    }

    /** Selected public transport line, distinct from the legs of a planned journey. */
    void showLine(String lines,List<LabTransit.Stop> stops,String type,String color,boolean loop) {
        String kind=switch(type==null?"":type) {
            case "tram" -> "tram";
            case "trolley","trolleybus" -> "trolley";
            default -> "bus";
        };
        String tint=color!=null&&color.matches("#[0-9a-fA-F]{6}")?color.toLowerCase(Locale.ROOT):defaultColor(kind);
        show(lines,stops,null,null,null,kind,tint,loop);
    }

    void show(String lines, List<LabTransit.Stop> stops, LatLng from, LatLng to) {
        show(lines, stops, from, to, null);
    }

    void show(String lines, List<LabTransit.Stop> stops, LatLng from, LatLng to, LabRouter.Bounds extent) {
        show(lines,stops,from,to,extent,null,"#305cc1",false);
    }

    private void show(String lines,List<LabTransit.Stop> stops,LatLng from,LatLng to,LabRouter.Bounds extent,
                      String type,String color,boolean loop) {
        try {
            String next = lines == null ? EMPTY : lines;
            if (!pathData.equals(next)) {
                pathData = next;
                if (shape != null) shape.setGeoJson(next);
            }
            if (circular!=loop||!java.util.Objects.equals(stationType,type)||!stationColor.equals(color)||!stationStops.equals(stops)) {
                boolean paintChanged=!java.util.Objects.equals(stationType,type)||!stationColor.equals(color);
                circular=loop;
                stationType=type;
                stationColor=color;
                stationStops=List.copyOf(stops);
                if (style!=null) {
                    if(paintChanged) {
                        LineLayer ride=style.getLayerAs(RIDE);
                        if(ride!=null)ride.setProperties(lineColor(rideColor()));
                    }
                    renderStations();
                }
            }
            LatLngBounds.Builder builder = new LatLngBounds.Builder();
            for (LabTransit.Stop stop : stops) builder.include(new LatLng(stop.lat(),stop.lon()));
            JSONArray list = new JSONArray();
            if (from != null) list.put(point(from.getLongitude(), from.getLatitude(), "А", "#245cc1"));
            if (to != null) list.put(point(to.getLongitude(), to.getLatitude(), "Б", "#b03952"));
            String endpoints=collection(list);
            if(!pointData.equals(endpoints)) {
                pointData=endpoints;
                if (points != null) points.setGeoJson(pointData);
            }
            int count = stops.size();
            if (extent != null) {
                builder.include(new LatLng(extent.south(), extent.west()));
                builder.include(new LatLng(extent.north(), extent.east()));
                count += 2;
            } else if (lines != null && stops.size() < 2 && from == null && !lines.equals(EMPTY)) {
                JSONArray features = new JSONObject(lines).getJSONArray("features");
                for (int i = 0; i < features.length(); ++i) {
                    JSONArray coords = features.getJSONObject(i).getJSONObject("geometry").getJSONArray("coordinates");
                    for (int j = 0; j < coords.length(); ++j) {
                        JSONArray xy = coords.getJSONArray(j);
                        builder.include(new LatLng(xy.getDouble(1), xy.getDouble(0)));
                        count++;
                    }
                }
            }
            if (from != null) { builder.include(from); count++; }
            if (to != null) { builder.include(to); count++; }
            bounds = count > 1 ? builder.build() : null;
        } catch (JSONException invalid) { throw new IllegalArgumentException(invalid); }
    }

    private Expression rideColor() {
        Expression own=toColor(get("color"));
        return stationType==null?own:switchCase(eq(get("mode"),"line"),toColor(literal(stationColor)),own);
    }

    private static String defaultColor(String type) {
        return switch(type) {
            case "tram" -> "#eb5a2b";
            case "trolley" -> "#c48900";
            default -> "#1a73f0";
        };
    }

    private void renderStations() {
        if(style==null||stations==null)return;
        try {
            boolean selected=stationType!=null;
            String previousMarker=markerSprite;
            String nextKey=selected&&!stationStops.isEmpty()?stationType+stationColor:null;
            if(!java.util.Objects.equals(markerKey,nextKey)) {
                markerSprite=null;
                markerKey=nextKey;
                if(nextKey!=null) {
                    markerSprite="trip-stop-marker-"+(++spriteSerial);
                    int color=Color.parseColor(stationColor);
                    style.addImage(markerSprite,stopSprite(stationType,color));
                    style.addImage(markerSprite+LINE_START,terminalSprite(color,false));
                    style.addImage(markerSprite+LINE_FINISH,terminalSprite(color,true));
                }
            }
            Map<LabelKey,String> wanted=new LinkedHashMap<>();
            int tint=labelColor(Color.parseColor(stationColor),dark);
            int generation=++stationGeneration;
            boolean terminals=selected && stationStops.size()>1;
            float finishZoom=terminals ? finishZoom(stationStops.get(0),stationStops.get(stationStops.size()-1),circular)
                : STOP_SIGN_ZOOM;
            SymbolLayer end=style.getLayerAs(LINE_FINISH);
            if(end!=null)end.setMinZoom(finishZoom);
            JSONArray features=new JSONArray();
            for(int i=0;i<stationStops.size();i++) {
                LabTransit.Stop stop=stationStops.get(i);
                JSONObject feature=point(stop.lon(),stop.lat(),stop.name(),stationColor);
                String text=caption(stop.displayName());
                String labelImage="";
                if(selected&&!text.isEmpty()) {
                    LabelKey key=new LabelKey(text,tint);
                    String reused=wanted.get(key);
                    if(reused!=null)labelImage=reused;
                    else if(wanted.size()<LABEL_LIMIT) {
                        labelImage=labelSprites.get(key);
                        if(labelImage==null) {
                            labelImage="trip-stop-caption-"+(++spriteSerial);
                            style.addImage(labelImage,labelSprite(text,tint));
                        }
                        wanted.put(key,labelImage);
                    }
                }
                feature.getJSONObject("properties").put("selected",selected)
                    .put("icon",markerSprite==null?"":markerSprite).put("labelImage",labelImage)
                    .put("name",selected?text:stop.name()).put("stopIndex",i).put("stationGeneration",generation);
                if(terminals && (i==0 || i==stationStops.size()-1 && finishZoom<STOP_SIGN_ZOOM)) {
                    String terminal=i==0 ? LINE_START : LINE_FINISH;
                    feature.getJSONObject("properties").put("terminal",terminal).put("terminalImage",markerSprite+terminal);
                }
                features.put(feature);
            }
            stations.setGeoJson(collection(features));
            if(previousMarker!=null&&!previousMarker.equals(markerSprite)) {
                style.removeImage(previousMarker);
                style.removeImage(previousMarker+LINE_START);
                style.removeImage(previousMarker+LINE_FINISH);
            }
            for(Map.Entry<LabelKey,String> retired:labelSprites.entrySet())
                if(!wanted.containsKey(retired.getKey()))style.removeImage(retired.getValue());
            labelSprites.clear();
            labelSprites.putAll(wanted);
        } catch(JSONException invalid) { throw new IllegalArgumentException(invalid); }
    }

    /** The canvas label in module-host.js has a 48-character limit. */
    static String caption(String name) {
        String text=name==null?"":name.trim();
        if(text.length()<=48)return text;
        int limit=Character.isHighSurrogate(text.charAt(47))?47:48;
        return text.substring(0,limit);
    }

    static int labelColor(int color,boolean dark) {
        int rgb=0;
        for (int shift=16;shift>=0;shift-=8) {
            int channel=(color>>>shift)&255;
            int value=(int)Math.round(dark?channel*.58+255*.42:channel*.72);
            rgb|=value<<shift;
        }
        return rgb|0xff000000;
    }

    private Bitmap image(int width,int height) {
        Bitmap bitmap=Bitmap.createBitmap(width*spriteScale,height*spriteScale,Bitmap.Config.ARGB_8888);
        bitmap.setDensity(160*spriteScale);
        return bitmap;
    }

    // In the classic UI the finish is hidden within 26 screen pixels of the
    // start. Convert that spacing to a native zoom threshold once per line
    // instead of projecting two points on every camera frame.
    static float finishZoom(LabTransit.Stop start,LabTransit.Stop end,boolean loop) {
        if(loop || (start.id()!=null && !start.id().isEmpty() && start.id().equals(end.id())))return STOP_SIGN_ZOOM;
        double dx=Math.IEEEremainder(start.lon()-end.lon(),360)/360;
        double dy=mercatorY(start.lat())-mercatorY(end.lat());
        double distance=512*Math.hypot(dx,dy);
        if(!(distance>0) || !Double.isFinite(distance))return STOP_SIGN_ZOOM;
        return (float)Math.max(0,Math.min(STOP_SIGN_ZOOM,Math.log(26/distance)/Math.log(2)));
    }

    private static double mercatorY(double lat) {
        return Math.log(Math.tan(Math.PI/4+Math.toRadians(lat)/2))/(2*Math.PI);
    }

    private Bitmap terminalSprite(int color,boolean finish) {
        Bitmap bitmap=image(22,22);
        Canvas canvas=new Canvas(bitmap);
        canvas.scale(spriteScale,spriteScale);
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        float radius=finish?5f:8.5f;
        paint.setColor(0x44000000);
        canvas.drawRoundRect(2,3,20,21,radius,radius,paint);
        paint.setColor(Color.WHITE);
        canvas.drawRoundRect(2.5f,2.5f,19.5f,19.5f,radius,radius,paint);
        paint.setColor(color);
        canvas.drawRoundRect(5.5f,5.5f,16.5f,16.5f,radius-3,radius-3,paint);
        return bitmap;
    }

    private Bitmap stopSprite(String type,int color) {
        Bitmap bitmap=image(40,40);
        Canvas canvas=new Canvas(bitmap);
        canvas.scale(spriteScale,spriteScale);
        if(type.equals("bus")) {
            ClassicMapIcons.draw(canvas,"MAP_BUS_STOP",color,9f,9f,22f);
        }else {
            Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(color);
            canvas.drawRoundRect(9,8,31,32,3,3,paint);
            int ink=Color.luminance(color)>Math.sqrt(1.05*.05877)-.05?0xff111820:Color.WHITE;
            ClassicMapIcons.draw(canvas,type.equals("tram")?"MAP_TRAM":"MAP_TROLLEY",ink,2.4f,2.4f,35.2f);
        }
        return bitmap;
    }

    private Bitmap labelSprite(String text,int color) {
        Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTypeface(Build.VERSION.SDK_INT>=28
            ?Typeface.create(Typeface.create("sans-serif",Typeface.NORMAL),600,false)
            :Typeface.create("sans-serif-medium",Typeface.NORMAL));
        paint.setTextSize(12);
        paint.setTextAlign(Paint.Align.CENTER);
        float textWidth=paint.measureText(text);
        int width=Math.min(250,Math.max(20,(int)Math.ceil(textWidth)+8));
        if(textWidth>width-8)paint.setTextScaleX((width-8)/textWidth);
        Bitmap bitmap=image(width,17);
        Canvas canvas=new Canvas(bitmap);
        canvas.scale(spriteScale,spriteScale);
        float baseline=9-(paint.ascent()+paint.descent())*.5f;
        paint.setStrokeWidth(3f);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(dark?0xff24272d:Color.WHITE);
        canvas.drawText(text,width*.5f,baseline,paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(color);
        canvas.drawText(text,width*.5f,baseline,paint);
        return bitmap;
    }

    /** A visible label or sign is a selectable stop; hidden/collided labels never intercept taps. */
    LabTransit.Stop hitStop(MapLibreMap map,LatLng point) {
        if(stationType==null||stationStops.isEmpty()||style==null||style!=map.getStyle())return null;
        PointF screen=map.getProjection().toScreenLocation(point);
        LabTransit.Stop hit=nearestStop(map,screen,map.queryRenderedFeatures(screen,STOP_ICON,STOP_NAMES,LINE_START,LINE_FINISH));
        if(hit!=null)return hit;
        float pad=6*density;
        return nearestStop(map,screen,map.queryRenderedFeatures(new RectF(screen.x-pad,screen.y-pad,
            screen.x+pad,screen.y+pad),STOP_ICON,LINE_START,LINE_FINISH));
    }

    private LabTransit.Stop nearestStop(MapLibreMap map,PointF screen,List<Feature> hits) {
        LabTransit.Stop nearest=null;
        double best=Double.POSITIVE_INFINITY;
        for(Feature hit:hits) {
            if(!hit.hasProperty("stationGeneration")||!hit.hasProperty("stopIndex")
                ||!(hit.geometry() instanceof Point geo)
                ||hit.getNumberProperty("stationGeneration").intValue()!=stationGeneration)continue;
            int index=hit.getNumberProperty("stopIndex").intValue();
            if(index<0||index>=stationStops.size())continue;
            PointF center=map.getProjection().toScreenLocation(new LatLng(geo.latitude(),geo.longitude()));
            double distance=Math.hypot(center.x-screen.x,center.y-screen.y);
            if(distance<best){nearest=stationStops.get(index);best=distance;}
        }
        return nearest;
    }

    void clear() { show(null, Collections.emptyList(), null, null); }

    static boolean newlyCovered(int height,int before,int after,float startY,float endY,float density) {
        if(after<=before || height<=0)return false;
        float edge=height-after-24*density;
        return (startY>edge && startY<=height-before) || (endY>edge && endY<=height-before);
    }

    void fit(MapLibreMap map, int height, int occluded) {
        if (bounds == null || height == 0) return;
        int side = Math.round(36 * density);
        // Leave the endpoint inside the usable map even when expanded transit details
        // take up more than two thirds of the window. Preserve room on short displays.
        int top=Math.min(Math.round(92*density),height/5);
        int minimum=Math.min(Math.round(96*density),height/4);
        int bottom=Math.min(Math.max(0,occluded)+Math.round(48*density),height-top-minimum);
        var camera=map.getCameraPosition();
        var fit=CameraUpdateFactory.newLatLngBounds(bounds,camera.bearing,camera.tilt,side,top,side,bottom);
        if(android.animation.ValueAnimator.areAnimatorsEnabled())map.easeCamera(fit,480);
        else map.moveCamera(fit);
    }

    private static JSONObject point(double lon, double lat, String name, String color) throws JSONException {
        return new JSONObject().put("type", "Feature").put("geometry", new JSONObject().put("type", "Point")
            .put("coordinates", new JSONArray().put(lon).put(lat))).put("properties",
                new JSONObject().put("name", name).put("color", color));
    }

    private static String collection(JSONArray list) throws JSONException {
        return new JSONObject().put("type", "FeatureCollection").put("features", list).toString();
    }
}
