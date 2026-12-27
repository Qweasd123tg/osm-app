package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.*;

public class LabVehicleMotionTest {
    @Test public void smoothsPositionAndHeadingThroughNorth() {
        LabVehicleMotion.Pose a = new LabVehicleMotion.Pose(30, 59, 350);
        LabVehicleMotion.Pose b = new LabVehicleMotion.Pose(30.001, 59, 10);
        long duration = LabVehicleMotion.duration(a, b, 12_000);
        assertEquals(3500, duration);
        LabVehicleMotion.Pose middle = LabVehicleMotion.at(a, b, 100, duration, 1850);
        assertEquals(30.0005, middle.lon(), .000001);
        assertEquals(0, middle.bearing(), .01);
        assertEquals(b, LabVehicleMotion.at(a, b, 100, duration, 5000));
    }

    @Test public void snapsJumpsAndRepeatedOrStaleFixes() {
        LabVehicleMotion.Pose a = new LabVehicleMotion.Pose(30, 59, 0);
        LabVehicleMotion.Pose distant = new LabVehicleMotion.Pose(31, 59, 90);
        assertEquals(0, LabVehicleMotion.duration(a, distant, 5000));
        LabVehicleMotion.Pose b = new LabVehicleMotion.Pose(30.0001, 59, 0);
        assertEquals(0, LabVehicleMotion.duration(a, b, 0));
        assertEquals(0, LabVehicleMotion.duration(a, b, 121_000));
        assertEquals(0, LabVehicleMotion.duration(a, a, 5000));
    }

    @Test public void anUnknownHeadingIsNeverInvented() {
        LabVehicleMotion.Pose a = new LabVehicleMotion.Pose(30, 59, 45);
        LabVehicleMotion.Pose b = new LabVehicleMotion.Pose(30.0001, 59, Double.NaN);
        long duration = LabVehicleMotion.duration(a, b, 5000);
        assertTrue(duration > 0);
        assertTrue(Double.isNaN(LabVehicleMotion.at(a, b, 100, duration, 200).bearing()));
        assertFalse(LabVehicleMotion.hasBearing(-1));
        assertFalse(LabVehicleMotion.hasBearing(360));
    }
}
