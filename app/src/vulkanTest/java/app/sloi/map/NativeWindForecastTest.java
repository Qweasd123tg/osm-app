package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.Assert.*;

public class NativeWindForecastTest {
    private static final long NOW = 1_800_000_000L;
    private static final NativeOutdoorWeather.Area WEST = new NativeOutdoorWeather.Area(30, 59.9);
    private static final NativeOutdoorWeather.Area EAST = new NativeOutdoorWeather.Area(30.4, 59.9);

    private static JSONObject reading(long time, double speed) throws JSONException {
        return new JSONObject().put("time",time).put("speed",speed).put("from",270).put("gust",JSONObject.NULL);
    }

    private static JSONObject entry(NativeOutdoorWeather.Area area, long now, double speed, long... future)
            throws JSONException {
        JSONArray hours = new JSONArray().put(reading(now - 60, speed));
        for (long time : future) hours.put(reading(time, speed + 1));
        return new JSONObject().put("lng",area.lng()).put("lat",area.lat()).put("saved",now)
            .put("current",reading(now, speed)).put("hourly",hours).put("offset",10800).put("timezone","Europe/Moscow");
    }

    private static final class Memory implements ExtensionStateStore.Backend {
        String state;
        int writes;
        @Override public String read(String key) { return state; }
        @Override public boolean write(String key, String value) { state=value; writes++; return true; }
    }

    private static final class Scheduler implements NativeWindForecast.Scheduler {
        final List<Runnable> scheduled = new ArrayList<>();
        long lastDelay = -1;
        @Override public void post(Runnable work, long delay) { scheduled.add(work); lastDelay = delay; }
        @Override public void remove(Runnable work) { scheduled.remove(work); }
        void tick() {
            List<Runnable> current = List.copyOf(scheduled);
            scheduled.clear();
            current.forEach(Runnable::run);
        }
    }

    private static final class Request {
        final NativeOutdoorWeather.Area area;
        final Consumer<JSONObject> done;
        boolean cancelled;
        Request(NativeOutdoorWeather.Area area, Consumer<JSONObject> done) { this.area=area; this.done=done; }
        void complete(JSONObject value) { done.accept(value); }
    }

    private static final class Transport implements NativeWindForecast.Transport {
        final List<Request> requests = new ArrayList<>();
        boolean closed;
        @Override public NativeWindForecast.Cancel request(NativeOutdoorWeather.Area area, Consumer<JSONObject> done) {
            Request request = new Request(area,done);
            requests.add(request);
            return () -> request.cancelled=true;
        }
        @Override public void persist(Runnable work) { work.run(); }
        @Override public void close() { closed=true; }
        Request last() { return requests.get(requests.size()-1); }
    }

    private static final class Fixture {
        long now = NOW;
        int callbacks;
        final Memory memory = new Memory();
        final ExtensionStateStore store = new ExtensionStateStore(memory);
        final Scheduler scheduler = new Scheduler();
        final Transport transport = new Transport();
        final NativeWindForecast forecast = new NativeWindForecast(store, () -> callbacks++, scheduler, transport, () -> now);
    }

    @Test public void coldOpeningIsImmediateButRepeatedPansAndCacheRefreshStillSettle() throws Exception {
        Fixture f = new Fixture();
        f.forecast.update(WEST);
        assertEquals(0, f.scheduler.lastDelay);
        f.forecast.update(WEST);
        assertEquals(1, f.scheduler.scheduled.size());
        f.forecast.update(EAST);
        assertEquals(300, f.scheduler.lastDelay);
        f.scheduler.tick();
        assertEquals(1, f.transport.requests.size());
        assertEquals(EAST, f.transport.last().area);
        f.forecast.update(null);
        NativeWindForecast.store(f.store,entry(WEST, NOW-950, 8, NOW+3600), NOW);
        f.forecast.update(WEST);
        assertTrue(f.forecast.snapshot().cached());
        assertEquals(300, f.scheduler.lastDelay);
    }

    @Test public void rapidMapMovementCancelsQueuedAndRunningRequests() throws Exception {
        Fixture f = new Fixture();
        f.forecast.update(WEST);
        assertTrue(f.forecast.snapshot().pending());
        f.forecast.update(null);
        assertFalse(f.forecast.snapshot().pending());
        f.scheduler.tick();
        assertTrue(f.transport.requests.isEmpty());

        f.forecast.update(WEST);
        f.scheduler.tick();
        Request old = f.transport.last();
        assertFalse(old.cancelled);
        f.forecast.update(EAST);
        assertTrue(old.cancelled);
        f.scheduler.tick();
        old.complete(entry(WEST, f.now, 5));
        assertEquals(0, f.memory.writes);
        assertEquals(0, f.callbacks);
        assertNull(f.forecast.snapshot().row());
        assertTrue(f.forecast.snapshot().pending());

        f.transport.last().complete(entry(EAST, f.now, 8));
        assertEquals(1, f.memory.writes);
        assertEquals(1, f.callbacks);
        assertEquals(8, f.forecast.snapshot().row().getDouble("speed"), .001);
        assertFalse(f.forecast.snapshot().pending());
        assertFalse(f.forecast.snapshot().cached());
    }

