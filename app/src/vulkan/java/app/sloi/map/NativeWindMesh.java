package app.sloi.map;

import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindMotion.STRIDE;
import static app.sloi.map.NativeOutdoorWindMotion.Trail;
import static app.sloi.map.NativeOutdoorWindSolver.Grid;

/**
 * Packs visible streamlets into a few indexed triangle meshes. Vertex colors carry the
 * local velocity and a soft edge. All scratch buffers are reused between frames.
 */
final class NativeWindMesh {
    enum Mode { FLOW, SPEED, ARROWS }
    /** WORLD is rendered once into a georeferenced MapLibre texture.
     * LIGHT only draws the travelling highlights over its fixed paths. */
    enum Pass { FULL, WORLD, LIGHT }
    interface Sink {
        void draw(float[] xy, int count, int[] rgba, short[] indices, int length);
    }

    private static final int CAPACITY = 16384;
    private static final int STRIP = 4;
    private final float[] points = new float[CAPACITY * 2];
    private final int[] colors = new int[CAPACITY * 2]; // API 26 checks against the float count
    private final short[] indices = new short[CAPACITY / STRIP * 18];
    private int count, indexCount;
    private final float[] clipX = new float[144], clipY = new float[144];
    private final float[] clipAlpha = new float[144], clipSpeed = new float[144];
    private Result result;
    private Reading reading;
    private NativeWindViewport viewport;
    private NativeWindViewport.Projection projection;
    private double targetX, targetY, viewX, viewY, height;
    private boolean pitched, night;
    private float density, scale;
    private double spacing;
    private Sink sink;
    private int length;
    private float alpha;
    private double now;
    private Mode mode;
    private boolean moving;
    private byte[] cover;
    private int coverWidth, coverHeight;
    private final int[] palette = new int[193];
    private final NativeWindSeparation separation = new NativeWindSeparation();
    private final NativeWindHighlight highlight = new NativeWindHighlight();
    private final NativeWindRibbons ribbons = new NativeWindRibbons();

    static int color(double ratio, boolean night) {
        // Match the 0..2 × open-wind ramp in the inspector.
        int slow = night ? 0x319b9d : 0x00676e;
        int teal = night ? 0x57e1da : 0x00989c;
        int blue = night ? 0x95c0ff : 0x175ed5;
        int amber = night ? 0xffc071 : 0xdb5a0c;
        int fast = night ? 0xff916f : 0xc43c25;
        return ratio <= 0 ? slow : ratio < .5 ? blend(slow, teal, 2 * ratio)
            : ratio < 1 ? blend(teal, blue, 2 * (ratio - .5))
            : ratio < 1.24 ? blend(blue, amber, (ratio - 1) / .24)
            : ratio < 1.8 ? blend(amber, fast, (ratio - 1.24) / .56) : fast;
    }

    private static int blend(int a, int b, double f) {
        int red = (int) ((a >> 16) * (1-f) + (b >> 16) * f + .5);
        int green = (int) (((a >> 8) & 255) * (1-f) + ((b >> 8) & 255) * f + .5);
        int blue = (int) ((a & 255) * (1-f) + (b & 255) * f + .5);
        return red << 16 | green << 8 | blue;
    }

    private static float smooth(double a, double b, double x) {
        double t = Math.max(0, Math.min(1, (x - a) / (b - a)));
        return (float) (t * t * (3 - 2*t));
    }

    NativeWindMesh() { theme(false); }

    void inherit(NativeWindMesh outgoing, Result before, Result after, double metres) {
        ribbons.inherit(outgoing.ribbons, before, after, metres);
        highlight.inherit(outgoing.highlight, before, after, metres);
    }

    private void theme(boolean dark) {
        night = dark;
        for (int i = 0; i < palette.length; i++) palette[i] = color(i / 96., dark);
    }

    void clear() {
        result = null;
        reading = null;
        viewport = null;
        projection = null;
        cover = null;
        sink = null;
        highlight.clear();
        ribbons.clear();
        count = indexCount = 0;
    }

    boolean hasDirection(float ratio) { return reading.hasDirection(result.level(), ratio); }

