package app.sloi.map;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.zip.CRC32;

/** Immutable CSR. Little-endian header, (lat, lon, first arc) rows, sentinel, then (target, walk, bike). */
final class StreetGraph implements AutoCloseable {
    private static final int MAGIC = 0x31474c53; // SLG1
    private static final int VERSION = 2;
    private static final int DRAWBRIDGE = 1 << 31; // high bit of the target word
    private static final int HEADER = 28, ROW = 12, ARC = 6;
    // Bound the pre-sort array to 32 MB even for a source made of disjoint ways.
    private static final int MAX_SEGMENTS = 3_000_000, MAX_KEYS = 4_000_000;
    private final int vertices, arcBase;
    private ByteBuffer data;

    StreetGraph(File file) throws IOException {
        checkInterrupted();
        try (FileInputStream input = new FileInputStream(file)) {
            FileChannel channel = input.getChannel();
            long size = channel.size();
            if (size < arcBase(0) || size > arcBase(MAX_KEYS) + ARC * MAX_SEGMENTS * 2) {
                throw new IOException("Неверный размер графа улиц");
            }
            data = channel.map(FileChannel.MapMode.READ_ONLY, 0, size).order(ByteOrder.LITTLE_ENDIAN);
        }
        if (data.getInt(0) != MAGIC || data.getInt(4) != VERSION) {
            throw new IOException("Неизвестный формат графа улиц");
        }
        vertices = data.getInt(8);
        int arcs = data.getInt(12);
        arcBase = arcBase(vertices);
        if (vertices < 0 || vertices > MAX_KEYS || arcs < 0 || arcs > 2 * MAX_SEGMENTS
                || data.capacity() != arcBase + ARC * arcs || start(0) != 0 || start(vertices) != arcs
                || maxLatDeltaE7() < 0 || maxLatDeltaE7() > 1_800_000_000 || maxLonDeltaE7() < 0
                || checksum(data) != data.getInt(24)) {
            throw new IOException("Повреждён граф улиц");
        }
    }

    private static int arcBase(int count) { return HEADER + ROW * count + 4; }
    private static int offset(int vertex) { return HEADER + ROW * vertex + 8; }
    int vertices() { return vertices; }
    int maxLatDeltaE7() { return data.getInt(16); }
    int maxLonDeltaE7() { return data.getInt(20); }
    int latE7(int vertex) { return data.getInt(HEADER + ROW * vertex); }
    int lonE7(int vertex) { return data.getInt(HEADER + ROW * vertex + 4); }
    int start(int vertex) { return data.getInt(vertex == vertices ? arcBase - 4 : offset(vertex)); }
    int target(int arc) { return data.getInt(arcBase + ARC * arc) & ~DRAWBRIDGE; }
    boolean drawbridge(int arc) { return (data.getInt(arcBase + ARC * arc) & DRAWBRIDGE) != 0; }
    int cost(int arc, boolean cycling) { return data.get(arcBase + ARC * arc + (cycling ? 5 : 4)) & 255; }

    // A bounded, per-graph cache of ordered source vertices. A source is
    // retained if any directed arc can reach the padded query rectangle.
    static final class SnapArea {
        final double x, y, radiusX, radiusY;
        private int[] sources = new int[512];
        private int size;

        SnapArea(double x, double y, double radiusX, double radiusY) {
            this.x = x;
            this.y = y;
            this.radiusX = radiusX;
            this.radiusY = radiusY;
        }

        boolean add(int vertex) {
            // Eight arrays of at most 64 KiB. Discard a dense area in full;
            // the caller still evaluates the remaining vertices on this miss.
            if (size == 16_384) return false;
            if (size == sources.length) sources = Arrays.copyOf(sources, size * 2);
            sources[size++] = vertex;
            return true;
        }

        int size() { return size; }
        int source(int index) { return sources[index]; }
    }

    private final SnapArea[] areas = new SnapArea[8];
    final LocalPathfinder.SnapCache snaps = new LocalPathfinder.SnapCache();
    private int nextArea;

    synchronized SnapArea area(double x, double y) {
        for (SnapArea a : areas) {
            if (a != null && Math.abs(x - a.x) <= a.radiusX && Math.abs(y - a.y) <= a.radiusY) return a;
        }
        return null;
    }

