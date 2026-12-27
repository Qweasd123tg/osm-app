package app.sloi.map;

import static org.junit.Assert.*;

import org.junit.Test;

public class FrameMeterTest {
    @Test public void excludesWarmupAndPausesAndUsesElapsedTime() {
        FrameMeter meter = new FrameMeter();
        meter.frame(30);
        meter.start();
        meter.frame(1);
        meter.frame(100);
        meter.frame(Double.NaN);
        meter.frame(0);
        meter.frame(100);
        meter.stop();
        meter.frame(2);
        meter.start();
        meter.frame(2);
        meter.frame(25);
        meter.stop();
        FrameMeter.Result r = meter.result();
        assertEquals(3, r.intervals());
        assertEquals(50, r.fps(), .001);
        assertEquals(60, r.durationMs(), .001);
        assertEquals(10, r.medianMs(), .001);
        assertEquals(40, r.p95Ms(), .001);
        meter.clear();
        assertThrows(IllegalStateException.class, meter::result);
    }

    @Test public void includesSlowFramesAndHandlesHighRefreshRates() {
        FrameMeter meter = new FrameMeter();
        meter.start();
        meter.frame(10);
        for (int i = 0; i < 1000; i++) {
            meter.frame(i < 940 ? 125 : 25);
        }
        meter.stop();
        assertEquals(1000, meter.result().intervals());
        assertEquals(40, meter.result().p95Ms(), .001);
    }
}
