package app.sloi.map;

import java.io.File;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public final class SnapAreaTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    @Test public void cachedAreaKeepsLongIncomingArcBeyondRadiusForDifferentMode() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder builder = new StreetGraph.Builder(file)) {
            // The cycle-only bridge crosses the padded box from south to north.
            // Both its ends lie outside; a query 322 m east is 106 m from it.
            builder.addSegment(300_077_000, 599_800_000, 300_077_000, 600_200_000, 0, 0, 100, 0, true);
            builder.addSegment(299_800_000, 600_000_000, 300_200_000, 600_000_000, 100, 100, 0, 0);
            builder.finish();
        }
        try (StreetGraph graph = new StreetGraph(file)) {
            assertNotNull(LocalPathfinder.find(graph, false, 30, 60, 30.001, 60, true));
            assertNotNull(graph.area(300_058_000, 600_010_000));
            LocalPathfinder.Result path = LocalPathfinder.find(graph, true, 30.0058, 60, 30.0058, 60.001);
            assertNotNull(path);
            assertTrue(path.drawbridge);
            assertEquals(105.6, path.startGap, .1);
            assertEquals(111.2, path.distance, .1);
            assertNull(LocalPathfinder.find(graph, true, 30.0058, 60.001, 30.0058, 60));
            assertNull(LocalPathfinder.find(graph, true, 30.0058, 60, 30.0058, 60.001, true));
        }
    }

    @Test public void oversizedAreaDoesNotPublishTruncatedSourceList() throws Exception {
        File file = folder.newFile();
        try (StreetGraph.Builder builder = new StreetGraph.Builder(file)) {
            // The only cycle edge is last in latitude order.
            for (int i = 0; i < 17_000; i++) {
                builder.addSegment(300_000_000 + i, 600_000_000, 300_000_001 + i, 600_000_000, 100, 100, 0, 0);
            }
            builder.addSegment(300_000_000, 600_000_010, 300_010_000, 600_000_010, 0, 0, 100, 100);
            builder.finish();
        }
        try (StreetGraph graph = new StreetGraph(file)) {
            for (int i = 0; i < 2; i++) {
                assertNotNull(LocalPathfinder.find(graph, true, 30.0001, 60, 30.0005, 60));
                assertNull(graph.area(300_001_000, 600_000_000));
            }
        }
    }
}
