package app.sloi.map;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.List;
import java.util.function.BooleanSupplier;

/** One low-priority producer, three independently published products. An
 * optional renderer or router must never block delivery of local search. */
final class OfflineCityIndexes {
    interface Listener { void update(boolean force); }
    private static final class Stage {
        volatile String phase = "loading", error;
        volatile long current, total;

        void set(String value) { phase = value; error = null; current = total = 0; }
        void fail(Exception failure, String fallback) {
            String message = failure.getMessage();
            error = message == null || message.trim().isEmpty() ? fallback : message;
            phase = "error";
        }
        void progress(long current, long total) { this.current = current; this.total = total; }
        void describe(JSONObject result, String prefix) throws JSONException {
            result.put(key(prefix, "Phase"), phase).put(key(prefix, "Total"), total).put(key(prefix, "Current"), current);
            if (error != null) result.put(key(prefix, "Error"), error);
        }
        private static String key(String prefix, String name) {
            return prefix.isEmpty() ? name.toLowerCase(java.util.Locale.ROOT) : prefix + name;
        }
    }

    private final OfflinePlaceStore places;
    private final CityStreetStore streets;
    private final OfflineRouteStore routes;
    private final Stage search = new Stage(), map = new Stage(), routing = new Stage();

    OfflineCityIndexes(OfflinePlaceStore places, CityStreetStore streets, OfflineRouteStore routes) {
        this.places = places; this.streets = streets; this.routes = routes;
    }

    void cancel() {
        places.cancel();
        streets.cancel();
        routes.cancel();
    }

    JSONObject describe() {
        JSONObject state = places.statusJson();
        try {
            search.describe(state, "");
            map.describe(state, "street");
            routing.describe(state, "route");
            JSONObject streetMap = streets.record(), graph = routes.record();
            state.put("streetMap", streetMap == null ? JSONObject.NULL : streetMap);
            state.put("routeGraph", graph == null ? JSONObject.NULL : graph);
            return state;
        } catch (JSONException impossible) { throw new IllegalStateException(impossible); }
    }

    void prepare(List<OfflinePlaceStore.Source> sources, BooleanSupplier current, Listener listener) {
        if (!current.getAsBoolean()) return;
        search.set("loading"); map.set("loading"); routing.set("loading");
        try { streets.retain(sources); }
        catch (IOException ignored) { /* Rebuild below if needed. */ }
        if (!current.getAsBoolean()) return;
        try { routes.retain(sources); }
        catch (IOException ignored) { /* Rebuild below if needed. */ }
        if (!current.getAsBoolean()) return;
        if (streets.record() != null) map.set("ready");
        if (routes.record() != null) routing.set("ready");
        try {
            places.retainSources(sources);
            if (!current.getAsBoolean()) return;
            search.set("indexing");
            listener.update(true);
            for (OfflinePlaceStore.Source source : sources) places.ensureIndex(source, (phase, value, limit) -> {
                if (!current.getAsBoolean()) return;
                search.progress(value, limit);
                listener.update(false);
            });
            search.set("ready");
        } catch (Exception failure) { search.fail(failure, "Не удалось подготовить адреса"); }
        if (!current.getAsBoolean()) return;
        listener.update(true);
        if (sources.isEmpty()) return;
        OfflinePlaceStore.Source source = sources.get(0);
        if (streets.record() == null) {
            try {
                map.set("indexing");
                listener.update(true);
                streets.ensure(source, (value, limit) -> {
                    if (!current.getAsBoolean()) throw new IOException("Подготовка карты отменена");
                    map.progress(value, limit);
                    listener.update(false);
                });
                map.set("ready");
            } catch (Exception failure) { map.fail(failure, "Не удалось подготовить улицы"); }
            if (!current.getAsBoolean()) return;
            listener.update(true);
        }
        if (routes.record() == null) {
            try {
                routing.set("indexing");
                listener.update(true);
                routes.ensure(source, (value, limit) -> {
                    if (!current.getAsBoolean()) throw new IOException("Подготовка маршрутов отменена");
                    routing.progress(value, limit);
                    listener.update(false);
                });
                routing.set("ready");
            } catch (Exception failure) { routing.fail(failure, "Не удалось подготовить маршруты"); }
            if (current.getAsBoolean()) listener.update(true);
        }
    }
}
