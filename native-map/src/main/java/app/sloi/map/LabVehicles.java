package app.sloi.map;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PointF;
import android.graphics.RectF;
import android.graphics.Typeface;
import org.maplibre.android.geometry.LatLng;
import java.util.HashSet;
import java.util.Set;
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

/** Rotate just the silhouette. The original city symbol and the route badge stay upright. */
final class LabVehicles {
    static final String LAYER_ID = "live-vehicles";
    static final String GLYPHS = LAYER_ID + "-symbols", BADGES = LAYER_ID + "-numbers";
    static final String[] LAYERS = { LAYER_ID, BADGES, GLYPHS };
    private static final String[] TYPES = {"bus", "tram", "trolley"};
    private static final int[] COLORS = {0xff1a73f0, 0xffeb5a2b, 0xffc48900};
    private static final int[] LABELS = {0xff436abd, 0xffeb5a2b, 0xff71a73d};
    private static final int ICON_DP = 40;
    private final int scale;
    private boolean preview;
    private final Set<String> labels = new HashSet<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable frame = this::draw;
    private final float density;
    private Map<String, Track> tracks = new LinkedHashMap<>();
    private GeoJsonSource source;
    private Style style;
    private boolean paused, closed;
    private boolean inRange = true;
    private String selected;
    private final Map<String, Integer> custom = new LinkedHashMap<>();
    private record Pressed(String id, float x, float y, long time, GeoJsonSource source) {}
    private Pressed pressed;

    LabVehicles(Context context) {
        density = context.getResources().getDisplayMetrics().density;
        scale = Math.max(2, Math.min(3, (int) Math.ceil(density)));
    }

    void attach(Style style, boolean dark) {
        if (closed || this.style == style) return;
        pressed = null;
        labels.clear();
        source = new GeoJsonSource(LAYER_ID, new GeoJsonOptions().withMaxZoom(16));
        style.addSource(source);
        style.addLayer(new SymbolLayer(LAYER_ID, LAYER_ID).withProperties(
            iconImage(get("sprite")), iconSize(.95f), iconRotate(get("bearing")),
            iconPitchAlignment("viewport"), iconRotationAlignment("map"), iconKeepUpright(false),
            iconAllowOverlap(true), iconIgnorePlacement(true), symbolSortKey(get("priority"))));
        style.addLayer(new SymbolLayer(BADGES, LAYER_ID).withProperties(
            iconImage(get("badge")), iconAnchor("bottom-right"), iconOffset(new Float[]{-10f,-10f}),
            iconPitchAlignment("viewport"), iconRotationAlignment("viewport"),
            iconPadding(2f), iconAllowOverlap(false), symbolSortKey(get("badgePriority"))));
        style.addLayer(new SymbolLayer(GLYPHS, LAYER_ID).withProperties(
            iconImage(get("glyph")), iconSize(.95f), iconPadding(0f),
            iconPitchAlignment("viewport"), iconRotationAlignment("viewport"),
            iconAllowOverlap(true), iconIgnorePlacement(true), symbolSortKey(get("priority"))));
        this.style = style;
        applyZoom();
        for (int i = 0; i < TYPES.length; i++) {
            for (boolean directional : new boolean[]{false,true})
                style.addImage(spriteId(TYPES[i], directional), sprite(COLORS[i], directional));
            for (boolean light : new boolean[]{false,true})
                style.addImage(glyphId(TYPES[i], light), glyph(TYPES[i], light));
        }
        paintPresets();
        syncLabels();
        redraw();
    }

    void preview(boolean enabled) {
        if (preview == enabled) return;
        preview = enabled;
        if (style != null && style.isFullyLoaded()) applyZoom();
    }

    private void applyZoom() {
        for (String id : LAYERS) {
            SymbolLayer layer = style.getLayerAs(id);
            if (layer != null) layer.setMinZoom(BADGES.equals(id) ? (preview ? 8f : 13f) : (preview ? 8f : 12f));
        }
    }

    void setPresetColors(Map<String,String> values) {
        custom.clear();
        for (Map.Entry<String,String> value : values.entrySet()) {
            if (custom.size() == 20) break;
            if (value.getValue() != null && value.getValue().matches("#[0-9a-fA-F]{6}"))
                custom.put(value.getKey(), Color.parseColor(value.getValue()));
        }
        if (style != null && style.isFullyLoaded()) paintPresets();
        for (Track track : tracks.values()) track.setFocus(track.target.id().equals(selected));
        syncLabels();
        redraw();
    }

