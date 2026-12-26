package app.sloi.map;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class LocalPathfinderTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private StreetGraph graph(int[]... edges) throws IOException {
        File file = folder.newFile();
        try (StreetGraph.Builder builder = new StreetGraph.Builder(file)) {
            for (int[] edge : edges) {
                builder.addSegment(300_000_000 + edge[0], 600_000_000 + edge[1],
                        300_000_000 + edge[2], 600_000_000 + edge[3],
                        edge[4], edge[5], edge[6], edge[7], edge.length == 9 && edge[8] == 1);
            }
            builder.finish();
        }
        return new StreetGraph(file);
    }

    @Test public void snapsInsideLongOneWaySegmentWithoutDrawingAirLinks() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 0, 100000, 100, 100, 125, 0})) {
            LocalPathfinder.Result path = LocalPathfinder.find(g, true, 30.0004, 60.003, 29.9998, 60.007);
            assertEquals(2, path.coordinates.length);
            assertArrayEquals(new double[]{30, 60.003}, path.coordinates[0], 1e-9);
            assertArrayEquals(new double[]{30, 60.007}, path.coordinates[1], 1e-9);
            assertEquals(444.8, path.distance, 0.1);
            assertEquals(22.2, path.startGap, 0.1);
            assertEquals(11.1, path.endGap, 0.1);
            assertNull(LocalPathfinder.find(g, true, 30, 60.007, 30, 60.003));
            assertNotNull(LocalPathfinder.find(g, false, 30, 60.007, 30, 60.003));
        }
    }

    @Test public void respectsDirectionsAtVirtualEndpointsAndAtJunctions() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 10000, 0, 100, 0, 0, 0},
                new int[]{10000, 0, 10000, 10000, 100, 0, 0, 0})) {
            LocalPathfinder.Result path = LocalPathfinder.find(g, false, 30.0005, 60, 30.001, 60.0005);
            assertEquals(3, path.coordinates.length);
            assertArrayEquals(new double[]{30.001, 60}, path.coordinates[1], 0);
            assertEquals(83.4, path.distance, 0.1);
            assertNull(LocalPathfinder.find(g, false, 30.001, 60.0005, 30.0005, 60));
            assertEquals(2, LocalPathfinder.find(g, false, 30.001, 60, 30.001, 60.001).coordinates.length);
            assertNull(LocalPathfinder.find(g, true, 30, 60, 30.001, 60.001));
        }
    }

    @Test public void reverseTravelOnOneWayRequiresTheFullLoop() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 20000, 0, 100, 100, 100, 0},
                new int[]{20000, 0, 10000, 10000, 100, 100, 100, 0},
                new int[]{10000, 10000, 0, 0, 100, 100, 100, 0})) {
            LocalPathfinder.Result path = LocalPathfinder.find(g, true, 30.0015, 60, 30.0005, 60);
            assertEquals(5, path.coordinates.length);
            assertArrayEquals(new double[]{30.001, 60.001}, path.coordinates[2], 0);
            assertEquals(304.2, path.distance, 0.2);
            assertEquals(55.6, LocalPathfinder.find(g, false, 30.0015, 60, 30.0005, 60).distance, 0.1);
        }
    }

    @Test public void weightedSearchUsesAllowedStreetsAndReportsUnweightedLength() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 10000, 0, 100, 100, 100, 100},
                new int[]{10000, 0, 30000, 0, 255, 255, 100, 100},
                new int[]{10000, 0, 20000, 5000, 100, 100, 0, 0},
                new int[]{20000, 5000, 30000, 0, 100, 100, 0, 0},
                new int[]{30000, 0, 40000, 0, 100, 100, 100, 100})) {
            LocalPathfinder.Result walk = LocalPathfinder.find(g, false, 30, 60, 30.004, 60);
            assertEquals(5, walk.coordinates.length);
            assertArrayEquals(new double[]{30.002, 60.0005}, walk.coordinates[2], 0);
            assertEquals(268.45, walk.distance, 0.1);
            assertEquals(222.4, LocalPathfinder.find(g, true, 30, 60, 30.004, 60).distance, 0.1);
        }
    }

    @Test public void neverJumpsToNearbyConnectedRoadOrAcrossAnUnlinkedCrossing() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 40000, 0, 100, 100, 100, 100},
                new int[]{20000, -10000, 20000, 10000, 100, 100, 100, 100},
                new int[]{0, 5000, 10000, 5000, 100, 100, 100, 100})) {
            assertNull(LocalPathfinder.find(g, false, 30.0005, 60.0005, 30.004, 60));
            assertNull(LocalPathfinder.find(g, true, 30, 60, 30.002, 60.0005));
            assertNull(LocalPathfinder.find(g, true, 30, 60, 30.007, 60));
            assertNull(LocalPathfinder.find(g, true, 30, 60, 30, 60));
            assertNull(LocalPathfinder.find(g, false, Double.NaN, 60, 30.002, 60));
        }
    }

    @Test public void rejectsExcessiveDetour() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 0, 300000, 100, 100, 0, 0},
                new int[]{0, 300000, 10000, 300000, 100, 100, 0, 0},
                new int[]{10000, 300000, 10000, 0, 100, 100, 0, 0})) {
            assertNull(LocalPathfinder.find(g, false, 30, 60, 30.001, 60));
        }
    }

    @Test public void nearbyPavementCanReplaceIsolatedStepsOnlyForAnOffStreetWalk() throws Exception {
        int[][] edges = new int[21][];
        for (int i = 0; i < 20; i++) {
            edges[i] = new int[]{i * 1000, 0, (i + 1) * 1000, 0, 100, 100, 100, 100};
        }
        edges[20] = new int[]{0, 1000, 2000, 1000, 160, 160, 160, 160};
        try (StreetGraph g = graph(edges)) {
            LocalPathfinder.Result route = LocalPathfinder.find(g, false, 30.0001, 60.00013, 30.002, 60);
            assertEquals(14.46, route.startGap, 0.01);
            assertArrayEquals(new double[]{30.0001, 60}, route.coordinates[0], 0);
            assertEquals(14.46, LocalPathfinder.find(g, false, 30.002, 60, 30.0001, 60.00013).endGap, 0.01);
            assertNull(LocalPathfinder.find(g, true, 30.0001, 60.00013, 30.002, 60));
            assertNull(LocalPathfinder.find(g, false, 30.0001, 60.0001, 30.002, 60));
            assertNull(LocalPathfinder.find(g, false, 30.0001, 60.00015, 30.002, 60));
        }
        edges[20][5] = 0;
        try (StreetGraph g = graph(edges)) {
            assertNull(LocalPathfinder.find(g, false, 30.0001, 60.00013, 30.002, 60));
        }
    }

    @Test public void avoidsPenalisedSegmentEvenWithBothProjectionsOnIt() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 20000, 0, 255, 255, 0, 0},
                new int[]{0, 0, 10000, 5000, 100, 100, 0, 0},
                new int[]{10000, 5000, 20000, 0, 100, 100, 0, 0})) {
            LocalPathfinder.Result path = LocalPathfinder.find(g, false, 30.0001, 60, 30.0019, 60);
            assertEquals(5, path.coordinates.length);
            assertArrayEquals(new double[]{30.001, 60.0005}, path.coordinates[2], 0);
            assertEquals(168.4, path.distance, 0.1);
        }
    }

    @Test public void failsInsteadOfTruncatingLongGeometry() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder builder = new StreetGraph.Builder(file)) {
            for (int i = 0; i < 20_000; i++) {
                builder.addSegment(i, 0, i + 1, 0, 100, 100, 0, 0);
            }
            builder.finish();
        }
        try (StreetGraph g = new StreetGraph(file)) {
            assertEquals(20_000, LocalPathfinder.find(g, false, 0, 0, 0.0019999, 0).coordinates.length);
            assertThrows(IOException.class, () -> LocalPathfinder.find(g, false, 0, 0, 0.002, 0));
        }
    }

    @Test public void drawbridgeFlagCoversPartialAndWholeCrossingsButNotTheApproach() throws Exception {
        try (StreetGraph g = graph(new int[]{-20000, 0, 0, 0, 100, 100, 100, 100},
                new int[]{0, 0, 100000, 0, 100, 100, 100, 100, 1},
                new int[]{100000, 0, 120000, 0, 100, 100, 100, 100})) {
            for (boolean bike : new boolean[]{false, true}) {
                assertTrue(LocalPathfinder.find(g, bike, 29.998, 60, 30.012, 60).drawbridge);
                assertTrue(LocalPathfinder.find(g, bike, 30.004, 60, 30.012, 60).drawbridge);
                assertTrue(LocalPathfinder.find(g, bike, 29.998, 60, 30.004, 60).drawbridge);
                assertTrue(LocalPathfinder.find(g, bike, 30.007, 60, 30.004, 60).drawbridge);
                assertFalse(LocalPathfinder.find(g, bike, 30.01, 60, 30.012, 60).drawbridge);
                assertFalse(LocalPathfinder.find(g, bike, 30.012, 60, 30.01, 60).drawbridge);
                assertNull(LocalPathfinder.find(g, bike, 29.998, 60, 30.012, 60, true));
                assertNull(LocalPathfinder.find(g, bike, 30.007, 60, 30.004, 60, true));
                assertFalse(LocalPathfinder.find(g, bike, 30.01, 60, 30.012, 60, true).drawbridge);
            }
        }
    }

    @Test public void bridgeWarningFollowsTheChosenPathAndAvoidanceCanUseADetour() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 20000, 0, 255, 255, 100, 100, 1},
                new int[]{0, 0, 10000, 5000, 100, 100, 100, 100},
                new int[]{10000, 5000, 20000, 0, 100, 100, 100, 100})) {
            assertFalse(LocalPathfinder.find(g, false, 30, 60, 30.002, 60).drawbridge);
            assertTrue(LocalPathfinder.find(g, true, 30, 60, 30.002, 60).drawbridge);
            LocalPathfinder.Result detour = LocalPathfinder.find(g, true, 30, 60, 30.002, 60, true);
            assertFalse(detour.drawbridge);
            assertEquals(3, detour.coordinates.length);
        }
    }

    @Test public void repeatedExactEndpointsKeepModePolicyAndGraphIsolation() throws Exception {
        int[] road = {0, 0, 60000, 0, 100, 100, 200, 200, 1};
        int[] parallel = {0, 1600, 60000, 1600, 160, 160, 100, 100};
        try (StreetGraph g = graph(road, parallel)) {
            for (int i = 0; i < 3; i++) {
                LocalPathfinder.Result walk = LocalPathfinder.find(g, false, 30.001, 60, 30.005, 60);
                assertNotNull(walk);
                assertTrue(walk.drawbridge);
                // The normal snap is still valid for cycling, but the
                // no-drawbridge policy must project onto the other street.
                LocalPathfinder.Result detour = LocalPathfinder.find(g, true, 30.001, 60, 30.005, 60, true);
                assertNotNull(detour);
                assertFalse(detour.drawbridge);
                assertEquals(60.00016, detour.coordinates[0][1], 0);
                assertTrue(LocalPathfinder.find(g, true, 30.001, 60, 30.005, 60).drawbridge);
                // Nearby requests are not interchangeable with exact endpoints.
                LocalPathfinder.Result nearby = LocalPathfinder.find(g, false, 30.00101, 60, 30.005, 60);
                assertEquals(30.00101, nearby.coordinates[0][0], 1e-11);
            }
            // Exceed the cache limit and revisit the original endpoint.
            for (int i = 0; i < 70; i++) {
                assertNotNull(LocalPathfinder.find(g, false, 30.001 + i * .000001, 60, 30.005, 60));
            }
            assertTrue(LocalPathfinder.find(g, false, 30.001, 60, 30.005, 60).drawbridge);
        }
        try (StreetGraph replaced = graph(parallel)) {
            LocalPathfinder.Result walk = LocalPathfinder.find(replaced, false, 30.001, 60, 30.005, 60);
            assertNotNull(walk);
            assertFalse(walk.drawbridge);
            assertEquals(60.00016, walk.coordinates[0][1], 0);
        }
    }

    @Test public void interruptionIsDistinctFromNoPathAndPreservesFlag() throws Exception {
        try (StreetGraph g = graph(new int[]{0, 0, 20000, 0, 100, 100, 0, 0})) {
            assertNotNull(LocalPathfinder.find(g, false, 30, 60, 30.002, 60));
            Thread.currentThread().interrupt();
            try {
                assertThrows(IOException.class, () -> LocalPathfinder.find(g, false, 30, 60, 30.002, 60));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }
}
