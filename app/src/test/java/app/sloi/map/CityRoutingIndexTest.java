package app.sloi.map;

import static org.junit.Assert.*;

import app.sloi.map.CityRoutingIndex.Barriers;
import app.sloi.map.CityRoutingIndex.Costs;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.locationtech.jts.io.ByteOrderValues;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.io.WKTReader;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class CityRoutingIndexTest {
    @Rule public TemporaryFolder files = new TemporaryFolder();

    private static Costs ordinary(int wf, int wb, int cf, int cb) {
        return new Costs(wf, wb, cf, cb, false);
    }

    private static Costs way(String type, String tags) {
        return CityRoutingIndex.costs(type, CityPackStore.parseHstore(tags));
    }

    @Test public void skipsTimedGatesAndPassagesButKeepsAlwaysOpenAccess() {
        assertEquals(3, CityRoutingIndex.blocked("gate", CityPackStore.parseHstore("opening_hours=>09:00-21:00")));
        assertEquals(0, CityRoutingIndex.blocked("gate", CityPackStore.parseHstore("opening_hours=>24/7")));
        assertNull(way("footway", "opening_hours=>off"));
        assertNull(way("service", "\"opening_hours\"=>\"Mo-Sa 10:00-22:00; Su 10:00-21:00\""));
        assertEquals(ordinary(100, 100, 0, 0), way("footway", "opening_hours=>24/7"));
    }

    @Test public void publicModesOverrideBroaderAccessButNotPhysicalExclusions() {
        assertEquals(ordinary(125, 125, 0, 0), way("service", "\"access\"=>\"private\",\"foot\"=>\"yes\""));
        assertEquals(ordinary(125, 125, 0, 0), way("service", "vehicle=>no"));
        assertEquals(ordinary(125, 125, 130, 130), way("service", "motor_vehicle=>no"));
        assertEquals(ordinary(0, 0, 100, 100), way("service", "access=>no,vehicle=>no,bicycle=>designated"));
        assertNull(way("service", "foot=>use_sidepath,bicycle=>dismount"));
        for (String value : new String[]{"private", "permit", "customers", "destination", "no"})
            assertNull(way("residential", "access=>" + value));
        for (String type : new String[]{"yes", "motorway", "motorway_link", "trunk", "trunk_link",
                "construction", "proposed", "corridor", "raceway", "elevator", "road"})
            assertNull(type, way(type, "foot=>yes,bicycle=>yes"));
        for (String tags : new String[]{"area=>yes", "seasonal=>winter", "indoor=>yes", "construction=>yes",
                "access:conditional=>no", "attraction=>roller_coaster", "smoothness=>impassable"})
            assertNull(tags, way("path", tags));
    }

    @Test public void directionalTagsAreAppliedPerModeAndNeverGrantAccess() {
        assertEquals(ordinary(135, 135, 120, 0), way("residential", "oneway=>yes"));
        assertEquals(ordinary(135, 135, 0, 120), way("residential", "oneway=>-1"));
        assertEquals(ordinary(135, 135, 120, 0), way("residential", "junction=>roundabout"));
        assertEquals(ordinary(135, 135, 120, 120), way("residential", "junction=>roundabout,oneway:bicycle=>no"));
        assertEquals(ordinary(135, 0, 0, 120), way("residential", "oneway:foot=>yes,oneway:bicycle=>-1"));
        assertEquals(ordinary(0, 135, 120, 0), way("residential", "foot:forward=>no,vehicle:backward=>no"));
        assertEquals(ordinary(135, 135, 0, 0), way("residential", "oneway=>reversible"));
        assertNull(way("residential", "access=>private,oneway:bicycle=>no"));
    }

    @Test public void sidewalksAndBikewaysHaveDistinctPreferencesAndPermissions() {
        assertEquals(ordinary(100, 100, 0, 0), way("footway", "footway=>sidewalk"));
        assertEquals(ordinary(100, 100, 100, 100), way("footway", "bicycle=>designated"));
        assertEquals(ordinary(0, 0, 100, 100), way("cycleway", ""));
        assertEquals(ordinary(105, 105, 100, 100), way("cycleway", "foot=>yes"));
        assertEquals(0, way("steps", "bicycle=>yes").cycleForward());
        assertTrue(way("primary", "").cycleForward() > way("cycleway", "").cycleForward());
        assertTrue(way("primary", "").walkForward() > way("footway", "").walkForward());
        assertNull(way("footway", "layer=>-5,tunnel=>yes"));
        assertNotNull(way("footway", "layer=>-1,tunnel=>yes"));
        assertNotNull(way("steps", "layer=>-2,tunnel=>yes"));
        assertNull(way("footway", "\"access:conditional\"=>\"no @ (Apr-Nov 2:00-2:55,3:35-4:55)\""));
    }

    @Test public void drawbridgeSpansAndRecognizedNightClosuresAreFlagged() throws Exception {
        assertTrue(way("primary", "bridge=>movable").drawbridge());
        assertTrue(way("footway", "bridge=>yes,bridge:movable=>bascule").drawbridge());
        assertFalse(way("footway", "bridge=>yes,bridge:movable=>no").drawbridge());
        String closure = "\"access:conditional\"=>\"no @ (Apr-Nov 02:00-02:55, 3:35-4:55)\"";
        assertNull(way("footway", closure));
        assertNull(way("footway", "bridge=>yes,access=>private," + closure));
        assertNull(way("footway", "bridge=>yes," + closure.replace("4:55", "6:01")));
        assertNull(way("footway", "bridge=>yes," + closure.replace("3:35", "2:50")));
        assertNull(way("footway", "bridge=>yes," + closure.replace("Apr-Nov", "Jan-Dec")));
        assertNull(way("footway", "bridge=>yes," + closure.replace("no @", "private @")));
        assertNull(way("footway", "bridge=>yes," + closure.replace("4:55)", "4:55); no @ Su")));
        assertEquals(new Costs(0, 0, 205, 0, true), way("primary",
                "bridge=>movable,foot=>no,oneway=>yes,\"access:conditional\"=>\"no @ (Apr-Nov 1:20-04:50)\""));
        File out = files.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(out)) {
            Barriers barriers = new Barriers(0);
            CityRoutingIndex.addLine(gpkg("LINESTRING (30.30 60,30.31 60)", true),
                    way("footway", "bridge=>yes," + closure), CityPackStore.PETERSBURG_BOUNDS, barriers, b);
            CityRoutingIndex.addLine(gpkg("LINESTRING (30.31 60,30.32 60)", false),
                    way("footway", "bridge=>yes"), CityPackStore.PETERSBURG_BOUNDS, barriers, b);
            assertEquals(3, b.finish());
        }
        try (StreetGraph g = new StreetGraph(out)) {
            assertEquals(4, g.start(g.vertices()));
            for (int i = 0; i < g.vertices(); i++) {
                for (int arc = g.start(i); arc < g.start(i + 1); arc++) {
                    assertEquals(i != 2 && g.target(arc) != 2, g.drawbridge(arc));
                }
            }
        }
    }

    private static byte[] gpkg(String text, boolean envelope) throws Exception {
        int offset = envelope ? 40 : 8;
        byte[] wkb = new WKBWriter(2, envelope ? ByteOrderValues.LITTLE_ENDIAN : ByteOrderValues.BIG_ENDIAN)
                .write(new WKTReader().read(text));
        ByteBuffer data = ByteBuffer.allocate(offset + wkb.length).order(ByteOrder.LITTLE_ENDIAN);
        data.put((byte) 'G').put((byte) 'P').put((byte) 0).put((byte) (envelope ? 3 : 1)).putInt(4326);
        data.position(offset);
        data.put(wkb);
        return data.array();
    }

    @Test public void exactBarrierVerticesBlockBothAdjacentEdgesForRestrictedModesOnly() throws Exception {
        Barriers barriers = new Barriers(2);
        barriers.add(gpkg("POINT (30.305 60)", true),
                CityRoutingIndex.blocked("gate", CityPackStore.parseHstore("locked=>yes")));
        barriers.add(gpkg("POINT (30.302 60)", false),
                CityRoutingIndex.blocked("gate", CityPackStore.parseHstore("access=>private,foot=>yes")));
        barriers.sort();
        assertEquals(0, barriers.mask(303020001, 600000000));
        assertEquals(0, CityRoutingIndex.blocked("bollard", CityPackStore.parseHstore("motor_vehicle=>no")));
        assertEquals(3, CityRoutingIndex.blocked("wall", CityPackStore.parseHstore(null)));
        File out = files.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(out)) {
            CityRoutingIndex.addLine(gpkg("LINESTRING (30.301 60,30.302 60,30.303 60,30.304 60,30.305 60,30.306 60)", true),
                    way("residential", "oneway=>yes"), CityPackStore.PETERSBURG_BOUNDS, barriers, b);
            assertEquals(4, b.finish());
        }
        try (StreetGraph g = new StreetGraph(out)) {
            assertEquals(6, g.start(g.vertices()));
            int bikes = 0;
            for (int arc = 0; arc < 6; arc++) {
                assertTrue(g.cost(arc, false) > 0);
                if (g.cost(arc, true) > 0) {
                    assertEquals(303040000, g.lonE7(g.target(arc)));
                    bikes++;
                }
            }
            assertEquals(1, bikes);
        }
    }

    @Test public void noJunctionAtGeometricCrossingOrShortcutAcrossMissingVertices() throws Exception {
        File out = files.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(out)) {
            Barriers barriers = new Barriers(0);
            Costs path = way("path", "");
            CityPackStore.Bbox bounds = CityPackStore.PETERSBURG_BOUNDS;
            CityRoutingIndex.addLine(gpkg("LINESTRING (30.3 60,30.31 60)", false), path, bounds, barriers, b);
            CityRoutingIndex.addLine(gpkg("LINESTRING (30.305 59.99,30.305 60.01)", true), path, bounds, barriers, b);
            CityRoutingIndex.addLine(gpkg("LINESTRING (30.32 60,30.64 60,30.33 60)", true), path, bounds, barriers, b);
            byte[] invalid = gpkg("LINESTRING (30.34 60,30.35 60,30.36 60)", true);
            ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putDouble(invalid.length - 8, Double.NaN);
            CityRoutingIndex.addLine(invalid, path, bounds, barriers, b);
            assertEquals(4, b.finish());
        }
        try (StreetGraph g = new StreetGraph(out)) {
            assertEquals(4, g.start(g.vertices()));
            for (int i = 0; i < g.vertices(); i++) assertEquals(1, g.start(i + 1) - g.start(i));
        }
    }

    @Test public void interruptedBuildStopsBeforeOpeningAndroidDatabase() throws Exception {
        File source = files.newFile(), out = files.newFile();
        java.nio.file.Files.write(source.toPath(), new byte[]{1});
        OfflinePlaceStore.Source city = new OfflinePlaceStore.Source("spb", "SPb", source, "1", CityPackStore.PETERSBURG_BOUNDS);
        Thread.currentThread().interrupt();
        try {
            assertThrows(IOException.class, () -> CityRoutingIndex.build(city, out, null));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(source.delete());
        assertThrows(IOException.class, () -> CityRoutingIndex.build(city, out, null));
        assertEquals(0, out.length());
    }
}
