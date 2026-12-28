package app.sloi.map;

/**
 * Diagnostic mass-consistency projection on a finite-volume grid.
 *
 * The unknown is pressure potential in units of cell width times incident
 * velocity. Each finite-volume equation is multiplied by layer thickness;
 * shared faces then have identical coefficients in both adjacent equations.
 * This gives a symmetric matrix suitable for preconditioned conjugate
 * gradients. The top and sides have open pressure boundaries, the ground
 * and building walls are impermeable. All corrections are face fluxes.
 */
final class NativeOutdoorWindPressure {
    private static final int LEFT = 1, RIGHT = 2, NORTH = 4, SOUTH = 8, LOWER = 16, UPPER = 32;
    private static final double MIN_RESIDUAL = .0015;

    record Quality(int iterations, double initialRms, double residualRms, double maxGroundDivergence) {}
    // Faces are stored per layer, bottom first. Existing ground consumers
    // retain exactly the same arrays and staggered layout.
    record Ground(float[][] eastLevels, float[][] southLevels, Quality quality) {
        float[] eastFaces() { return eastLevels[0]; }
        float[] southFaces() { return southLevels[0]; }
        float[] eastFaces(int level) { return eastLevels[level]; }
        float[] southFaces(int level) { return southLevels[level]; }
    }

    private final int w, h, size, layers, length;
    private final float[] speed, mobility, diagonal, inversePivot, up, thickness;
    private final float[] eastWeight, southWeight, upperWeight;
    private final byte[] neighbours;
    private final double east, south;
    private final float[] residual, direction, product, pressure;
    private double volume;

    NativeOutdoorWindPressure(NativeOutdoorWindSolver.Grid grid, double[] levels,
                              float[] speed, float[] mobility, double east, double south) {
        w = grid.width();
        h = grid.height();
        size = w * h;
        layers = levels.length - 1;
        length = size * layers;
        this.speed = speed;
        this.mobility = mobility;
        this.east = east;
        this.south = south;
        diagonal = new float[length];
        inversePivot = new float[length];
        neighbours = new byte[length];
        eastWeight = new float[length];
        southWeight = new float[length];
        upperWeight = new float[length];
        residual = new float[length];
        direction = new float[length];
        product = new float[length];
        pressure = new float[length];
        thickness = new float[layers];
        up = new float[layers];

        for (int z = 0; z < layers; z++) {
            thickness[z] = (float) (levels[z + 1] - levels[z]);
        }
        double cellSquared = grid.cell() * grid.cell();
        for (int z = 0; z < layers; z++) {
            up[z] = z < layers - 1
                ? (float) (cellSquared / ((thickness[z] + thickness[z + 1]) * .5))
                : (float) (cellSquared / (thickness[z] * .5));
        }
    }

    // The initial wake includes an empirical canopy drag factor. Apply
    // the same positive mobility to the pressure correction, using a
    // harmonic mean on shared faces. This is a weighted mass-consistency
    // projection, reducing corrections through sheltered air while allowing
    // more flow to redistribute through open streets and above roofs.
    private static float harmonic(float a, float b) {
        return 2 * a * b / (a + b);
    }

