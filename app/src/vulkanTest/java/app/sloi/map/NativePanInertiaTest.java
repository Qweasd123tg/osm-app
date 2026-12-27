package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.*;

public class NativePanInertiaTest {
    @Test public void classicDecelerationUsesRecentAppliedPanDeltas() {
        NativePanInertia motion = new NativePanInertia();
        motion.record(100, 12, 16);
        motion.record(120, 12, 16);
        motion.record(140, 12, 16);
        NativePanInertia.Fling fling = motion.release(145);
        assertNotNull(fling);
        // 60 dp over 40 ms, GL JS linearity .3, then deceleration 2500.
        double speed = 60 * .3 / .04;
        double seconds = speed / (2500 * .3);
        double offset = speed * seconds / 2;
        assertEquals(600, fling.duration());
        assertEquals(offset * .6, fling.dx(), 1e-9);
        assertEquals(offset * .8, fling.dy(), 1e-9);
        assertNull(motion.release(145));
    }

    @Test public void capsFastSwipesAndKeepsDirection() {
        NativePanInertia motion = new NativePanInertia();
        motion.record(100, -90, 0);
        motion.record(110, -90, 0);
        NativePanInertia.Fling fling = motion.release(115);
        assertNotNull(fling);
        assertEquals(1867, fling.duration());
        assertEquals(-1400 * (1400 / 750.) / 2, fling.dx(), 1e-9);
        assertEquals(0, fling.dy(), 1e-9);
    }

    @Test public void delayedReleaseAndCancelDoNotFling() {
        NativePanInertia motion = new NativePanInertia();
        motion.record(100, 20, 0);
        motion.record(120, 20, 0);
        assertNull(motion.release(285));
        motion.record(300, 20, 0);
        motion.record(320, 20, 0);
        motion.clear();
        assertNull(motion.release(323));
    }

    @Test public void discardsSamplesOutsideWindowAndHandlesReversals() {
        NativePanInertia motion = new NativePanInertia();
        motion.record(0, 100, 0);
        motion.record(171, 20, 0);
        motion.record(201, -20, 0);
        assertNull(motion.release(203));
        motion.record(211, 10, 0);
        motion.record(211, 10, 0);
        assertNull(motion.release(214));
    }
}