    // At most 20 preset slots. Recolouring reuses the same sprite names.
    private void paintPresets() {
        int index = 0;
        for (int color : custom.values()) {
            String name = "preset-" + index++;
            for (boolean direction : new boolean[]{false,true})
                style.addImage(spriteId(name,direction),sprite(color,direction));
        }
    }

    String lineColor(String type,String number) {
        Integer tint = custom.get(type + ":" + number.toUpperCase(java.util.Locale.ROOT));
        return tint == null ? LabTransit.color(type) : String.format(java.util.Locale.ROOT,"#%06x",tint & 0xffffff);
    }

    // Resolve fixes before filtering. Only IDs in this viewport packet survive.
    static List<LabTransit.Vehicle> snapshot(List<LabTransit.Vehicle> previous, List<LabTransit.Vehicle> packet) {
        if (packet == previous || packet.isEmpty()) return packet;
        Map<String, LabTransit.Vehicle> next = new LinkedHashMap<>();
        for (LabTransit.Vehicle row : packet) {
            if (valid(row)) next.merge(row.id(), row, LabVehicles::latest);
        }
        for (LabTransit.Vehicle old : previous) {
            LabTransit.Vehicle row = next.get(old.id());
            if (row != null) next.put(old.id(), latest(old, row));
        }
        return new ArrayList<>(next.values());
    }

    private static LabTransit.Vehicle latest(LabTransit.Vehicle old, LabTransit.Vehicle row) {
        if (row.observedAt() < old.observedAt()) return old;
        // Repeated fixes must not move the marker or restart its animation.
        if (row.observedAt() == old.observedAt() && sameLine(old, row)) return old;
        return row;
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
            if (previous != null && latest(previous.target, vehicle) == previous.target) {
                track = previous;
            } else {
                track = new Track(vehicle, previous, now, Objects.equals(selected, vehicle.id()));
                changed = true;
            }
            next.put(vehicle.id(), track);
        }
        changed |= next.size() != tracks.size();
        tracks = next;
        if (changed) { syncLabels(); redraw(); }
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

    LabTransit.Vehicle hit(MapLibreMap map, PointF screen) {
        Pressed saved = pressed;
        pressed = null;
        if (!layerVisible(map)) return null;
        if (saved != null && saved.source() == source && tracks.containsKey(saved.id())
                && SystemClock.uptimeMillis() - saved.time() <= 800
                && Math.hypot(screen.x - saved.x(), screen.y - saved.y()) <= 8 * density) {
            // A vehicle may travel beyond the hit box before Android delivers
            // the confirmed single tap. Preserve only the original short hit.
            return tracks.get(saved.id()).target;
        }
        Track hit = tracks.get(hitRendered(map, screen));
        return hit == null ? null : hit.target;
    }

    void remember(MapLibreMap map, PointF point) {
        pressed = null;
        if (point == null || !layerVisible(map)) return;
        String id = hitRendered(map, point);
        if (id != null) pressed = new Pressed(id, point.x, point.y, SystemClock.uptimeMillis(), source);
    }

    private boolean layerVisible(MapLibreMap map) {
        if (closed || paused || !inRange || tracks.isEmpty() || style == null || source == null || map.getStyle() != style)
            return false;
        SymbolLayer layer = style.getLayerAs(LAYER_ID);
        double zoom = map.getZoom();
        return layer != null && !"none".equals(layer.getVisibility().getValue())
                && zoom >= layer.getMinZoom() && zoom < layer.getMaxZoom();
    }

    private String hitRendered(MapLibreMap map, PointF screen) {
        String nearest = nearestVisible(map, screen, map.queryRenderedFeatures(screen, BADGES));
        if (nearest != null) return nearest;
        // Android reports the sprite rectangle, including its transparent inset.
        // Use projected centers to distinguish adjacent vehicles on the same street.
        float pad = 6 * density;
        return nearestVisible(map, screen, map.queryRenderedFeatures(new RectF(
            screen.x - pad, screen.y - pad, screen.x + pad, screen.y + pad), LAYER_ID));
    }

    private String nearestVisible(MapLibreMap map, PointF screen, List<Feature> hits) {
        String nearest = null;
        double best = Double.POSITIVE_INFINITY;
        for (Feature hit : hits) {
            if (!hit.hasProperty("vehicleId") || !(hit.geometry() instanceof Point p)) continue;
            String id = hit.getStringProperty("vehicleId");
            if (!tracks.containsKey(id)) continue;
            PointF center = map.getProjection().toScreenLocation(new LatLng(p.latitude(),p.longitude()));
            double distance = Math.hypot(center.x - screen.x, center.y - screen.y);
            if (distance < best) { best = distance; nearest = id; }
        }
        return nearest;
    }

