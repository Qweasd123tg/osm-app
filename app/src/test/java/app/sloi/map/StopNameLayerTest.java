package app.sloi.map;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.junit.Test;

public final class StopNameLayerTest {
    @Test public void localQueryHasExactlyOneFiniteViewport() {
        assertArrayEquals(new double[]{15.5, 30.1, 59.9, 30.2, 60},
            StopNameLayer.parseView("15.5/30.1/59.9/30.2/60"), 0);
        for (String invalid : new String[]{null, "", "16/29/60/31", "16/29/60/31/61/",
                "NaN/29/60/31/61", "17/29/Infinity/30/61", "17/31/59/30/61",
                "17/29/59/181/61", "25/29/59/31/61", "16/29/60/31/..", "16/29/60/31/61?foo"}) {
            assertNull(invalid, StopNameLayer.parseView(invalid));
        }
    }

    @Test public void catalogueSizeLimitIsEnforcedBeforeJni() throws IOException {
        byte[] exact = new byte[512 * 1024];
        assertArrayEquals(exact, StopNameLayer.readCatalogue(new ByteArrayInputStream(exact)));
        assertThrows(IOException.class,
            () -> StopNameLayer.readCatalogue(new ByteArrayInputStream(new byte[exact.length + 1])));
    }
}