    @Test public void sameAbsoluteHourSurvivesRefreshAndNearbyPan() throws Exception {
        Fixture f = new Fixture();
        long hour = NOW + 3600;
        f.forecast.update(WEST);
        f.scheduler.tick();
        f.transport.last().complete(entry(WEST, f.now, 4, NOW + 1800, hour));
        f.forecast.select(hour);
        assertEquals(2, f.forecast.snapshot().selected());

        f.now += 900;
        f.forecast.update(new NativeOutdoorWeather.Area(30.02,59.9));
        assertTrue(f.forecast.snapshot().pending());
        f.scheduler.tick();
        // The hour has moved to another list index, but is still selected.
        f.transport.last().complete(entry(WEST, f.now, 6, hour, NOW+7200));
        assertEquals(1, f.forecast.snapshot().selected());
        assertEquals(hour, f.forecast.snapshot().row().getLong("time"));
        assertEquals(7, f.forecast.snapshot().row().getDouble("speed"), .001);

        f.forecast.update(null);
        assertNull(f.forecast.snapshot().row());
        f.forecast.update(WEST);
        assertEquals(hour, f.forecast.snapshot().row().getLong("time"));
        assertEquals(0, f.scheduler.scheduled.size());
    }

    @Test public void changingAreaResetsHourEvenIfTheCacheWasSavedInTheSameSecond() throws Exception {
        Fixture f = new Fixture();
        long hour = NOW+3600;
        NativeWindForecast.store(f.store,entry(WEST, NOW, 4, hour), NOW);
        NativeWindForecast.store(f.store,entry(EAST, NOW, 9, hour), NOW);

        f.forecast.update(WEST);
        f.forecast.select(hour);
        assertEquals(1, f.forecast.snapshot().selected());
        f.forecast.update(EAST);
        assertTrue(f.transport.requests.isEmpty());
        assertFalse(f.forecast.snapshot().pending());
        assertEquals(0, f.forecast.snapshot().selected());
        assertEquals(9, f.forecast.snapshot().row().getDouble("speed"), .001);
    }

    @Test public void chainedNearbyPansDoNotCarryAnOldHourOutOfCoverage() throws Exception {
        Fixture f = new Fixture();
        NativeWindForecast.store(f.store, entry(WEST, NOW, 5, NOW+3600), NOW);
        f.forecast.update(WEST);
        f.forecast.select(NOW+3600);
        f.forecast.update(new NativeOutdoorWeather.Area(30.04,59.9));
        assertEquals(1,f.forecast.snapshot().selected());
        f.forecast.update(new NativeOutdoorWeather.Area(30.08,59.9));
        assertNull(f.forecast.snapshot().row());
        assertEquals(0,f.forecast.snapshot().selected());
        assertTrue(f.forecast.snapshot().pending());
    }

    @Test public void cacheRemainsVisibleOnFailureAndExplicitRetryBypassesBackoff() throws Exception {
        Fixture f = new Fixture();
        NativeWindForecast.store(f.store, entry(WEST, NOW-950, 8, NOW+3600), NOW);
        f.forecast.update(WEST);
        assertTrue(f.forecast.snapshot().cached());
        assertNotNull(f.forecast.snapshot().row());
        f.scheduler.tick();
        f.transport.last().complete(null);
        assertTrue(f.forecast.snapshot().failed());
        assertNotNull(f.forecast.snapshot().row());
        f.forecast.update(WEST);
        f.scheduler.tick();
        assertEquals(1, f.transport.requests.size());

        f.forecast.retry();
        f.scheduler.tick();
        assertEquals(2, f.transport.requests.size());
        f.transport.last().complete(entry(WEST,f.now,10));
        assertFalse(f.forecast.snapshot().failed());
        assertFalse(f.forecast.snapshot().cached());
        assertEquals(10,f.forecast.snapshot().row().getDouble("speed"),.001);
    }

    @Test public void automaticRetryIsBoundedAndExpiredSelectionDisappears() throws Exception {
        Fixture f = new Fixture();
        f.forecast.update(WEST);
        f.scheduler.tick();
        f.transport.last().complete(null);
        f.now += 59;
        f.forecast.update(WEST);
        assertFalse(f.forecast.snapshot().pending());
        f.now += 1;
        f.forecast.update(WEST);
        assertTrue(f.forecast.snapshot().pending());
        f.scheduler.tick();
        long hour=f.now+1200;
        f.transport.last().complete(entry(WEST,f.now,2,hour,hour+3600));
        f.forecast.select(hour);
        assertEquals(1,f.forecast.snapshot().selected());
        f.now=hour;
        assertEquals(0,f.forecast.snapshot().selected());
        assertEquals(hour,f.forecast.snapshot().row().getLong("time"));
        f.now += 86_400;
        assertNull(f.forecast.snapshot().row());
        assertTrue(f.forecast.snapshot().rows().isEmpty());
    }

    @Test public void closeCancelsAndSuppressesLateCompletion() throws Exception {
        Fixture f = new Fixture();
        f.forecast.update(WEST);
        f.scheduler.tick();
        Request running=f.transport.last();
        f.forecast.close();
        assertTrue(running.cancelled);
        assertTrue(f.transport.closed);
        running.complete(entry(WEST,f.now,5));
        f.forecast.update(EAST);
        assertTrue(f.scheduler.scheduled.isEmpty());
        assertEquals(0,f.callbacks);
        assertEquals(0,f.memory.writes);
        assertNull(f.forecast.snapshot().row());
    }

    @Test public void lateWriteCannotOverwriteNewerCache() throws Exception {
        Fixture f = new Fixture();
        NativeWindForecast.store(f.store,entry(WEST,NOW,9),NOW);
        NativeWindForecast.store(f.store,entry(WEST,NOW-30,2),NOW);
        assertEquals(1,f.memory.writes);
        assertEquals(9,NativeOutdoorWeather.find(f.memory.state,WEST,NOW)
            .getJSONObject("current").getDouble("speed"),.001);
    }
}
