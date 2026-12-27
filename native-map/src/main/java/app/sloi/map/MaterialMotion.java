package app.sloi.map;

import android.view.animation.Interpolator;

/**
 * Unit-mass spring responses for Material 3 Expressive. Spatial transforms can
 * overshoot slightly. Opacity, clipping and anchored surfaces must stay bounded.
 * Inputs are elapsed fractions from Android, so animator scale still applies.
 */
final class MaterialMotion {
    private MaterialMotion() {}

    static final Interpolator SPATIAL = spring(380, .8, .36);
    static final Interpolator FAST_SPATIAL = spring(800, .6, .30);
    static final Interpolator EFFECTS = spring(1600, 1, .20);
    static final Interpolator FAST_EFFECTS = spring(3800, 1, .12);
    static final Interpolator SLOW_EFFECTS = spring(800, 1, .30);

    private static Interpolator spring(double stiffness, double damping, double duration) {
        double speed = Math.sqrt(stiffness) * duration;
        double decay = damping * speed;
        double frequency = speed * Math.sqrt(1 - damping * damping);
        return fraction -> {
            if (fraction <= 0) return 0;
            if (fraction >= 1) return 1;
            double t = fraction * decay;
            double response = frequency == 0 ? 1 + t :
                Math.cos(frequency * fraction) + decay / frequency * Math.sin(frequency * fraction);
            return (float) (1 - Math.exp(-t) * response);
        };
    }
}
