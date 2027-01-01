package app.sloi.map;

import org.json.JSONObject;
import org.junit.Test;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.LineString;
import org.maplibre.geojson.MultiLineString;
import org.maplibre.geojson.Point;

import java.time.Instant;
import java.util.List;

import static org.junit.Assert.*;
import static app.sloi.map.NativeOutdoorWindField.Reading;
import static app.sloi.map.NativeOutdoorWindSolver.Sample;

public class NativeWindProbeTest {
    private static final double LAT = 60, LON = 30;
    private static final double EAST_METRES = 111320 * Math.cos(Math.toRadians(LAT));

    private static Point point(double east, double south) {
        return Point.fromLngLat(LON + east / EAST_METRES, LAT - south / 111320);
    }

    private static Feature road(String name, Point... points) {
        Feature feature = Feature.fromGeometry(LineString.fromLngLats(List.of(points)));
        feature.addStringProperty("name", name);
        return feature;
    }

    @Test public void picksClosestNamedNonRailStreetAndPrefersRussianName() {
        Feature nearest = road("Main Street", point(-50, 13), point(50, 13));
        nearest.addStringProperty("name:ru", "Невский проспект");
        Feature farther = road("Садовая улица", point(-50, -23), point(50, -23));
        Feature rail = road("Железная дорога", point(-50, 1), point(50, 1));
        rail.addStringProperty("class", "rail");
        Feature unnamed = Feature.fromGeometry(LineString.fromLngLats(List.of(point(-50, 0), point(50, 0))));
        Feature degenerate = road("Точка", point(0, 0), point(0, 0));

        var result = NativeWindProbe.nearest(LON, LAT, List.of(farther, rail, unnamed, degenerate, nearest));
        assertNotNull(result);
        assertEquals("Невский проспект", result.name());
        assertEquals(LON, result.lon(), 1e-8);
        assertEquals(LAT - 13.0 / 111320, result.lat(), 1e-8);
        assertEquals(1, result.east(), 1e-8);
        assertEquals(0, result.south(), 1e-8);
        assertNull(NativeWindProbe.nearest(LON, LAT,
            List.of(road("Далеко", point(-50, 31), point(50, 31)))));
    }

    @Test public void multilineSelectsCorrectSegmentAndClampsAtEndpoint() {
        Feature feature = Feature.fromGeometry(MultiLineString.fromLngLats(List.of(
            List.of(point(-20, 80), point(20, 80)),
            List.of(point(6, 8), point(6, 25)))));
        feature.addStringProperty("name_ru", "Переулок");
        var result = NativeWindProbe.nearest(LON, LAT, List.of(feature));
        assertNotNull(result);
        assertEquals("Переулок", result.name());
        assertEquals(LON + 6 / EAST_METRES, result.lon(), 1e-8);
        assertEquals(LAT - 8.0 / 111320, result.lat(), 1e-8);
        assertEquals(1, result.south(), 1e-8);
        assertEquals(0, result.east(), 1e-8);
    }

    @Test public void antimeridianCrossingIsShortAndSnappedInQueryWorldCopy() {
        Feature feature = road("Улица", Point.fromLngLat(179.999, LAT),
            Point.fromLngLat(-179.999, LAT));
        var first = NativeWindProbe.nearest(179.9999, LAT + .00008, List.of(feature));
        var second = NativeWindProbe.nearest(-179.9999, LAT + .00008, List.of(feature));
        var wrapped = NativeWindProbe.nearest(539.9999, LAT + .00008, List.of(feature));
        assertNotNull(first);
        assertNotNull(second);
        assertNotNull(wrapped);
        assertEquals(179.9999, first.lon(), 1e-9);
        assertEquals(-179.9999, second.lon(), 1e-9);
        assertEquals(539.9999, wrapped.lon(), 1e-9);
        assertEquals(1, first.east(), 1e-9);
        assertNull(NativeWindProbe.nearest(0, LAT, List.of(feature)));
    }

    @Test public void regionalAndLocalBearingRespectCameraAndStreetAlignment() {
        var reading = new Reading(5, 270, 8.5);
        var road = new NativeWindProbe.Road("Улица", LON, LAT, 1, 0);
        var sample = new Sample(.4, 0, .4, false);
        var model = NativeWindProbe.model(reading, sample, road, true, null, true, false, 90, true);
        assertEquals("Улица", model.title());
        assertEquals(0, model.bearing(), 1e-6);
        assertEquals(0, model.band());
        assertTrue(model.detail().contains("≈ 1 м/с на 1,75 м"));
        assertTrue(model.chip().endsWith(" · 10 м"));
        assertTrue(model.reference().startsWith("Задано на 10 м · 5 м/с"));
        var forecast = NativeWindProbe.model(reading, sample, road, false, null, true, false, 90, true);
        assertTrue(forecast.reference().startsWith("Прогноз на 10 м · 5 м/с"));
        assertTrue(model.detail().contains("Тише · вдоль"));
        assertTrue(model.reference().contains("З → В"));
        assertTrue(model.reference().contains("Порывы до 8,5 м/с"));
        assertTrue(model.source().contains("вручную"));

        var transverse = new Sample(0, -1.4, 1.4, false);
        var turned = NativeWindProbe.model(reading, transverse, road, true, null, true, false, 90, true);
        assertEquals(270, turned.bearing(), 1e-6);
        assertEquals(2, turned.band());
        assertTrue(turned.detail().contains("поперёк"));
        var collapsed = NativeWindProbe.model(reading, transverse, road, true, null, true, false, 90, false);
        assertEquals(0, collapsed.bearing(), 1e-6);
    }

