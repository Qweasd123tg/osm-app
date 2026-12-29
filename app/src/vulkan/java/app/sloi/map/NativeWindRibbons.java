package app.sloi.map;

import java.util.HashMap;

import static app.sloi.map.NativeOutdoorWindField.Result;
import static app.sloi.map.NativeOutdoorWindMotion.STRIDE;
import static app.sloi.map.NativeOutdoorWindMotion.Trail;
import static app.sloi.map.NativeWindViewport.Plan;

/** Long streamlines in flow mode. Keep a faint, continuous line on the ground
 * and advect its highlights in travel time. No per-frame geographic queries. */
final class NativeWindRibbons {
    private Trail[] active;
    private NativeWindViewport.Projection camera;
    private boolean pitched;
    private float[] x, y, ux, uy, opacity, phase, ratio;
    private double[] rates;
    private int[] ends;
    private Trail[] timed;
    private double[] origins;

    void clear() {
        active = null;
        camera = null;
        timed = null;
        origins = null;
    }

    static double rate(Trail line, Plan plan) {
        double speed = line.path()[line.anchor()+3];
        return Math.max(.15, Math.min(1.8, speed)) / (84 * plan.units());
    }

    private static double fraction(double value) {
        return value - Math.floor(value);
    }

    double offset(Trail[] lines, int i) {
        return lines == timed ? origins[i] : lines[i].phase();
    }

    /**
     * Preserve the crest at each retained geographical anchor. Applying the
     * new rate retrospectively to all elapsed time would make every line
     * flicker on a grid change, even for an imperceptible change of speed.
     * Called only on a field swap. The incoming and outgoing mesh may coincide.
     */
    void inherit(NativeWindRibbons source, Result old, Result next, double metres) {
        Trail[] before = old.lines(), after = next.lines();
        if (source == this && before == after) return;
        if (before.length == 0 || after.length == 0 || old.from() != next.from()) {
            clear();
            return;
        }
        double elapsed = metres / old.plan().grid().cell();
        var heads = new HashMap<Long, Double>(before.length*2);
        for (int i = 0; i < before.length; i++)
            heads.put(before[i].id(), source.offset(before, i) + elapsed*rate(before[i], old.plan()));
        elapsed = metres / next.plan().grid().cell();
        timed = after;
        origins = new double[after.length];
        for (int i = 0; i < after.length; i++) {
            Double head = heads.get(after[i].id());
            origins[i] = head == null ? after[i].phase() : fraction(head - elapsed*rate(after[i], next.plan()));
        }
    }

    void draw(NativeWindMesh mesh, Trail[] lines, NativeWindViewport.Projection projection,
              NativeWindViewport view, NativeWindViewport.Plan plan, float density,
              double time, float alpha, NativeWindMesh.Pass pass) {
        if (active != lines || camera != projection || mesh.pitched() != pitched)
            project(mesh, lines, projection, view, plan, density);
        int start = 0;
        for (int j = 0; j < lines.length; j++) {
            float head = (float) fraction(time * rates[j] + offset(lines, j));
            boolean join = false;
            int end = ends[j];
            for (int i = start; i < end; i++) {
                if (opacity[i] < 0) { join = false; continue; }
                float elapsed = head - phase[i];
                if (elapsed < 0) elapsed += 1;
                // A short, softened leading edge and a longer, tapered wake.
                float light = elapsed <= .05f ? 20 * elapsed : Math.max(0, 1 - 2.3f * (elapsed-.05f));
                float radius = density * (.42f + .68f * light);
                float strength = alpha * opacity[i] * (.20f + .76f * light * light);
                if (pass == NativeWindMesh.Pass.WORLD) {
                    radius = Math.max(.78f, density * .67f);
                    strength = alpha * opacity[i] * .34f;
                } else if (pass == NativeWindMesh.Pass.LIGHT) {
                    strength = alpha * opacity[i] * (.90f * light * light);
                    if (strength < .004f) { join = false; continue; }
                }
                mesh.stroke(x[i], y[i], ux[i], uy[i], radius, mesh.tint(ratio[i]), strength, join);
                join = true;
            }
            start = end;
        }
    }

    private void project(NativeWindMesh mesh, Trail[] lines, NativeWindViewport.Projection projection,
                         NativeWindViewport view, NativeWindViewport.Plan plan, float density) {
        active = lines;
        camera = projection;
        pitched = mesh.pitched();
        int n = 0;
        for (Trail line : lines) n += line.path().length / STRIDE;
        if (x == null || x.length < n) {
            x = new float[n]; y = new float[n]; ux = new float[n]; uy = new float[n];
            opacity = new float[n]; phase = new float[n]; ratio = new float[n];
        }
        if (ends == null || ends.length < lines.length) {
            ends = new int[lines.length];
            rates = new double[lines.length];
        }
        int count = 0;
        double units = plan.units();
        double margin = 12 * density;
        var g = plan.grid();
        for (int j = 0; j < lines.length; j++) {
            float[] path = lines[j].path();
            int before = count;
            int vertices = path.length / STRIDE;
            float step = (float)Math.hypot(path[STRIDE]-path[0], path[STRIDE+1]-path[1]);
            float ramp = Math.max(1, Math.min(vertices * .22f, (float)(21 * units / step)));
            // Period is constant along the line. At slow locations the moving
            // crests compress, just as two parcels released at a fixed interval.
            double rate = rate(lines[j], plan);
            rates[j] = rate;
            boolean gap = true;
            for (int i = 0; i < vertices; i++) {
                int p = i * STRIDE;
                float gx = path[p], gy = path[p+1];
                double depth = camera.depth(gx, gy);
                double px = camera.x(gx, gy), py = camera.y(gx, gy);
                if (depth <= .08 || px < -margin || py < -margin || px > view.width+margin
                        || py > view.height+margin || !mesh.hasDirection(path[p+3])
                        || mesh.covered(gx, gy)) {
                    if (!gap) opacity[count++] = -1;
                    gap = true;
                    continue;
                }
                x[count] = (float) px;
                y[count] = (float) py;
                double t = path[p+2] * rate;
                phase[count] = (float)(t-Math.floor(t));
                ratio[count] = path[p+3];
                float edge = Math.min(Math.min(gx, g.width()-gx), Math.min(gy, g.height()-gy));
                float fade = Math.min(1, Math.min(i, vertices-1-i)/ramp) * Math.min(1, edge/6);
                opacity[count] = (float)(fade / Math.max(1, depth*.82));
                count++;
                gap = false;
            }
            ends[j] = count;
            for (int k = before; k < count; k++) {
                if (opacity[k] < 0) continue;
                int a = k > before && opacity[k-1] >= 0 ? k-1 : k;
                int b = k+1 < count && opacity[k+1] >= 0 ? k+1 : k;
                float dx = x[b]-x[a], dy = y[b]-y[a];
                float d = (float)Math.sqrt(dx*dx + dy*dy);
                if (d < .0001f) { opacity[k] = -1; continue; }
                ux[k] = dx/d;
                uy[k] = dy/d;
            }
        }
    }
}
