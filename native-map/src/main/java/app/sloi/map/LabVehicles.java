package app.sloi.map;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.google.gson.JsonObject;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonOptions;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.FeatureCollection;
import org.maplibre.geojson.Point;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.maplibre.android.style.expressions.Expression.get;
import static org.maplibre.android.style.layers.PropertyFactory.*;

/** One native symbol layer and a small, reusable sprite atlas for all road vehicles. */
final class LabVehicles {
    static final String LAYER_ID = "live-vehicles";
    private static final String[] TYPES = {"bus", "tram", "trolley"};
    private static final int[] COLORS = {0xff1769dc, 0xffeb5a2b, 0xffc48900};
    private static final int ICON_DP = 48;
    private static final int ICON_SCALE = 2;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable frame = this::draw;
    private final float density;
    private Map<String, Track> tracks = new LinkedHashMap<>();
    private GeoJsonSource source;
    private Style style;
    private boolean dark, paused, closed;
    private String selected;
    private final Map<String, Integer> custom = new LinkedHashMap<>();
    private record Pressed(String id, float x, float y, long time, GeoJsonSource source) {}
    private Pressed pressed;

    LabVehicles(Context context) {
        density = context.getResources().getDisplayMetrics().density;
    }

    void attach(Style style, boolean dark) {
        if (closed) return;
        if (this.style == style && this.dark == dark) return;
        if (this.style != style) {
            pressed = null;
            source = new GeoJsonSource(LAYER_ID, new GeoJsonOptions().withMaxZoom(16));
            style.addSource(source);
            style.addLayer(new SymbolLayer(LAYER_ID, LAYER_ID).withProperties(
                iconImage(get("sprite")),
                iconSize(get("iconScale")),
                iconRotate(get("bearing")),
                iconPitchAlignment("viewport"),
                iconRotationAlignment("map"),
                iconAllowOverlap(true),
                iconIgnorePlacement(true),
                textField(get("label")),
                textFont(new String[] {"Noto Sans Bold"}),
                textSize(get("size")),
                textMaxWidth(40f),
                textAnchor("center"),
                textColor(get("ink")),
                textAllowOverlap(true),
                textIgnorePlacement(true),
                textPitchAlignment("viewport"),
                textRotationAlignment("viewport"),
                symbolSortKey(get("priority"))
            ));
            this.style = style;
        }
        this.dark = dark;
        // Theme changes regenerate only twelve tiny bitmap textures.
        for (int i = 0; i < TYPES.length; i++) {
            for (boolean directional : new boolean[] {false, true}) {
                for (boolean focus : new boolean[] {false, true}) {
                    Bitmap sprite = sprite(COLORS[i], directional, focus, dark);
                    style.addImage(spriteId(TYPES[i], directional, focus), sprite);
                }
            }
        }
        paintPresets();
        redraw();
    }

    void setPresetColors(Map<String,String> values) {
        custom.clear();
        for (Map.Entry<String,String> value : values.entrySet()) {
            if (custom.size() == 20) break;
            if (value.getValue() != null && value.getValue().matches("#[0-9a-fA-F]{6}"))
                custom.put(value.getKey(), Color.parseColor(value.getValue()));
        }
        if (style != null && !paused) paintPresets();
        for (Track track : tracks.values()) track.setFocus(track.target.id().equals(selected));
        redraw();
    }

    // At most 20 preset slots. Recolouring reuses the same sprite names.
    private void paintPresets() {
        int index = 0;
        for (int color : custom.values()) {
            String name = "preset-" + index++;
            for (boolean direction : new boolean[]{false,true})
                for (boolean focus : new boolean[]{false,true})
                    style.addImage(spriteId(name,direction,focus),sprite(color,direction,focus,dark));
        }
    }

    void update(List<LabTransit.Vehicle> vehicles) {
        if (closed) return;
        long now = SystemClock.uptimeMillis();
        Map<String, Track> next = new LinkedHashMap<>();
        boolean changed = false;
        for (LabTransit.Vehicle vehicle : vehicles) {
            if (!valid(vehicle)) continue;
            Track previous = tracks.get(vehicle.id());
            Track track;
            if (previous != null && (vehicle.observedAt() < previous.target.observedAt()
                    || vehicle.equals(previous.target))) {
                track = previous;
            } else if (previous != null && vehicle.observedAt() == previous.target.observedAt()
                    && sameLine(previous.target, vehicle)) {
                // Repeated fixes must not move the marker or restart its animation.
                track = previous;
            } else {
                track = new Track(vehicle, previous, now, Objects.equals(selected, vehicle.id()));
                changed = true;
            }
            next.put(vehicle.id(), track);
        }
        changed |= next.size() != tracks.size();
        tracks = next;
        if (changed) redraw();
    }