    private void camera(Result data, NativeWindViewport view, boolean volumes, Reading wind) {
        boolean occlusion = volumes && view.tilt >= 1 && data.local();
        // Projected ribbons cache gaps at sites without a reliable direction.
        if (data == result && viewport == view && pitched == occlusion && reading.speed() == wind.speed()) return;
        reading = wind;
        boolean sameField = result == data;
        result = data;
        viewport = view;
        Grid grid = data.plan().grid();
        projection = view.projection(grid);
        scale = (float)(grid.cell() / view.metresPerDp);
        spacing = 512 * Math.pow(2, view.zoom) / NativeOutdoorWindMotion.cells(data.plan());
        pitched = occlusion;
        if (pitched) {
            // MapLibre's default vertical field of view has a focal length of 1.5 viewport heights.
            double tilt = Math.toRadians(view.tilt), b = Math.toRadians(view.bearing);
            height = Math.max(2, 1.5 * view.height / density * view.metresPerDp * Math.cos(tilt));
            targetX = grid.x(view.lon);
            targetY = grid.y(view.lat);
            viewX = -Math.sin(b) * Math.tan(tilt) / grid.cell();
            viewY = Math.cos(b) * Math.tan(tilt) / grid.cell();
            coverWidth = grid.width() * 2;
            coverHeight = grid.height() * 2;
            if (!sameField || cover == null || cover.length < coverWidth * coverHeight)
                cover = new byte[coverWidth * coverHeight];
            else java.util.Arrays.fill(cover, (byte)0);
        }
    }

    /** No JNI or map queries here. The ground transform changes only when the camera moves. */
    void draw(Result data, NativeWindViewport view, Reading reading, Mode mode, boolean volumes,
              float density, boolean dark, boolean moving, double metres, float opacity, Sink sink) {
        draw(data, view, reading, mode, volumes, density, dark, moving, metres, opacity, sink, null);
    }

    void draw(Result data, NativeWindViewport view, Reading reading, Mode mode, boolean volumes,
              float density, boolean dark, boolean moving, double metres, float opacity, Sink sink,
              Trail selected) {
        draw(data, view, reading, mode, volumes, density, dark, moving, metres, opacity, sink, selected, Pass.FULL);
    }

    void draw(Result data, NativeWindViewport view, Reading reading, Mode mode, boolean volumes,
              float density, boolean dark, boolean moving, double metres, float opacity, Sink sink,
              Trail selected, Pass pass) {
        if (reading.calm() || opacity <= 0 || !data.hasPaths() && selected == null) return;
        // Direction symbols are measurements at fixed sites. Only particles
        // and light on the curves should travel with simulation time.
        moving &= mode != Mode.ARROWS;
        this.density = density;
        this.sink = sink;
        this.mode = mode;
        this.moving = moving;
        if (night != dark) theme(dark);
        camera(data, view, volumes, reading);
        if (selected != null && !hasDirection(selected.path()[selected.anchor() + 3])) selected = null;
        now = metres / data.plan().grid().cell();
        boolean arrow = mode == Mode.ARROWS || !moving;
        double desired = arrow ? 37 : mode == Mode.SPEED ? 29 : 23;
        double brightness = (mode == Mode.SPEED ? .84 : .94) * (selected == null ? 1 : .70);
        double seedFraction = Math.min(1, spacing * spacing / (desired * desired));
        try {
            if ((mode == Mode.FLOW && moving || data.trails().length == 0) && data.lines().length > 0) {
                ribbons.draw(this, data.lines(), projection, view, data.plan(), density, moving ? now : 0,
                    (float)brightness * opacity, pass);
            } else {
                ribbons.clear();
                separation.begin(view.width, view.height, density, arrow);
                for (Trail trail : data.trails()) {
                    if (trail.density() > seedFraction + .075) continue;
                    alpha = (float) brightness * (1 - smooth(seedFraction - .075, seedFraction + .075, trail.density()));
                    build(trail, opacity, pass);
                }
            }
            if (selected != null) {
                flush();
                highlight.draw(this, selected, projection, data.plan().units(), density, night,
                    moving, now, opacity, pass);
            } else {
                highlight.clear();
            }
            flush();
        } finally {
            count = indexCount = 0;
            this.sink = null;
        }
    }

