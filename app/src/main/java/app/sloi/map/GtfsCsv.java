package app.sloi.map;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.InterruptedIOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Bounded UTF-8 CSV cursor for the portal's GTFS files. Reuses the record buffer
 * so the millions of unused stop times do not allocate strings for every cell. */
final class GtfsCsv implements AutoCloseable {
    private final char[] input = new char[32768], row = new char[8192];
    private final int[] starts = new int[64], lengths = new int[64];
    private final Map<String, Integer> header = new HashMap<>();
    private final Reader reader;
    private final String name;
    private int position, end, fields;

    GtfsCsv(ZipFile zip, ZipEntry entry, BooleanSupplier cancelled, IntConsumer progress,
            int begin, int finish) throws IOException {
        name = entry.getName();
        InputStream checked = new FilterInputStream(zip.getInputStream(entry)) {
            final CRC32 crc = new CRC32();
            long count;
            int reported = -1;

            @Override public int read(byte[] buffer, int offset, int size) throws IOException {
                if (cancelled.getAsBoolean()) throw new InterruptedIOException("Загрузка отменена");
                int n = super.read(buffer, offset, size);
                if (n < 0) {
                    if (count != entry.getSize() || crc.getValue() != entry.getCrc()) {
                        throw new IOException("Повреждён файл " + name);
                    }
                } else {
                    count += n;
                    if (count > entry.getSize()) throw new IOException("Превышен размер " + name);
                    crc.update(buffer, offset, n);
                    int percent = begin + (int) ((finish - begin) * count / entry.getSize());
                    if (percent > reported) progress.accept(reported = percent);
                }
                return n;
            }
        };
        reader = new InputStreamReader(checked, StandardCharsets.UTF_8.newDecoder());
        try {
            if (!next()) throw invalid();
            for (int i = 0; i < fields; i++) {
                String key = text(i);
                if (key.isEmpty() || header.put(key, i) != null) throw invalid();
            }
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    int column(String key) throws IOException {
        Integer column = header.get(key);
        if (column == null) throw new IOException("Нет столбца " + key + " в " + name);
        return column;
    }

    int optionalColumn(String key) { return header.getOrDefault(key, -1); }

    String text(int index) {
        return new String(row, starts[index], lengths[index]).trim();
    }

    private int read() throws IOException {
        if (position == end) {
            end = reader.read(input);
            position = 0;
        }
        return end < 0 ? -1 : input[position++];
    }

    boolean next() throws IOException {
        int size = 0;
        fields = 0;
        starts[0] = 0;
        boolean quoted = false, closed = false;
        for (;;) {
            int ch = read();
            if (ch == 0xfeff && header.isEmpty() && size == 0 && fields == 0) continue;
            if (quoted) {
                if (ch < 0) throw invalid();
                if (ch == '"') {
                    quoted = false;
                    closed = true;
                    continue;
                }
            } else if (ch == ',' || ch == '\n' || ch == '\r' || ch < 0) {
                if (ch != ',' && fields == 0 && size == 0 && !closed) {
                    if (ch < 0) return false;
                    continue;
                }
                lengths[fields] = size - starts[fields];
                ++fields;
                if (ch != ',') {
                    if (!header.isEmpty() && fields != header.size()) throw invalid();
                    return true;
                }
                if (fields == starts.length) throw invalid();
                starts[fields] = size;
                closed = false;
                continue;
            } else if (ch == '"') {
                if (!closed && size != starts[fields]) throw invalid();
                quoted = true;
                if (!closed) continue;
                closed = false;
            } else if (closed) throw invalid();
            if (size == row.length || ch == 0) throw invalid();
            row[size++] = (char) ch;
        }
    }

    private IOException invalid() { return new IOException("Некорректная таблица " + name); }

    @Override public void close() throws IOException { reader.close(); }
}
