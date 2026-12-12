package app.sloi.map;

import static org.junit.Assert.*;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;

public final class StreetGraphTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void drawbridgeIsPerArcAndDoesNotChangeTargetsOrCosts() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            b.addSegment(0, 0, 1, 0, 255, 0, 128, 255, true);
            b.addSegment(0, 0, 1, 0, 101, 0, 0, 0);
            b.addSegment(1, 0, 2, 0, 100, 0, 0, 0, false);
            assertEquals(3, b.finish());
        }
        assertEquals(32 + 3 * 12 + 4 * 6, file.length());
        try (StreetGraph g = new StreetGraph(file)) {
            assertEquals(4, g.start(3));
            assertEquals(2, g.start(1));
            for (int i = 0; i < 2; i++) {
                assertEquals(1, g.target(i));
                assertEquals(g.cost(i, false) == 255, g.drawbridge(i));
                assertEquals(g.drawbridge(i) ? 128 : 0, g.cost(i, true));
            }
            assertNotEquals(g.drawbridge(0), g.drawbridge(1));
            assertArc(g, 1, 0, 0, 255);
            assertArc(g, 1, 2, 100, 0);
            for (int i = g.start(1); i < g.start(2); i++) {
                assertEquals(g.target(i) == 0, g.drawbridge(i));
            }
        }
    }

    @Test public void signedCoordinatesAndIndependentDirectionalCostsRoundTrip() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            b.addSegment(5, 0, -5, 0, 101, 0, 0, 255);
            b.addSegment(5, -1, 5, 0, 0, 0, 128, 0);
            b.addSegment(-5, 0, 5, 1, 150, 0, 201, 0);
            b.addSegment(5, 1, 5, 1, 100, 100, 100, 100);
            b.addSegment(5, 1, 6, 1, 0, 0, 0, 0);
            assertEquals(4, b.finish());
            assertThrows(IOException.class, b::finish);
        }
        assertEquals(1, folder.getRoot().list().length);
        try (StreetGraph g = new StreetGraph(file)) {
            assertEquals(4, g.vertices());
            assertEquals(1, g.maxLatDeltaE7());
            assertEquals(10, g.maxLonDeltaE7());
            assertArrayEquals(new int[]{-1, 0, 0, 1}, new int[]{g.latE7(0), g.latE7(1), g.latE7(2), g.latE7(3)});
            assertArrayEquals(new int[]{5, -5, 5, 5}, new int[]{g.lonE7(0), g.lonE7(1), g.lonE7(2), g.lonE7(3)});
            assertArrayEquals(new int[]{0, 1, 3, 4, 4}, new int[]{g.start(0), g.start(1), g.start(2), g.start(3), g.start(4)});
            assertArc(g, 0, 2, 0, 128);
            assertArc(g, 1, 2, 0, 255);
            assertArc(g, 1, 3, 150, 201);
            assertArc(g, 2, 1, 101, 0);
        }
    }

    private static void assertArc(StreetGraph g, int from, int to, int walk, int bike) {
        for (int arc = g.start(from); arc < g.start(from + 1); arc++) {
            if (g.target(arc) == to) {
                assertEquals(walk, g.cost(arc, false));
                assertEquals(bike, g.cost(arc, true));
                return;
            }
        }
        fail("Missing arc " + from + " -> " + to);
    }

    @Test public void crossingLinesDoNotCreateAnIntersectionAndLongitudeSpanSaturates() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            b.addSegment(-1_800_000_000, 0, 1_800_000_000, 0, 100, 100, 0, 0);
            b.addSegment(0, -900_000_000, 0, 900_000_000, 0, 0, 100, 100);
            assertEquals(4, b.finish());
        }
        try (StreetGraph g = new StreetGraph(file)) {
            assertEquals(4, g.start(g.vertices()));
            assertEquals(Integer.MAX_VALUE, g.maxLonDeltaE7());
            assertEquals(1_800_000_000, g.maxLatDeltaE7());
            assertArc(g, 0, 3, 0, 100);
            assertArc(g, 1, 2, 100, 0);
            assertArc(g, 2, 1, 100, 0);
            assertArc(g, 3, 0, 0, 100);
        }
    }

    @Test public void continuousWaysAndDisjointSegmentsSurviveMultipleSpoolBatches() throws Exception {
        File file = folder.newFile();
        int n = 12_333;
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            for (int i = n; i > 0; i--) b.addSegment(i, 0, i - 1, 0, 105, 201, 0, 123);
            b.addSegment(10, 1, 11, 1, 0, 0, 100, 0);
            assertEquals(n + 3, b.finish());
        }
        try (StreetGraph g = new StreetGraph(file)) {
            for (int i = 1; i <= n; i++) {
                assertArc(g, i, i - 1, 105, 0);
                assertArc(g, i - 1, i, 201, 123);
            }
            assertArc(g, n + 1, n + 2, 0, 100);
            assertEquals(2 * n + 1, g.start(n + 3));
        }
    }

    @Test public void emptyGraphHasASentinelAndInvalidInputCannotWrapCosts() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            assertThrows(IOException.class, () -> b.addSegment(0, 0, 1, 1, 99, 0, 0, 0));
            assertThrows(IOException.class, () -> b.addSegment(0, 0, 1, 1, 0, 0, 256, 0));
            assertThrows(IOException.class, () -> b.addSegment(0, 0, 1, Integer.MAX_VALUE, 100, 0, 0, 0));
            assertEquals(0, b.finish());
        }
        try (StreetGraph g = new StreetGraph(file)) {
            assertEquals(0, g.vertices());
            assertEquals(0, g.start(0));
        }
    }

    @Test public void refusesExistingDataAndRejectsTruncationAndBitErrors() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            b.addSegment(0, 0, 1, 2, 100, 0, 0, 0);
            b.finish();
        }
        assertThrows(IOException.class, () -> new StreetGraph.Builder(file));
        byte[] good = Files.readAllBytes(file.toPath());
        for (int pos : new int[]{0, 4, 8, 16, 28, good.length - 1}) {
            byte[] bad = good.clone();
            bad[pos] ^= 1;
            File corrupt = folder.newFile();
            Files.write(corrupt.toPath(), bad);
            assertThrows(IOException.class, () -> new StreetGraph(corrupt));
        }
        try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
            out.setLength(good.length - 1);
        }
        assertThrows(IOException.class, () -> new StreetGraph(file));
    }

    @Test public void cancellationPreservesInterruptAndRemovesOnlyPrivateSpool() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder b = new StreetGraph.Builder(file)) {
            b.addSegment(0, 0, 1, 2, 100, 0, 0, 0);
            Thread.currentThread().interrupt();
            try {
                assertThrows(InterruptedIOException.class, b::finish);
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
        assertTrue(file.isFile());
        assertEquals(0, file.length());
        assertEquals(1, folder.getRoot().list().length);
    }
}