    private void build(Trail trail, float opacity, Pass pass) {
        float[] path = trail.path();
        boolean arrow = mode == Mode.ARROWS || !moving;
        // Time is interpolated from the solved local velocity. Keep the arrow glyph
        // readable even when little air reaches a sheltered yard. Its length is a
        // visual cue only and does not determine how far its head moves per second.
        int anchor = trail.anchor();
        if (!hasDirection(path[anchor + 3])) return;
        float strength = Math.max(.09f, Math.min(2f, path[anchor + 3]));
        float zoom = scale;
        if (pitched) {
            double z = projection.depth(path[anchor], path[anchor+1]);
            zoom /= (float) Math.max(.80, Math.min(1.92, z));
        }
        float units = (float) result.plan().units();
        float size = arrow ? (13 + 8 * (float)Math.sqrt(strength)) / strength : 7 / strength + 25;
        float low = trail.start(), high = trail.finish();
        if (arrow) {
            float span = 21 * units / strength;
            low = Math.max(low, -span);
            high = Math.min(high, span);
        }
        // The simulation clock is entirely in world units. Changing the projected
        // glyph size must never change the period (and with it all prior motion).
        float cycleTail = Math.min(size * units, high - low);
        float tail = Math.min(size / zoom, high - low);
        if (!(tail > 0)) return;
        float begin, end;
        if (moving && pass == Pass.WORLD) {
            // MapLibre moves the faint track with the map. The LIGHT pass
            // adds the travelling particle at the current camera position.
            begin = low;
            end = high;
            alpha *= .31f;
        } else if (moving) {
            float head = trail.head(now, cycleTail, low, high);
            begin = Math.max(low, head - tail);
            end = Math.min(high, head);
            alpha *= smooth(0, .60, (end - begin) / tail)
                * smooth(0, .40, (high + cycleTail - head) / cycleTail);
            if (alpha < .025f) return;
        } else {
            float middle = Math.max(low + tail * .5f, Math.min(0, high - tail * .5f));
            begin = Math.max(low, middle - tail * .5f);
            end = Math.min(high, middle + tail * .5f);
        }
        if (end <= begin) return;
        int i = trail.segment(begin);
        int last = trail.segment(end);
        float middle = (begin + end) * .5f;
        int centre = trail.segment(middle);
        float f = (middle - path[centre+2]) / (path[centre+STRIDE+2] - path[centre+2]);
        float gx = path[centre] + f * (path[centre+STRIDE] - path[centre]);
        float gy = path[centre+1] + f * (path[centre+STRIDE+1] - path[centre+1]);
        double depth = projection.depth(gx, gy);
        if (depth <= .08) return;
        double cx = projection.x(gx, gy), cy = projection.y(gx, gy);
        double space = Math.min(210 * density, 85 * density / depth);
        if (cx < -space || cy < -space || cx > viewport.width + space || cy > viewport.height + space) return;
        // Avoid an opaque band at the horizon. Do not alter speed as the map tilts.
        alpha *= .34f + .66f * (1 - smooth(1.25, 2.75, depth));
        Grid grid = result.plan().grid();
        alpha *= smooth(1, 9, Math.min(Math.min(gx, grid.width()-gx), Math.min(gy, grid.height()-gy)));
        if (alpha < .025f) return;
        double sx = projection.x(path[centre+STRIDE], path[centre+STRIDE+1]);
        double sy = projection.y(path[centre+STRIDE], path[centre+STRIDE+1]);
        alpha *= separation.opacity(cx, cy, sx - projection.x(path[centre], path[centre+1]),
            sy - projection.y(path[centre], path[centre+1]));
        if (alpha < .025f) return;
        float coverage = alpha;
        alpha *= opacity;
        int before = count;
        length = 0;
        position(path, i, begin, 0);
        for (int j = i + STRIDE; j <= last; j += STRIDE) {
            point(path[j], path[j + 1], path[j + 3], (path[j + 2] - begin) / (end - begin));
        }
        position(path, last, end, 1);
        emit(arrow);
        if (before != count) separation.add(cx, cy, coverage);
    }

    private void position(float[] p, int i, float time, float age) {
        float t = (time - p[i+2]) / (p[i+STRIDE+2] - p[i+2]);
        point(p[i] + (p[i+STRIDE] - p[i]) * t,
            p[i+1] + (p[i+STRIDE+1] - p[i+1]) * t,
            p[i+3] + (p[i+STRIDE+3] - p[i+3]) * t, age);
    }

    boolean pitched() { return pitched; }

    boolean covered(float x, float y) {
        if (!pitched) return false;
        int col = (int)(2 * x), row = (int)(2 * y);
        if (col < 0 || row < 0 || col >= coverWidth || row >= coverHeight) return true;
        int i = row * coverWidth + col;
        if (cover[i] == 0) {
            double a = (col + .5) * .5, b = (row + .5) * .5;
            cover[i] = (byte) (result.walls().occluded(a, b, viewX + (targetX - a) / height,
                viewY + (targetY - b) / height) ? 2 : 1);
        }
        return cover[i] == 2;
    }

