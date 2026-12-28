package app.sloi.map;

import java.util.List;
import org.junit.Test;

import static app.sloi.map.NativeOutdoorWindField.Model;
import static app.sloi.map.NativeOutdoorWindSolver.*;
import static app.sloi.map.NativeWindMotionTest.footprint;
import static org.junit.Assert.*;

public final class NativeWindClassicTest {
    @Test public void upgradingWithoutAnExplicitModelRestoresClassic() {
        assertEquals(Model.CLASSIC, Model.fromSetting(null));
        assertEquals(Model.CLASSIC, Model.fromSetting(""));
        assertEquals(Model.CLASSIC, Model.fromSetting("unknown"));
        assertEquals(Model.CLASSIC, Model.fromSetting("classic"));
        assertEquals(Model.PROJECTED, Model.fromSetting("projected"));
        assertEquals(Model.CLASSIC, new NativeOutdoorWindField().model);
    }

    @Test public void defaultFieldKeepsTheOriginalSweepsAndInterpolation() throws Exception {
        Grid g = grid(30.32, 59.934, 104, 96, 52);
        var blocks = List.of(footprint(g, 14, 12, 22, 12, 22, 30, 14, 30));
        var scene = raster(g, blocks);
        var builder = new NativeOutdoorWindField();
        for (boolean eco : new boolean[]{false, true}) {
            var plan = new NativeWindViewport.Plan(g, true, eco, 17);
            var field = builder.build(plan, 270, blocks).model();
            var expected = NativeWindClassic.solve(scene, 270, eco ? 18 : 28);
            assertTrue(field.classic());
            assertArrayEquals(expected.east(), field.east(), 0);
            assertArrayEquals(expected.south(), field.south(), 0);
            assertNull(field.sampleGrid(1.49, 18));
            assertTrue(field.sampleGrid(16, 18).blocked());
            // The cell on the left is solid. Only the open neighbour
            // should contribute, for both the probe and the particles.
            var atWall = field.sampleGrid(22.1, 18.5);
            var particle = new Velocity();
            assertTrue(field.velocityAt(22.1, 18.5, particle));
            assertEquals(field.east()[18*g.width()+22], atWall.east(), 1e-7);
            assertEquals(atWall.east(), particle.east, 0);
            assertEquals(atWall.south(), particle.south, 0);
            assertEquals(atWall.ratio(), particle.ratio, 0);
        }
    }
}
