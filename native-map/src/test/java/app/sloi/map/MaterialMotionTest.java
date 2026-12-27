package app.sloi.map;

import android.view.animation.Interpolator;
import org.junit.Test;
import static org.junit.Assert.*;

public class MaterialMotionTest {
    @Test public void effectsNeverBounceOrReverse() {
        for (Interpolator effect : new Interpolator[] { MaterialMotion.EFFECTS,
                MaterialMotion.FAST_EFFECTS, MaterialMotion.SLOW_EFFECTS }) {
            float previous = effect.getInterpolation(0);
            assertEquals(0, previous, 0);
            for (int i = 1; i <= 100; i++) {
                float value = effect.getInterpolation(i / 100f);
                assertTrue(value >= previous && value <= 1);
                previous = value;
            }
            assertEquals(1, previous, 0);
        }
    }

    @Test public void spatialOvershootIsBoundedAndSettlesExactly() {
        for (Interpolator spec : new Interpolator[] {MaterialMotion.SPATIAL, MaterialMotion.FAST_SPATIAL}) {
            float peak = 0;
            for (int i = 0; i < 100; i++) peak = Math.max(peak, spec.getInterpolation(i / 100f));
            assertTrue(peak > 1 && peak < 1.10);
            assertEquals(1, spec.getInterpolation(.99f), .011);
            assertEquals(0, spec.getInterpolation(0), 0);
            assertEquals(1, spec.getInterpolation(1), 0);
        }
    }
}