    private void assemble() throws InterruptedException {
        for (int z = 0; z < layers; z++) {
            cancelled();
            float dz = thickness[z];
            int offset = z * size;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = offset + y * w + x;
                    float local = speed[i];
                    if (local == 0) continue;
                    int mask = 0;
                    float a = 0, horizontal = dz * mobility[i];
                    float left = 0, right = 0, north = 0, bottom = 0;
                    if (x == 0) {
                        left = local;
                        a += 2 * horizontal; // Half-cell distance to open boundary.
                    } else if (speed[i - 1] != 0) {
                        mask |= LEFT;
                        left = (local + speed[i - 1]) * .5f;
                        a += eastWeight[i - 1];
                    }
                    if (x == w - 1) {
                        right = local;
                        a += 2 * horizontal;
                    } else if (speed[i + 1] != 0) {
                        mask |= RIGHT;
                        right = (local + speed[i + 1]) * .5f;
                        a += eastWeight[i] = dz * harmonic(mobility[i], mobility[i + 1]);
                    }
                    if (y == 0) {
                        north = local;
                        a += 2 * horizontal;
                    } else if (speed[i - w] != 0) {
                        mask |= NORTH;
                        north = (local + speed[i - w]) * .5f;
                        a += southWeight[i - w];
                    }
                    if (y == h - 1) {
                        bottom = local;
                        a += 2 * horizontal;
                    } else if (speed[i + w] != 0) {
                        mask |= SOUTH;
                        bottom = (local + speed[i + w]) * .5f;
                        a += southWeight[i] = dz * harmonic(mobility[i], mobility[i + w]);
                    }
                    if (z > 0 && speed[i - size] != 0) {
                        mask |= LOWER;
                        a += upperWeight[i - size];
                    }
                    if (z == layers - 1) {
                        a += up[z] * mobility[i];
                    } else if (speed[i + size] != 0) {
                        mask |= UPPER;
                        a += upperWeight[i] = up[z] * harmonic(mobility[i], mobility[i + size]);
                    }
                    diagonal[i] = a;
                    neighbours[i] = (byte) mask;
                    volume += dz;
                    residual[i] = (float) (dz * (east * (left - right) + south * (north - bottom)));
                    // Block Jacobi with a tridiagonal solve along each
                    // vertical column. The tiny preconditioner-only shift
                    // handles disconnected air pockets with a pressure gauge
                    // freedom, without altering the physical equation.
                    if (a > 0) {
                        double pivot = a + dz * .001;
                        if ((mask & LOWER) != 0) {
                            float c = upperWeight[i - size];
                            pivot -= (double) c * c * inversePivot[i - size];
                        }
                        inversePivot[i] = (float) (1 / Math.max(pivot, dz * .0001));
                    }
                }
            }
        }
    }

    private void apply(float[] x, float[] output) {
        for (int z = 0; z < layers; z++) {
            int end = (z + 1) * size;
            for (int i = z * size; i < end; i++) {
                int mask = neighbours[i];
                float result = diagonal[i] * x[i];
                if ((mask & LEFT) != 0) result -= eastWeight[i - 1] * x[i - 1];
                if ((mask & RIGHT) != 0) result -= eastWeight[i] * x[i + 1];
                if ((mask & NORTH) != 0) result -= southWeight[i - w] * x[i - w];
                if ((mask & SOUTH) != 0) result -= southWeight[i] * x[i + w];
                if ((mask & LOWER) != 0) result -= upperWeight[i - size] * x[i - size];
                if ((mask & UPPER) != 0) result -= upperWeight[i] * x[i + size];
                output[i] = result;
            }
        }
    }

    private void precondition(float[] r, float[] output) {
        for (int z = 0; z < layers; z++) {
            int end = (z + 1) * size;
            for (int i = z * size; i < end; i++) {
                float y = r[i];
                if ((neighbours[i] & LOWER) != 0) y += upperWeight[i - size] * output[i - size];
                output[i] = inversePivot[i] * y;
            }
        }
        for (int z = layers - 2; z >= 0; z--) {
            int end = (z + 1) * size;
            for (int i = z * size; i < end; i++) {
                if ((neighbours[i] & UPPER) != 0) {
                    output[i] += inversePivot[i] * upperWeight[i] * output[i + size];
                }
            }
        }
    }

    private static double dot(float[] a, float[] b) {
        double sum = 0;
        for (int i = 0; i < a.length; i++) sum += (double) a[i] * b[i];
        return sum;
    }

    private double rms(float[] r) {
        double sum = 0;
        for (int z = 0; z < layers; z++) {
            double layer = 0;
            for (int i = z * size; i < (z + 1) * size; i++) layer += (double) r[i] * r[i];
            sum += layer / thickness[z];
        }
        return Math.sqrt(sum / Math.max(1, volume));
    }

    private void resetResidual() {
        // Re-evaluate the physical face divergences periodically so rounding
        // error from PCG updates cannot masquerade as convergence.
        apply(pressure, product);
        for (int z = 0; z < layers; z++) {
            float dz = thickness[z];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = z * size + y * w + x;
                    float local = speed[i];
                    if (local == 0) {
                        residual[i] = 0;
                        continue;
                    }
                    int mask = neighbours[i];
                    double left = x == 0 ? local : (mask & LEFT) != 0 ? .5 * (local + speed[i - 1]) : 0;
                    double right = x == w - 1 ? local : (mask & RIGHT) != 0 ? .5 * (local + speed[i + 1]) : 0;
                    double north = y == 0 ? local : (mask & NORTH) != 0 ? .5 * (local + speed[i - w]) : 0;
                    double bottom = y == h - 1 ? local : (mask & SOUTH) != 0 ? .5 * (local + speed[i + w]) : 0;
                    residual[i] = (float) (dz * (east * (left - right) + south * (north - bottom))) - product[i];
                }
            }
        }
    }

    Ground solve(int iterations) throws InterruptedException {
        assemble();
        double initial = rms(residual), error = initial;
        // The request is a legacy sweep budget. Vertical block conditioning
        // removes the stiffest dimension so a bounded number of CG iterations
        // can spread pressure corrections across many blocks and streets.
        int cap = Math.max(16, Math.min(128, iterations * 4));
        double tolerance = Math.max(MIN_RESIDUAL, Math.min(.006, initial * .035));
        int step = 0;
        if (error > tolerance) {
            precondition(residual, direction);
            double previous = dot(residual, direction);
            for (; step < cap && error > tolerance; step++) {
                cancelled();
                if (!(previous > 1e-16) || !Double.isFinite(previous)) break;
                apply(direction, product);
                double denominator = dot(direction, product);
                if (!(denominator > 1e-16) || !Double.isFinite(denominator)) break;
                double alpha = previous / denominator;
                for (int i = 0; i < length; i++) {
                    pressure[i] += (float) (alpha * direction[i]);
                    residual[i] -= (float) (alpha * product[i]);
                }
                error = rms(residual);
                boolean restart = (step & 31) == 31 || error <= tolerance;
                if (restart) {
                    resetResidual();
                    error = rms(residual);
                    if (error <= tolerance) { step++; break; }
                    precondition(residual, direction);
                    previous = dot(residual, direction);
                } else {
                    precondition(residual, product);
                    double next = dot(residual, product);
                    double beta = next / previous;
                    for (int i = 0; i < length; i++) {
                        direction[i] = (float) (product[i] + beta * direction[i]);
                    }
                    previous = next;
                }
            }
        }
        cancelled();
        resetResidual();
        error = rms(residual);
        return ground(step, initial, error);
    }

    private Ground ground(int step, double initial, double error) throws InterruptedException {
        float[][] eastLevels = new float[layers][(w + 1) * h];
        float[][] southLevels = new float[layers][w * (h + 1)];
        // Reconstruct every horizontal layer from the same final pressure.
        for (int z = 0; z < layers; z++) {
            cancelled();
            int offset = z * size;
            float dz = thickness[z];
            float[] u = eastLevels[z], v = southLevels[z];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int p = y * w + x;
                    int i = offset + p;
                    if (speed[i] == 0) continue;
                    int e = y * (w + 1) + x;
                    if (x == 0) u[e] = (float) (speed[i] * east - 2 * mobility[i] * pressure[i]);
                    if (x == w - 1) u[e + 1] = (float) (speed[i] * east + 2 * mobility[i] * pressure[i]);
                    else if (speed[i + 1] != 0) {
                        u[e + 1] = (float) (.5 * (speed[i] + speed[i + 1]) * east
                            + eastWeight[i] / dz * (pressure[i] - pressure[i + 1]));
                    }
                    if (y == 0) v[p] = (float) (speed[i] * south - 2 * mobility[i] * pressure[i]);
                    if (y == h - 1) v[p + w] = (float) (speed[i] * south + 2 * mobility[i] * pressure[i]);
                    else if (speed[i + w] != 0) {
                        v[p + w] = (float) (.5 * (speed[i] + speed[i + w]) * south
                            + southWeight[i] / dz * (pressure[i] - pressure[i + w]));
                    }
                }
            }
        }
        float[] u = eastLevels[0], v = southLevels[0];
        double maxGround = 0;
        // Measure divergence using the final stored face velocities and the
        // vertical flux through each cell's top, independent of PCG updates.
        // Units are incident-speed multiples per horizontal grid cell.
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p = y * w + x;
                if (speed[p] == 0) continue;
                int e = y * (w + 1) + x;
                double vertical = (neighbours[p] & UPPER) != 0
                    ? upperWeight[p] / thickness[0] * (pressure[p] - pressure[p + size]) : 0;
                double divergence = (double) u[e + 1] - u[e] + v[p + w] - v[p] + vertical;
                maxGround = Math.max(maxGround, Math.abs(divergence));
            }
        }
        return new Ground(eastLevels, southLevels, new Quality(step, initial, error, maxGround));
    }

    private static void cancelled() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
    }
}
