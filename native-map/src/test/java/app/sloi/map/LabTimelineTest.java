package app.sloi.map;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class LabTimelineTest {
    @Test public void waitIsASeparatePartAndWalkingIsCombined() {
        String geoJson = """
            {"type":"FeatureCollection","features":[
              {"geometry":{"type":"LineString","coordinates":[[30,60],[30.1,60]]},
               "properties":{"mode":"walk","number":"","duration":30}},
              {"properties":{"mode":"walk","number":"","duration":90}},
              {"properties":{"mode":"tram","number":"45","color":"#eb5a2b","duration":300,"waitBefore":180}},
              {"properties":{"mode":"walk","duration":60}}
            ]}
            """;
        List<LabTimeline.Segment> parts = LabTimeline.parse(geoJson);
        assertEquals(4, parts.size());
        assertEquals("walk", parts.get(0).mode());
        assertEquals(120, parts.get(0).seconds(), 0);
        assertEquals("wait", parts.get(1).mode());
        assertEquals(180, parts.get(1).seconds(), 0);
        assertEquals("45", parts.get(2).number());
        assertEquals(300, parts.get(2).seconds(), 0);
        double total = parts.stream().mapToDouble(LabTimeline.Segment::seconds).sum();
        assertEquals(660, total, 0);
        assertEquals(0.454545, LabTimeline.fraction(120 + 180, total), .000001);
        assertEquals(1, LabTimeline.fraction(total, total), 0);
    }

    @Test public void skipsUnknownDurationsAndInvalidParts() {
        assertTrue(LabTimeline.parse("{").isEmpty());
        assertTrue(LabTimeline.parse("""
            {"features":[{"properties":{"mode":"bus","duration":0}},
                         {"properties":{"mode":"walk","duration":-1}},
                         {"properties":{"mode":"metro","duration":null}}]}
            """).isEmpty());
        assertEquals("<1", LabTimeline.minutes(35));
        assertEquals("2", LabTimeline.minutes(125));
    }
}