    @Test public void calmBlockedAndUnavailableNeverInventAnArrowOrEstimate() {
        var direction = new Reading(5, 0, Double.NaN);
        var calm = NativeWindProbe.model(new Reading(0, 270, Double.NaN),
            null, null, true, null, true, false, 0, true);
        assertEquals("Штиль", calm.detail());
        assertTrue(Double.isNaN(calm.bearing()));
        var inside = NativeWindProbe.model(direction, new Sample(0, 0, 0, true),
            null, true, null, true, false, 0, true);
        assertEquals("Здание", inside.title());
        assertTrue(Double.isNaN(inside.bearing()));
        assertFalse(inside.detail().contains("м/с"));
        var stagnant = NativeWindProbe.model(direction, new Sample(0, 0, 0, false),
            null, true, null, true, false, 180, true);
        assertTrue(stagnant.detail().contains("Почти штиль"));
        assertTrue(Double.isNaN(stagnant.bearing()));
        var stillMoving = NativeWindProbe.model(direction, new Sample(.10, 0, .10, false),
            null, true, null, true, false, 0, true);
        assertEquals(90, stillMoving.bearing(), 1e-6);
        assertTrue(stillMoving.detail().contains("0,2 м/с"));
        var ambient = NativeWindProbe.model(direction, null, null, false, null, true, false, 0, true);
        assertTrue(ambient.detail().contains("Нет локальных данных"));
        assertFalse(ambient.detail().contains("1,75 м"));
        assertEquals(180, ambient.bearing(), 1e-6);
        var computing = NativeWindProbe.model(direction, null, null, false, null, true, true, 0, true);
        assertTrue(computing.detail().contains("Считаем"));
        var pending = new NativeWindForecast.Snapshot(null, List.of(), 0, "", 0, true, false, false);
        var loading = NativeWindProbe.model(null, null, null, false, pending, false, true, 0, false);
        assertEquals("Ветер…", loading.chip());
        assertTrue(Double.isNaN(loading.bearing()));
        var missing = NativeWindProbe.model(null, null, null, false, null, true, false, 0, true);
        assertEquals("Нет прогноза", missing.chip());
    }

    @Test public void selectedHoursUseForecastTimeZoneAndCachedSource() throws Exception {
        long time = Instant.parse("2026-07-01T12:00:00Z").getEpochSecond();
        JSONObject current = new JSONObject().put("time", time).put("speed", 3);
        JSONObject hour = new JSONObject().put("time", time + 3600).put("speed", 5.25);
        List<JSONObject> rows = List.of(current, hour);
        var reading = new Reading(5.25, 45, Double.NaN);
        var forecast = new NativeWindForecast.Snapshot(hour, rows, 1,
            "Europe/Berlin", 3600, false, true, false);
        var model = NativeWindProbe.model(reading, null, null, false, forecast, false, false, 0, true);
        assertEquals("Сейчас", model.hours().get(0).label());
        assertEquals("15:00", model.hours().get(1).label()); // Berlin summer time
        assertEquals("5,3 м/с", model.hours().get(1).speed());
        assertFalse(model.hours().get(0).selected());
        assertTrue(model.hours().get(1).selected());
        assertTrue(model.source().contains("кэша"));
        assertTrue(model.source().contains("Open-Meteo · CC BY 4.0"));

        var invalidZone = new NativeWindForecast.Snapshot(hour, rows, 0,
            "Unknown/Zone", 19800, false, false, false);
        var chip = NativeWindProbe.model(reading, null, null, false, invalidZone, false, false, 0, false);
        assertTrue(chip.hours().isEmpty());
        var fallback = NativeWindProbe.model(reading, null, null, false, invalidZone, false, false, 0, true);
        assertEquals("18:30", fallback.hours().get(1).label());
        assertTrue(fallback.hours().get(0).selected());
        var manual = NativeWindProbe.model(reading, null, null, true, forecast, false, false, 0, false);
        assertTrue(manual.hours().isEmpty());
        assertEquals("Задано вручную", manual.source());
    }
}