    void select(String id) {
        if (closed || Objects.equals(selected, id)) return;
        Track old = tracks.get(selected);
        selected = id;
        if (old != null) old.setFocus(false);
        Track next = tracks.get(selected);
        if (next != null) next.setFocus(true);
        redraw();
    }

    int movingCount() {
        long now = SystemClock.uptimeMillis();
        int count = 0;
        for (Track track : tracks.values()) {
            if (track.isMoving(now)) count++;
        }
        return count;
    }

    String hit(MapLibreMap map, PointF screen) {
        Pressed saved = pressed;
        pressed = null;
        if (!layerVisible(map)) return null;
        if (saved != null && saved.source() == source && tracks.containsKey(saved.id())
                && SystemClock.uptimeMillis() - saved.time() <= 800
                && Math.hypot(screen.x - saved.x(), screen.y - saved.y()) <= 8 * density) {
            // A vehicle may travel beyond the hit box before Android delivers
            // the confirmed single tap. Preserve only the original short hit.
            return saved.id();
        }
        return hitRendered(map, screen);
    }

    void remember(MapLibreMap map, PointF point) {
        pressed = null;
        if (point == null || !layerVisible(map)) return;
        String id = hitRendered(map, point);
        if (id != null) pressed = new Pressed(id, point.x, point.y, SystemClock.uptimeMillis(), source);
    }

    private boolean layerVisible(MapLibreMap map) {
        if (closed || paused || tracks.isEmpty() || style == null || source == null || map.getStyle() != style)
            return false;
        SymbolLayer layer = style.getLayerAs(LAYER_ID);
        double zoom = map.getZoom();
        return layer != null && !"none".equals(layer.getVisibility().getValue())
                && zoom >= layer.getMinZoom() && zoom < layer.getMaxZoom();
    }

    private String hitRendered(MapLibreMap map, PointF screen) {
        String nearest = firstVisible(map.queryRenderedFeatures(screen, LAYER_ID));
        if (nearest != null) return nearest;
        // A forgiving hit target for fingers, especially on the directional tip.
        float pad = 8 * density;
        return firstVisible(map.queryRenderedFeatures(new RectF(
            screen.x - pad, screen.y - pad, screen.x + pad, screen.y + pad), LAYER_ID));
    }

    private String firstVisible(List<Feature> hits) {
        for (Feature hit : hits) {
            if (!hit.hasProperty("vehicleId")) continue;
            String id = hit.getStringProperty("vehicleId");
            if (tracks.containsKey(id)) return id;
        }
        return null;
    }

    void pause() {
        paused = true;
        pressed = null;
        main.removeCallbacks(frame);
    }

    void resume() {
        if (closed || !paused) return;
        paused = false;
        redraw();
    }

    void close() {
        closed = true;
        pause();
        tracks.clear();
        source = null;
        style = null;
    }

    private void redraw() {
        main.removeCallbacks(frame);
        if (!paused && !closed && source != null) draw();
    }

    private void draw() {
        if (paused || closed || source == null) return;
        long now = SystemClock.uptimeMillis();
        List<Feature> features = new ArrayList<>(tracks.size());
        boolean animating = false;
        for (Track track : tracks.values()) {
            features.add(track.feature(now));
            animating |= track.isMoving(now);
        }
        // The collection contains immutable properties and points. Passing it
        // through JNI avoids encoding/parsing a GeoJSON string on every tick.
        source.setGeoJson(FeatureCollection.fromFeatures(features));
        if (animating) {
            // Source retile cost scales with its total size. Cap dense scenes
            // more aggressively, and stop producing frames once all fixes settle.
            long interval = tracks.size() <= 40 ? 33 : tracks.size() <= 150 ? 50 : 83;
            main.postDelayed(frame, interval);
        }
    }

    private static boolean valid(LabTransit.Vehicle vehicle) {
        return vehicle != null && vehicle.id() != null && !vehicle.id().isEmpty()
            && vehicle.number() != null && !vehicle.number().isEmpty()
            && vehicle.type() != null && (vehicle.type().equals("bus")
                || vehicle.type().equals("tram") || vehicle.type().equals("trolley"))
            && Double.isFinite(vehicle.lon()) && Math.abs(vehicle.lon()) <= 180
            && Double.isFinite(vehicle.lat()) && Math.abs(vehicle.lat()) <= 85;
    }