    private void point(float x, float y, float speed, float age) {
        if (projection.depth(x, y) < .07 || pitched && covered(x, y)) {
            emit(false);
            return;
        }
        float px = (float) projection.x(x, y), py = (float) projection.y(x, y);
        if (length > 0) {
            float dx = px - clipX[length-1], dy = py - clipY[length-1];
            if (dx*dx + dy*dy < .04f) return;
        }
        clipX[length] = px;
        clipY[length] = py;
        clipSpeed[length] = speed;
        clipAlpha[length] = age;
        length++;
    }

    private void emit(boolean arrow) {
        int n = length;
        length = 0;
        if (n < 2) return;
        float dx = clipX[n-1] - clipX[0], dy = clipY[n-1] - clipY[0];
        float pixels = (float) Math.sqrt(dx*dx + dy*dy);
        if (pixels < (arrow ? 3.6 : 1.6) * density) return;
        float opacity = alpha * (.34f + .66f * smooth(0, 7*density, pixels));
        if (count + (n + 4) * STRIP > CAPACITY) flush();
        float ux = 0, uy = 0;
        int color = 0;
        for (int j = 0; j < n; j++) {
            int next = Math.min(j+1, n-1), previous = Math.max(0, j-1);
            dx = clipX[next] - clipX[previous];
            dy = clipY[next] - clipY[previous];
            double norm = Math.sqrt(dx*dx + dy*dy);
            if (norm < .0001) return;
            ux = (float)(dx / norm);
            uy = (float)(dy / norm);
            float fade = clipAlpha[j];
            float brightness = arrow ? .55f + .45f*fade : .03f + .97f*fade;
            float radius = density * (arrow ? .88f : .26f + .68f*fade);
            int rgb = tint(clipSpeed[j]);
            color = rgb | Math.round(255 * opacity * brightness) << 24;
            row(clipX[j], clipY[j], ux, uy, radius, color, j > 0);
        }
        if (arrow && pixels > 5 * density && clipAlpha[n-1] >= .97f) {
            float x = clipX[n-1], y = clipY[n-1];
            float head = Math.min(pixels * .33f, 5.4f * density);
            float r = .8f * density;
            for (int sign = -1; sign <= 1; sign += 2) {
                float hx = ux*.8479983f - sign*uy*.5299989f, hy = uy*.8479983f + sign*ux*.5299989f;
                row(x-hx*head, y-hy*head, hx, hy, r*.78f, color, false);
                row(x, y, hx, hy, r, color, true);
            }
        }
    }

    private void row(float x, float y, float ux, float uy, float r, int color, boolean connect) {
        if (count + STRIP > CAPACITY) {
            flush();
            if (connect) {
                System.arraycopy(points, (CAPACITY-STRIP)*2, points, 0, STRIP*2);
                System.arraycopy(colors, CAPACITY-STRIP, colors, 0, STRIP);
                count = STRIP;
            }
        }
        int base = count;
        float inner = Math.max(.02f, r - .53f), outer = r + .56f;
        int edge = color & 0xffffff;
        vertex(x - outer*uy, y + outer*ux, edge);
        vertex(x - inner*uy, y + inner*ux, color);
        vertex(x + inner*uy, y - inner*ux, color);
        vertex(x + outer*uy, y - outer*ux, edge);
        if (connect) for (int i = base; i < base+3; i++) {
            indices[indexCount++] = (short) (i-4);
            indices[indexCount++] = (short) (i-3);
            indices[indexCount++] = (short) i;
            indices[indexCount++] = (short) i;
            indices[indexCount++] = (short) (i-3);
            indices[indexCount++] = (short) (i+1);
        }
    }

    void stroke(float x, float y, float ux, float uy, float radius, int rgb, float opacity, boolean join) {
        row(x, y, ux, uy, radius, rgb | Math.round(255 * opacity) << 24, join);
    }

    int tint(float speed) { return palette[Math.max(0, Math.min(palette.length - 1, Math.round(speed * 96)))]; }

    private void vertex(float x, float y, int color) {
        points[count*2] = x;
        points[count*2+1] = y;
        colors[count++] = color;
    }

    private void flush() {
        if (indexCount != 0) sink.draw(points, count*2, colors, indices, indexCount);
        count = indexCount = 0;
    }
}
