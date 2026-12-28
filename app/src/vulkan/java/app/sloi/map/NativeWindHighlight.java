package app.sloi.map;

import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindMotion.STRIDE;
import static app.sloi.map.NativeOutdoorWindMotion.Trail;

/** A single steady streamline through the probe. Chevrons follow the actual
 * integrated travel time, and disappear behind the same walls as the field. */
final class NativeWindHighlight {
    private Trail active;
    private NativeWindViewport.Projection camera;
    private boolean pitched;
    private float[] x, y, ux, uy, fade;
    private long clockId;
    private double origin, changeAt, changePhase;
    private boolean transferring;

    void clear() {
        active = null;
        camera = null;
        origin = 0;
        transferring = false;
    }

    private static double interval(Trail trail, double units) {
        return 84*units / Math.max(.24, Math.min(1.7, trail.path()[trail.anchor()+3]));
    }

    void inherit(NativeWindHighlight source, Result old, Result next, double metres) {
        Trail prior = source.active;
        if (prior == null || old.from() != next.from()) {
            clear();
            return;
        }
        clockId = prior.id();
        changePhase = (metres / old.plan().grid().cell() + source.origin) / interval(prior, old.plan().units());
        changeAt = metres / next.plan().grid().cell();
        transferring = true;
    }

    void draw(NativeWindMesh mesh, Trail trail, NativeWindViewport.Projection projection,
              double units, float density, boolean night, boolean moving, double time, float opacity,
              NativeWindMesh.Pass rendering) {
        double interval = interval(trail, units);
        if (transferring) {
            origin = clockId == trail.id() ? Math.IEEEremainder(changePhase*interval - changeAt, interval) : 0;
            transferring = false;
        } else if (trail != active) origin = 0;
        if (trail != active || camera != projection || pitched != mesh.pitched()) {
            project(mesh, trail, projection, units);
        }
        float[] path = trail.path();
        int n = path.length / STRIDE;
        int surface = night ? 0x0c1728 : 0xffffff;
        for (int pass = 0; rendering != NativeWindMesh.Pass.LIGHT && pass < 2; pass++) {
            boolean connect = false;
            for (int j = 0; j < n; j++) {
                if (fade[j] < 0) { connect = false; continue; }
                int rgb = pass == 0 ? surface : mesh.tint(path[j*STRIDE+3]);
                mesh.stroke(x[j], y[j], ux[j], uy[j], (pass == 0 ? 2.1f : 1f)*density,
                    rgb, opacity*fade[j]*(pass == 0 ? .78f : .85f), connect);
                connect = true;
            }
        }
        if (moving && rendering == NativeWindMesh.Pass.WORLD) return;
        double cursor = moving ? time + origin : .5*interval;
        // Start just before the path instead of iterating from t=0. This also
        // bounds the cost after many hours of running the animation.
        cursor += Math.ceil((trail.start() - cursor) / interval)*interval;
        float lastX = Float.NEGATIVE_INFINITY, lastY = lastX;
        for (int i = 0; cursor < trail.finish() && i < 160; cursor += interval, i++) {
            int a = trail.segment((float)cursor);
            int j = a / STRIDE;
            if (fade[j] < 0 || fade[j+1] < 0) continue;
            float f = (float)((cursor-path[a+2]) / (path[a+STRIDE+2]-path[a+2]));
            float px = x[j]+f*(x[j+1]-x[j]), py = y[j]+f*(y[j+1]-y[j]);
            float dx = x[j+1]-x[j], dy = y[j+1]-y[j];
            float size = (float)Math.sqrt(dx*dx+dy*dy);
            if (size < .01f) continue;
            // Do not stack chevrons in a deceleration zone.
            float separation = (float)Math.hypot(px-lastX, py-lastY) / density;
            if (separation <= 22) continue;
            float alpha = opacity * Math.min(1, (separation-22)/15) * (fade[j]+f*(fade[j+1]-fade[j]));
            if (alpha < .04f) continue;
            lastX = px;
            lastY = py;
            dx /= size;
            dy /= size;
            int color = mesh.tint(path[a+3] + f*(path[a+STRIDE+3]-path[a+3]));
            for (int pass = 0; pass < 2; pass++) {
                for (int side = -1; side <= 1; side += 2) {
                    float tx = dx*.8f - side*dy*.6f, ty = dy*.8f + side*dx*.6f;
                    float r = density*(pass == 0 ? 2 : 1.12f);
                    int rgb = pass == 0 ? surface : color;
                    float length = (pass == 0 ? 8.2f : 7.5f)*density;
                    mesh.stroke(px-length*tx, py-length*ty, tx, ty, r, rgb, alpha, false);
                    mesh.stroke(px, py, tx, ty, r, rgb, alpha, true);
                }
            }
        }
    }

    private void project(NativeWindMesh mesh, Trail trail, NativeWindViewport.Projection view, double units) {
        active = trail;
        camera = view;
        pitched = mesh.pitched();
        float[] path = trail.path();
        int n = path.length / STRIDE;
        if (x == null || x.length < n) {
            x = new float[n]; y = new float[n];
            ux = new float[n]; uy = new float[n]; fade = new float[n];
        }
        // RK2 uses a constant step along arc length. Taper at both ends,
        // including when a wall or stagnation point cuts the line short.
        float step = (float)Math.hypot(path[STRIDE]-path[0], path[STRIDE+1]-path[1]);
        float ramp = Math.max(1, Math.min(.18f*n, (float)(24*units / step)));
        for (int j = 0; j < n; j++) {
            float gx = path[j*STRIDE], gy = path[j*STRIDE+1];
            if (view.depth(gx, gy) < .08 || mesh.covered(gx, gy)) {
                fade[j] = -1;
                continue;
            }
            x[j] = (float)view.x(gx, gy);
            y[j] = (float)view.y(gx, gy);
            fade[j] = Math.min(1, Math.min(j, n-1-j) / ramp);
        }
        for (int j = 0; j < n; j++) {
            if (fade[j] < 0) continue;
            int a = j > 0 && fade[j-1] >= 0 ? j-1 : j;
            int b = j+1 < n && fade[j+1] >= 0 ? j+1 : j;
            float dx = x[b]-x[a], dy = y[b]-y[a];
            float norm = (float)Math.hypot(dx, dy);
            if (norm < .0001f) { fade[j] = -1; continue; }
            ux[j] = dx/norm; uy[j] = dy/norm;
        }
    }
}