    private static boolean sameLine(LabTransit.Vehicle a, LabTransit.Vehicle b) {
        return Objects.equals(a.routeId(), b.routeId()) && a.type().equals(b.type())
            && a.number().equals(b.number());
    }

    private static String spriteId(String type, boolean directional, boolean focus) {
        return "sloi-" + type + (directional ? "-heading" : "-fixed") + (focus ? "-selected" : "");
    }

    /** Native Canvas creates fixed-size textures in density-independent coordinates. */
    private static Bitmap sprite(int color, boolean directional, boolean focus, boolean dark) {
        Bitmap bitmap = Bitmap.createBitmap(ICON_DP * ICON_SCALE, ICON_DP * ICON_SCALE, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(160 * ICON_SCALE);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(ICON_SCALE, ICON_SCALE);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        if (focus) {
            // A focus ring is reserved for the vehicle chosen by the user.
            paint.setColor(dark ? 0xffebf2ff : 0xff203864);
            canvas.drawCircle(24, 24, 17, paint);
            paint.setColor(dark ? 0xff1d232b : 0xfff7f8fa);
            canvas.drawCircle(24, 24, 15.4f, paint);
        }
        paint.setColor(color);
        if (directional) {
            Path arrow = new Path();
            arrow.moveTo(24, 1);
            arrow.lineTo(33, 9.5f);
            arrow.lineTo(24, 6.5f);
            arrow.lineTo(15, 9.5f);
            arrow.close();
            canvas.drawPath(arrow, paint);
        }
        canvas.drawCircle(24, 24, 14, paint);
        return bitmap;
    }

    private final class Track {
        private final LabTransit.Vehicle target;
        private final LabVehicleMotion.Pose from, to;
        private final long start, duration;
        private JsonObject properties;
        private Feature settled;

        Track(LabTransit.Vehicle vehicle, Track previous, long now, boolean focus) {
            target = vehicle;
            to = new LabVehicleMotion.Pose(vehicle.lon(), vehicle.lat(), vehicle.bearing());
            start = now;
            if (previous != null && sameLine(previous.target, vehicle)) {
                from = previous.pose(now);
                duration = LabVehicleMotion.duration(from, to, vehicle.observedAt() - previous.target.observedAt());
            } else {
                from = to;
                duration = 0;
            }
            setFocus(focus);
        }

        void setFocus(boolean focus) {
            JsonObject props = new JsonObject();
            int length = target.number().length();
            props.addProperty("vehicleId", target.id());
            String sprite = target.type();
            boolean light = target.type().equals("bus");
            if (!custom.isEmpty()) {
                String key = target.type() + ":" + target.number().toUpperCase(java.util.Locale.ROOT);
                Integer color = custom.get(key);
                if (color != null) {
                    sprite = "preset-" + new ArrayList<>(custom.keySet()).indexOf(key);
                    light = Color.luminance(color) < .21f;
                }
            }
            props.addProperty("sprite", spriteId(sprite, LabVehicleMotion.hasBearing(to.bearing()), focus));
            props.addProperty("label", target.number());
            props.addProperty("ink", light ? "#ffffff" : "#18212d");
            props.addProperty("iconScale", length <= 3 ? 1 : length <= 5 ? 1.18 : 1.38);
            props.addProperty("size", length <= 3 ? 12 : length <= 5 ? 10 : Math.max(6, 65.0 / length));
            props.addProperty("priority", focus ? 1 : 0);
            props.addProperty("bearing", LabVehicleMotion.hasBearing(to.bearing()) ? to.bearing() : 0);
            properties = props;
            settled = Feature.fromGeometry(Point.fromLngLat(to.lon(), to.lat()), properties, target.id());
        }

        boolean isMoving(long now) {
            return duration > 0 && now < start + duration;
        }

        LabVehicleMotion.Pose pose(long now) {
            return LabVehicleMotion.at(from, to, start, duration, now);
        }

        Feature feature(long now) {
            if (!isMoving(now)) return settled;
            LabVehicleMotion.Pose pose = pose(now);
            JsonObject props = properties;
            if (LabVehicleMotion.hasBearing(pose.bearing()) && pose.bearing() != to.bearing()) {
                props = properties.deepCopy();
                props.addProperty("bearing", pose.bearing());
            }
            return Feature.fromGeometry(Point.fromLngLat(pose.lon(), pose.lat()), props, target.id());
        }
    }
}