    synchronized void remember(SnapArea area) {
        if (data == null) return;
        areas[nextArea] = area;
        nextArea = (nextArea + 1) % areas.length;
    }

    @Override public synchronized void close() {
        data = null;
        Arrays.fill(areas, null);
        snaps.clear();
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Работа с графом прервана");
    }

    private static int checksum(ByteBuffer source) throws IOException {
        CRC32 crc = new CRC32();
        ByteBuffer bytes = source.duplicate();
        bytes.position(0).limit(24);
        crc.update(bytes);
        bytes.limit(source.capacity()).position(HEADER);
        while (bytes.hasRemaining()) {
            checkInterrupted();
            bytes.limit(Math.min(bytes.capacity(), bytes.position() + 256 * 1024));
            crc.update(bytes);
            bytes.limit(bytes.capacity());
        }
        return (int) crc.getValue();
    }

    static final class Builder implements AutoCloseable {
        private static final int RECORD = 21; // two packed coordinates, flags, four unsigned costs
        private final ByteBuffer batch = ByteBuffer.allocate(RECORD * 4096);
        private final File temporary, spool;
        private final RandomAccessFile records;
        private int segments, arcs, keys, maxLat, maxLon;
        private long previous = Long.MIN_VALUE;
        private boolean done;

        Builder(File temporary) throws IOException {
            if (temporary.length() != 0) throw new IOException("Граф улиц уже существует");
            this.temporary = temporary;
            spool = File.createTempFile("street-segments-", ".tmp", temporary.getAbsoluteFile().getParentFile());
            try {
                records = new RandomAccessFile(spool, "rw");
            } catch (IOException failure) {
                spool.delete();
                throw failure;
            }
        }

        private static long key(int lon, int lat) throws IOException {
            if (lon < -1_800_000_000 || lon > 1_800_000_000 || lat < -900_000_000 || lat > 900_000_000) {
                throw new IOException("Неверные координаты улицы");
            }
            // Unsigned low half preserves signed longitude order within a latitude.
            return ((long) lat << 32) | ((lon ^ Integer.MIN_VALUE) & 0xffffffffL);
        }

        private static int costPair(int walk, int bike) throws IOException {
            if ((walk != 0 && (walk < 100 || walk > 255)) || (bike != 0 && (bike < 100 || bike > 255))) {
                throw new IOException("Неверная стоимость маршрута");
            }
            return walk | (bike << 8);
        }

        void addSegment(int lonA, int latA, int lonB, int latB,
                        int walkForward, int walkBackward, int cycleForward, int cycleBackward) throws IOException {
            addSegment(lonA, latA, lonB, latB, walkForward, walkBackward, cycleForward, cycleBackward, false);
        }

        void addSegment(int lonA, int latA, int lonB, int latB,
                        int walkForward, int walkBackward, int cycleForward, int cycleBackward,
                        boolean drawbridge) throws IOException {
            if (done) throw new IOException("Сборка графа завершена");
            checkInterrupted();
            int forward = costPair(walkForward, cycleForward);
            int backward = costPair(walkBackward, cycleBackward);
            if ((forward | backward) == 0 || (lonA == lonB && latA == latB)) return;
            long a = key(lonA, latA), b = key(lonB, latB);
            int added = previous == a ? 1 : 2;
            if (segments >= MAX_SEGMENTS || keys + added > MAX_KEYS) {
                throw new IOException("Слишком много сегментов улиц");
            }
            if (!batch.hasRemaining()) flush();
            batch.putLong(a).putLong(b).put((byte) (drawbridge ? 1 : 0));
            batch.putShort((short) forward).putShort((short) backward);
            keys += added;
            previous = b;
            segments++;
            if (forward != 0) arcs++;
            if (backward != 0) arcs++;
            maxLat = Math.max(maxLat, Math.abs(latA - latB));
            maxLon = (int) Math.min(Integer.MAX_VALUE, Math.max(maxLon, Math.abs((long) lonA - lonB)));
        }

        private void flush() throws IOException {
            batch.flip();
            while (batch.hasRemaining()) records.getChannel().write(batch);
            batch.clear();
        }

