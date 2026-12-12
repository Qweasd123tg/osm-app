package app.sloi.map;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Converts the Petersburg GTFS extension (per-stop stage shapes) in a private
 * staging directory. Only the caller may publish the directory after success. */
public final class GtfsCatalog {
    public static final class Stats {
        public final int routes, directions, stops;
        public Stats(int routes, int directions, int stops) {
            this.routes = routes;
            this.directions = directions;
            this.stops = stops;
        }
    }

    private static final int MB = 1024 * 1024;
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,14}");
    private static final Pattern TIME = Pattern.compile("([0-9]{1,2}):([0-5][0-9]):([0-5][0-9])");
    private final Map<String, Route> routes = new LinkedHashMap<>();
    private final Map<String, Stop> stops = new LinkedHashMap<>();
    private final Map<String, Direction> trips = new HashMap<>();
    private final Map<String, Shape> shapes = new HashMap<>();
    private final BooleanSupplier cancelled;
    private final IntConsumer progress;
    private final File output;
    private int written;
    private int percent = -1;

    private GtfsCatalog(File output, BooleanSupplier cancelled, IntConsumer progress) {
        this.output = output;
        this.cancelled = cancelled;
        this.progress = progress;
    }

    public static Stats build(File archive, File output, BooleanSupplier cancelled, IntConsumer progress)
            throws IOException {
        String[] files = output.list();
        if (files == null || files.length != 0) throw new IOException("Нужен пустой каталог транспорта");
        if (archive.length() <= 0 || archive.length() > 96L * MB) throw new IOException("Некорректный размер архива транспорта");
        GtfsCatalog catalog = new GtfsCatalog(output, cancelled, progress);
        catalog.check();
        catalog.report(0);
        try (ZipFile zip = new ZipFile(archive)) {
            Map<String, ZipEntry> entries = new HashMap<>();
            long total = 0;
            if (zip.size() > 100) throw new IOException("Слишком много файлов GTFS");
            Enumeration<? extends ZipEntry> all = zip.entries();
            while (all.hasMoreElements()) {
                ZipEntry entry = all.nextElement();
                if (entry.getSize() < 0 || entry.getSize() > 512L * MB
                        || (total += entry.getSize()) > 512L * MB || entries.put(entry.getName(), entry) != null) {
                    throw new IOException("Некорректный архив GTFS");
                }
            }
            String[] names = {"routes.txt", "stops.txt", "trips.txt", "stop_times.txt", "shapes.txt"};
            int[] phases = {0, 1, 3, 8, 56, 85};
            for (int i = 0; i < names.length; i++) {
                ZipEntry entry = entries.get(names[i]);
                if (entry == null || entry.getSize() == 0) throw new IOException("Нет данных " + names[i]);
                try (GtfsCsv csv = new GtfsCsv(zip, entry, cancelled, catalog::report, phases[i], phases[i + 1])) {
                    switch (i) {
                        case 0: catalog.readRoutes(csv); break;
                        case 1: catalog.readStops(csv); break;
                        case 2: catalog.readTrips(csv); break;
                        case 3: catalog.readTimes(csv); break;
                        case 4: catalog.readShapes(csv); break;
                    }
                }
            }
        } catch (IllegalArgumentException e) {
            throw new IOException("Не удалось прочитать данные GTFS", e);
        }
        return catalog.writeCatalog();
    }

    private void check() throws IOException {
        if (cancelled.getAsBoolean()) throw new InterruptedIOException("Загрузка отменена");
    }

    private void report(int value) {
        if (value > percent) {
            percent = value;
            progress.accept(value);
        }
    }

    private static final class Route {
        final String id, type, number;
        final boolean circular;
        final Direction[] directions = new Direction[2];

        Route(String id, String type, String number, boolean circular) {
            this.id = id;
            this.type = type;
            this.number = number;
            this.circular = circular;
        }
    }

    private static final class Stop {
        final String id, name;
        final double lon, lat;
        boolean used;

        Stop(String id, String name, double lon, double lat) {
            this.id = id;
            this.name = name;
            this.lon = lon;
            this.lat = lat;
        }

        void append(StringBuilder out, String prefix) {
            out.append(",\"").append(prefix).append("Id\":").append(id)
                    .append(",\"").append(prefix).append("Name\":").append(JSONObject.quote(name))
                    .append(",\"").append(prefix).append("Latitude\":").append(lat)
                    .append(",\"").append(prefix).append("Longitude\":").append(lon);
        }
    }

    private static final class Visit {
        final int order, arrival, departure;
        final Stop stop;
        final Shape incoming;
        Visit(int order, Stop stop, Shape incoming, int arrival, int departure) {
            this.order = order;
            this.stop = stop;
            this.incoming = incoming;
            this.arrival = arrival;
            this.departure = departure;
        }
    }

    private static final class Direction {
        final ArrayList<Visit> visits = new ArrayList<>();

        // Relative running times only. Waiting at the initial terminal is not
        // part of the ride, and a malformed clock must not imply a rollover.
        void appendTimes(StringBuilder index) {
            int previous = -1;
            for (Visit stop : visits) {
                if (stop.arrival < 0 || stop.arrival < previous || stop.departure < stop.arrival) return;
                previous = stop.departure;
            }
            int start = visits.get(0).departure;
            if (visits.get(visits.size() - 1).arrival <= start) return;
            index.append(",\"seconds\":[0");
            for (int i = 1; i < visits.size(); i++) index.append(',').append(visits.get(i).arrival - start);
            index.append(']');
        }

        boolean complete() {
            visits.sort(Comparator.comparingInt(v -> v.order));
            if (visits.size() < 2 || visits.get(0).stop == null) return false;
            for (int i = 1; i < visits.size(); i++) {
                Visit visit = visits.get(i);
                if (visit.order <= visits.get(i - 1).order || visit.stop == null
                        || visit.incoming == null || !visit.incoming.valid()) return false;
            }
            return true;
        }
    }

    // Store only real stage vertices, as microdegrees (the source precision).
    // A missing, unordered or degenerate stage invalidates that direction.
    private static final class Shape {
        int[] xy = new int[16];
        int size, lastOrder = -1;
        boolean invalid;

        void add(int order, int x, int y) throws IOException {
            if (order <= lastOrder) invalid = true;
            lastOrder = order;
            if (size > 0 && xy[size - 2] == x && xy[size - 1] == y) return;
            if (size >= 16384) throw new IOException("Слишком длинный перегон GTFS");
            if (size == xy.length) xy = Arrays.copyOf(xy, size * 2);
            xy[size++] = x;
            xy[size++] = y;
        }

        boolean valid() { return !invalid && size >= 4; }

        void append(StringBuilder out) {
            for (int i = 0; i < size; i += 2) {
                if (i > 0) out.append(',');
                out.append(xy[i] / 1e6).append(' ').append(xy[i + 1] / 1e6);
            }
        }
    }

    private static double coordinate(String text, int max) throws IOException {
        double value = Double.parseDouble(text);
        if (!Double.isFinite(value) || Math.abs(value) > max) throw new IOException("Некорректные координаты GTFS");
        return value;
    }

    private static int seconds(GtfsCsv csv, int column) {
        if (column < 0) return -1;
        Matcher match = TIME.matcher(csv.text(column));
        if (!match.matches()) return -1;
        return Integer.parseInt(match.group(1)) * 3600 + Integer.parseInt(match.group(2)) * 60
                + Integer.parseInt(match.group(3));
    }

    private void readRoutes(GtfsCsv csv) throws IOException {
        int id = csv.column("route_id"), number = csv.column("route_short_name");
        int type = csv.column("transport_type"), circular = csv.column("circular");
        while (csv.next()) {
            String code = csv.text(id), kind = csv.text(type), label = csv.text(number);
            if (!kind.equals("bus") && !kind.equals("tram") && !kind.equals("trolley")) continue;
            if (!ID.matcher(code).matches() || label.isEmpty() || label.length() > 12
                    || routes.size() >= 2500 || routes.containsKey(code)) throw new IOException("Некорректный маршрут GTFS");
            routes.put(code, new Route(code, kind, label, "1".equals(csv.text(circular))));
        }
    }

    private void readStops(GtfsCsv csv) throws IOException {
        int id = csv.column("stop_id"), name = csv.column("stop_name");
        int lon = csv.column("stop_lon"), lat = csv.column("stop_lat");
        while (csv.next()) {
            String code = csv.text(id), label = csv.text(name);
            if (!ID.matcher(code).matches() || label.isEmpty() || label.length() > 240
                    || stops.size() >= 25000 || stops.containsKey(code)) throw new IOException("Некорректная остановка GTFS");
            stops.put(code, new Stop(code, label, coordinate(csv.text(lon), 180), coordinate(csv.text(lat), 85)));
        }
    }

    private void readTrips(GtfsCsv csv) throws IOException {
        int route = csv.column("route_id"), trip = csv.column("trip_id");
        int dir = csv.column("direction_id"), track = csv.column("shape_id");
        while (csv.next()) {
            Route line = routes.get(csv.text(route));
            if (line == null || csv.text(track).isEmpty()) continue;
            int index = Integer.parseInt(csv.text(dir));
            if (index != 0 && index != 1) continue;
            // ORGP repeats the same route geometry for every scheduled departure.
            // Keep one representative, not an in-memory timetable.
            if (line.directions[index] != null) continue;
            String id = csv.text(trip);
            if (id.isEmpty() || id.length() > 64 || trips.containsKey(id)) throw new IOException("Некорректный рейс GTFS");
            trips.put(id, line.directions[index] = new Direction());
        }
    }

    private void readTimes(GtfsCsv csv) throws IOException {
        int trip = csv.column("trip_id"), stop = csv.column("stop_id");
        int sequence = csv.column("stop_sequence"), shape = csv.column("shape_id");
        int arrival = csv.optionalColumn("arrival_time"), departure = csv.optionalColumn("departure_time");
        int timepoint = csv.optionalColumn("timepoint");
        int count = 0;
        while (csv.next()) {
            Direction direction = trips.get(csv.text(trip));
            if (direction == null) continue;
            if (++count > 75000 || direction.visits.size() >= 500) throw new IOException("Слишком много остановок GTFS");
            String id = csv.text(shape);
            if (id.length() > 64) throw new IOException("Некорректный идентификатор перегона");
            Shape incoming = id.isEmpty() ? null : shapes.computeIfAbsent(id, ignored -> new Shape());
            boolean approximate = timepoint >= 0 && "0".equals(csv.text(timepoint));
            direction.visits.add(new Visit(Integer.parseInt(csv.text(sequence)), stops.get(csv.text(stop)), incoming,
                    approximate ? -1 : seconds(csv, arrival), seconds(csv, departure)));
        }
    }

    private void readShapes(GtfsCsv csv) throws IOException {
        int id = csv.column("shape_id"), order = csv.column("shape_pt_sequence");
        int lon = csv.column("shape_pt_lon"), lat = csv.column("shape_pt_lat");
        int count = 0;
        while (csv.next()) {
            Shape stage = shapes.get(csv.text(id));
            if (stage == null) continue;
            if (++count > 1200000) throw new IOException("Слишком много точек GTFS");
            stage.add(Integer.parseInt(csv.text(order)), (int) Math.round(coordinate(csv.text(lon), 180) * 1e6),
                    (int) Math.round(coordinate(csv.text(lat), 85) * 1e6));
        }
    }

    private void write(String name, StringBuilder data, int limit) throws IOException {
        byte[] bytes = data.toString().getBytes(StandardCharsets.UTF_8);
        written += bytes.length;
        if (bytes.length > limit || written > 96 * MB) throw new IOException("Слишком большой каталог транспорта");
        try (FileOutputStream stream = new FileOutputStream(new File(output, name))) {
            stream.write(bytes);
        }
    }

    private Stats writeCatalog() throws IOException {
        int lines = 0, directions = 0, used = 0, done = 0;
        StringBuilder index = new StringBuilder("{\"routes\":[");
        for (Route line : routes.values()) {
            check();
            report(85 + 14 * ++done / routes.size());
            StringBuilder detail = new StringBuilder();
            for (int i = 0; i < 2; i++) {
                Direction direction = line.directions[i];
                if (direction == null || !direction.complete()) continue;
                if (detail.length() == 0) {
                    if (lines++ > 0) index.append(',');
                    index.append("{\"id\":\"").append(line.id).append("\",\"type\":\"").append(line.type)
                            .append("\",\"number\":").append(JSONObject.quote(line.number))
                            .append(",\"circular\":").append(line.circular).append(",\"directions\":[");
                    detail.append("{\"RouteId\":").append(line.id).append(",\"TransportType\":\"").append(line.type)
                            .append("\",\"Number\":").append(JSONObject.quote(line.number))
                            .append(",\"Circular\":").append(line.circular).append(",\"Directions\":[");
                } else {
                    index.append(',');
                    detail.append(',');
                }
                directions++;
                // GTFS uses 0/1; the portal's route cards use 1/2.
                index.append("{\"id\":").append(i + 1).append(",\"stops\":[");
                detail.append("{\"Direction\":").append(i + 1).append(",\"Items\":[");
                Stop previous = null;
                int order = 0;
                for (Visit visit : direction.visits) {
                    if (previous != null) {
                        index.append(',');
                        if (order > 0) detail.append(',');
                        detail.append("{\"Order\":").append(++order).append(",\"Shape\":\"");
                        visit.incoming.append(detail);
                        detail.append('"');
                        previous.append(detail, "StartStop");
                        visit.stop.append(detail, "FinishStop");
                        detail.append('}');
                        if (detail.length() > 2 * MB) throw new IOException("Слишком большая схема маршрута");
                    }
                    visit.stop.used = true;
                    index.append('"').append(visit.stop.id).append('"');
                    previous = visit.stop;
                }
                detail.append("]}");
                index.append(']');
                direction.appendTimes(index);
                index.append('}');
            }
            if (detail.length() > 0) {
                write(line.id + ".json", detail.append("]}"), 2 * MB);
                index.append("]}");
            }
        }
        if (lines == 0) throw new IOException("В архиве нет полных схем маршрутов");
        index.append("],\"stops\":{");
        for (Stop stop : stops.values()) {
            if (!stop.used) continue;
            if (used++ > 0) index.append(',');
            index.append('"').append(stop.id).append("\":[").append(JSONObject.quote(stop.name))
                    .append(',').append(stop.lon).append(',').append(stop.lat).append(']');
            if (index.length() > 4 * MB) throw new IOException("Слишком большой указатель остановок");
        }
        check();
        write("index.json", index.append("}}"), 4 * MB);
        check();
        report(100);
        return new Stats(lines, directions, used);
    }
}