    void setInRange(boolean visible) {
        if (closed || inRange == visible) return;
        inRange = visible;
        pressed = null;
        if (visible) syncLabels();
        redraw();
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
        labels.clear();
        tracks.clear();
        source = null;
        style = null;
    }

    private void redraw() {
        main.removeCallbacks(frame);
        if (!paused && !closed && source != null) draw();
    }

    private void draw() {
        if (paused || !inRange || closed || source == null) return;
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

    private static String spriteId(String type, boolean directional) {
        return "sloi-" + type + (directional ? "-heading" : "-fixed");
    }

    private static String glyphId(String type, boolean light) {
        return "sloi-glyph-" + type + (light ? "-light" : "-dark");
    }

    private Bitmap image(int w,int h) {
        Bitmap bitmap = Bitmap.createBitmap(w * scale, h * scale, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(160 * scale);
        return bitmap;
    }

    private Bitmap glyph(String type,boolean light) {
        Bitmap bitmap = image(ICON_DP,ICON_DP);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale,scale);
        ClassicMapIcons.draw(canvas, "MAP_" + type.toUpperCase(java.util.Locale.ROOT),
                light ? Color.WHITE : 0xff1f2937, 2.4f,2.4f,35.2f);
        return bitmap;
    }

    private Bitmap sprite(int color, boolean directional) {
        Bitmap bitmap = image(ICON_DP,ICON_DP);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale,scale);
        canvas.translate(2.4f,2.4f);
        canvas.scale(.8f,.8f);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        if (directional) {
            Path arrow = new Path();
            arrow.moveTo(22,7);
            arrow.lineTo(33.5f,12.18f);
            arrow.lineTo(22,2);
            arrow.lineTo(10.5f,12.18f);
            arrow.close();
            canvas.drawPath(arrow, paint);
        }
        canvas.drawCircle(22,22,15,paint);
        return bitmap;
    }

    private Bitmap label(String number, int ink) {
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setTextSize(12);
        paint.setTypeface(Typeface.DEFAULT_BOLD);
        paint.setTextAlign(Paint.Align.CENTER);
        int width = Math.min(250,Math.max(16,(int)Math.ceil(paint.measureText(number))+8));
        Bitmap bitmap = image(width,15);
        Canvas canvas = new Canvas(bitmap);
        canvas.scale(scale,scale);
        paint.setColor(Color.WHITE);
        canvas.drawRoundRect(0,0,width,15,3,3,paint);
        paint.setColor(ink);
        canvas.drawText(number,width*.5f,7.5f-(paint.ascent()+paint.descent())*.5f,paint);
        return bitmap;
    }

    // Each route/color shares one bitmap across vehicles and movement frames.
    private void syncLabels() {
        if (!inRange || style == null || !style.isFullyLoaded()) return;
        Set<String> current = new HashSet<>();
        for (Track track : tracks.values()) {
            if (current.add(track.badge) && labels.add(track.badge))
                style.addImage(track.badge,label(track.target.number(),track.tint));
        }
        for (String key : labels) if (!current.contains(key)) style.removeImage(key);
        labels.retainAll(current);
    }

    private final class Track {
        private final LabTransit.Vehicle target;
        private final LabVehicleMotion.Pose from, to;
        private final long start, duration;
        private JsonObject properties;
        private Feature settled;
        private String badge;
        private int tint;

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
            props.addProperty("vehicleId", target.id());
            String sprite = target.type();
            int index = sprite.equals("bus") ? 0 : sprite.equals("tram") ? 1 : 2;
            tint = LABELS[index];
            boolean light = true;
            if (!custom.isEmpty()) {
                String key = sprite + ":" + target.number().toUpperCase(java.util.Locale.ROOT);
                Integer color = custom.get(key);
                if (color != null) {
                    sprite = "preset-" + new ArrayList<>(custom.keySet()).indexOf(key);
                    tint = color;
                    light = color == COLORS[0] || color == COLORS[1] || color == COLORS[2]
                        || color == 0xffe9a300 || Color.luminance(color) <= Math.sqrt(1.05 * .072) - .05;
                }
            }
            badge = "sloi-number-" + tint + "-" + target.number();
            props.addProperty("sprite", spriteId(sprite, LabVehicleMotion.hasBearing(to.bearing())));
            props.addProperty("glyph", glyphId(target.type(), light));
            props.addProperty("badge", badge);
            props.addProperty("badgePriority", focus ? 0 : 1);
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