        private void readBatch(int first) throws IOException {
            checkInterrupted();
            if (first == 0) records.seek(0);
            int bytes = Math.min(batch.capacity(), (segments - first) * RECORD);
            records.readFully(batch.array(), 0, bytes);
            batch.clear().limit(bytes);
        }

        int finish() throws IOException {
            if (done) throw new IOException("Сборка графа завершена");
            done = true;
            try {
                checkInterrupted();
                flush();
                // A continuous way contributes only one new key per segment after the first.
                long[] points = new long[keys];
                long last = Long.MIN_VALUE;
                for (int i = 0, p = 0; i < segments;) {
                    readBatch(i);
                    while (batch.hasRemaining()) {
                        long a = batch.getLong(), b = batch.getLong();
                        batch.get();
                        batch.getInt();
                        if (last != a) points[p++] = a;
                        points[p++] = b;
                        last = b;
                        i++;
                    }
                }
                checkInterrupted();
                Arrays.sort(points);
                checkInterrupted();
                int n = 0;
                for (long point : points) {
                    if (n == 0 || points[n - 1] != point) points[n++] = point;
                }
                writeGraph(points, n);
                return n;
            } finally {
                close();
            }
        }

        private void writeGraph(long[] points, int n) throws IOException {
            int base = arcBase(n), size = base + arcs * ARC;
            try (RandomAccessFile file = new RandomAccessFile(temporary, "rw")) {
                // Allocate real blocks before mapping. A sparse file can SIGBUS on a full volume.
                Arrays.fill(batch.array(), (byte) 0);
                for (int left = size; left > 0; left -= batch.capacity()) {
                    checkInterrupted();
                    file.write(batch.array(), 0, Math.min(left, batch.capacity()));
                }
                MappedByteBuffer out = file.getChannel().map(FileChannel.MapMode.READ_WRITE, 0, size);
                out.order(ByteOrder.LITTLE_ENDIAN);
                out.putInt(MAGIC).putInt(VERSION).putInt(n).putInt(arcs).putInt(maxLat).putInt(maxLon);
                pass(points, n, out, false);
                // Replace degree counts by exclusive ends. Fill backwards so ends become starts.
                int end = 0;
                for (int v = 0; v < n; v++) {
                    if ((v & 8191) == 0) checkInterrupted();
                    int pos = offset(v);
                    end += out.getInt(pos);
                    out.putInt(pos - 8, (int) (points[v] >> 32));
                    out.putInt(pos - 4, (int) points[v] ^ Integer.MIN_VALUE);
                    out.putInt(pos, end);
                }
                out.putInt(base - 4, end);
                pass(points, n, out, true);
                out.putInt(24, checksum(out));
                out.force();
                checkInterrupted();
            }
        }

        private void pass(long[] points, int n, ByteBuffer out, boolean fill) throws IOException {
            long last = Long.MIN_VALUE;
            int lastId = -1;
            for (int i = 0; i < segments;) {
                readBatch(i);
                while (batch.hasRemaining()) {
                    long a = batch.getLong(), b = batch.getLong();
                    int from = a == last ? lastId : Arrays.binarySearch(points, 0, n, a);
                    int to = Arrays.binarySearch(points, 0, n, b);
                    int flag = batch.get() != 0 ? DRAWBRIDGE : 0;
                    arc(out, arcBase(n), from, to | flag, batch.getShort(), fill);
                    arc(out, arcBase(n), to, from | flag, batch.getShort(), fill);
                    last = b;
                    lastId = to;
                    i++;
                }
            }
        }

        private static void arc(ByteBuffer out, int base, int from, int to, short costs, boolean fill) {
            if (costs == 0) return;
            int index = offset(from), cursor = out.getInt(index);
            out.putInt(index, fill ? cursor - 1 : cursor + 1);
            if (fill) {
                int pos = base + (cursor - 1) * ARC;
                out.putInt(pos, to);
                out.putShort(pos + 4, costs);
            }
        }

        @Override public void close() {
            done = true;
            try { records.close(); } catch (IOException ignored) {}
            spool.delete();
        }
    }
}
