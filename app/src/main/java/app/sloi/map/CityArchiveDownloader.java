package app.sloi.map;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Persists only complete, validated ranges of a single archive revision. */
final class CityArchiveDownloader {
    static final int CHUNK_BYTES = 1024 * 1024;
    static final int MAX_ATTEMPTS = 3;
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)");
    private static final Pattern STRONG_ETAG = Pattern.compile("\"[!#-~\\x80-\\xff]*\"");
    private static final Pattern CHECKSUM = Pattern.compile("[a-fA-F0-9]{32}");

    interface Connections {
        HttpURLConnection open() throws IOException;
        void close(HttpURLConnection connection);
    }
    interface Progress {
        void update(long current, long total);
        default void retry(int attempt, int totalAttempts) {}
    }
    interface CheckpointAction { void run() throws IOException; }
    interface CheckpointGuard { void run(CheckpointAction action) throws IOException; }

    static final class Resume {
        final long offset, total;
        final String validator, lastModified, checksum;

        Resume(long offset, long total, String validator, String lastModified, String checksum) {
            this.offset = offset;
            this.total = total;
            this.validator = validator;
            this.lastModified = lastModified;
            this.checksum = checksum;
        }
    }

    private static final class InvalidResponse extends IOException {
        InvalidResponse(String message) { super(message); }
    }
    private static final class RestartRequired extends IOException {}

    static String download(File target, long expected, long maximum, Connections connections,
                         Progress progress) throws IOException {
        return download(target, expected, maximum, connections, progress, null, CheckpointAction::run);
    }

    static String download(File target, long declaredSize, long maximum, Connections connections,
                           Progress progress, String checksum, CheckpointGuard guard) throws IOException {
        if (declaredSize < 0 || declaredSize > maximum) throw new IOException("Invalid city archive size");
        checkCancelled();
        Resume saved = checksum == null ? null : getResume(target, maximum);
        if (saved != null && (!checksum.equalsIgnoreCase(saved.checksum)
            || (declaredSize > 0 && declaredSize != saved.total))) saved = null;
        if (saved == null) guard.run(() -> clearResume(target));
        long offset = saved == null ? 0 : saved.offset;
        long expected = saved == null ? declaredSize : saved.total;
        String validator = saved == null ? null : saved.validator;
        String lastModified = saved == null ? null : saved.lastModified;
        progress.update(offset, expected);
        boolean restarted = false;
        try (RandomAccessFile output = new RandomAccessFile(target, "rw")) {
            // A crash may leave unconfirmed bytes after the last atomic marker.
            output.setLength(offset);
            output.seek(offset);
            ranges:
            while (expected == 0 || offset < expected) {
                boolean completed = false;
                IOException failure = null;
                for (int attempt = 0; attempt < MAX_ATTEMPTS && !completed; attempt++) {
                    checkCancelled();
                    long end = expected == 0 ? CHUNK_BYTES - 1 : Math.min(expected - 1, offset + CHUNK_BYTES - 1);
                    if (offset == 0) {
                        output.setLength(0);
                        output.seek(0);
                    }
                    HttpURLConnection connection = null;
                    boolean committingChunk = false;
                    try {
                        connection = connections.open();
                        connection.setReadTimeout(10_000);
                        connection.setRequestProperty("Range", "bytes=" + offset + "-" + end);
                        connection.setRequestProperty("Accept-Encoding", "identity");
                        if (validator != null) connection.setRequestProperty("If-Range", validator);
                        int status = connection.getResponseCode();
                        if (status == 200 || status == 206) {
                            String encoding = connection.getContentEncoding();
                            if (encoding != null && !"identity".equalsIgnoreCase(encoding))
                                throw new InvalidResponse("Unexpected content encoding for the city archive");
                        }
                        if (status == 200) {
                            long length = connection.getContentLengthLong();
                            if (offset != 0) {
                                // If-Range can intentionally return the full new revision.
                                // Reuse this response without keeping any of the previous bytes.
                                committingChunk = true;
                                guard.run(() -> clearResume(target));
                                offset = 0;
                                validator = null;
                                lastModified = null;
                                expected = declaredSize;
                                progress.update(0, length > 0 ? length : expected);
                                committingChunk = false;
                            }
                            if (length > maximum || (expected > 0 && length >= 0 && length != expected))
                                throw new InvalidResponse("City archive size changed; refresh the catalogue");
                            if (expected == 0 && length > 0) expected = length;
                            // A server without range support is allowed only at offset zero.
                            // Stage the whole attempt on disk; overwrite it before any retry.
                            output.setLength(0);
                            output.seek(0);
                            try (InputStream input = connection.getInputStream()) {
                                long done = copyFull(input, output, expected, maximum, progress);
                                progress.update(done, done);
                            }
                            return connection.getHeaderField("Last-Modified");
                        }
                        if (status != 206) {
                            if (status == 416 && offset > 0) throw new RestartRequired();
                            if (status == 429)
                                throw new InvalidResponse("BBBike rate limit (HTTP 429); retry the city download later");
                            if (status == 408 || status >= 500)
                                throw new IOException("BBBike returned HTTP " + status);
                            throw new InvalidResponse("BBBike returned HTTP " + status);
                        }
                        long[] range = parseRange(connection.getHeaderField("Content-Range"));
                        if (offset > 0 && (range[2] != expected
                            || validator != null && !validator.equals(connection.getHeaderField(validator.startsWith("\"") ? "ETag" : "Last-Modified"))))
                            throw new RestartRequired();
                        if (range[0] != offset || range[1] != Math.min(end, range[2] - 1)
                            || (expected > 0 && range[2] != expected) || range[2] > maximum)
                            throw new InvalidResponse("BBBike returned an inconsistent archive range");
                        expected = range[2];
                        long length = connection.getContentLengthLong();
                        int required = (int) (range[1] - offset + 1);
                        if (length >= 0 && length != required)
                            throw new InvalidResponse("BBBike returned an inconsistent range length");
                        if (offset == 0) {
                            lastModified = httpDate(connection.getHeaderField("Last-Modified"));
                            String etag = connection.getHeaderField("ETag");
                            validator = strongEtag(etag) ? etag
                                : etag == null && strongDate(lastModified, connection.getHeaderField("Date")) ? lastModified : null;
                        }
                        byte[] chunk;
                        try (InputStream input = connection.getInputStream()) {
                            chunk = readChunk(input, required, offset, expected, progress);
                        }
                        checkCancelled();
                        committingChunk = true;
                        output.write(chunk);
                        offset += chunk.length;
                        if (checksum != null && validator != null) {
                            output.getFD().sync();
                            saveResume(target, new Resume(offset, expected, validator, lastModified, checksum), guard);
                        }
                        progress.update(offset, expected);
                        completed = true;
                    } catch (RestartRequired error) {
                        guard.run(() -> clearResume(target));
                        if (restarted) throw new InvalidResponse("City archive changed during download");
                        restarted = true;
                        offset = 0;
                        expected = declaredSize;
                        validator = null;
                        lastModified = null;
                        progress.update(0, expected);
                        continue ranges;
                    } catch (InvalidResponse error) {
                        throw error;
                    } catch (IOException error) {
                        checkCancelled();
                        if (committingChunk) throw error;
                        failure = error;
                    } finally {
                        if (connection != null) connections.close(connection);
                    }
                    if (failure != null && !completed && attempt + 1 < MAX_ATTEMPTS) {
                        checkCancelled();
                        progress.retry(attempt + 2, MAX_ATTEMPTS);
                    }
                }
                if (!completed) throw new IOException("City archive transfer stalled or failed after "
                    + MAX_ATTEMPTS + " attempts at " + offset + " bytes; check the network and retry", failure);
            }
        }
        return lastModified;
    }

    static Resume getResume(File target, long maximum) {
        File marker = resumeMarker(target);
        if (!marker.isFile() || marker.length() > 8192 || !target.isFile()) return null;
        try (DataInputStream input = new DataInputStream(new FileInputStream(marker))) {
            if (input.readInt() != 1) return null;
            long offset = input.readLong(), total = input.readLong();
            String validator = input.readUTF(), lastModified = input.readUTF(), checksum = input.readUTF();
            if (offset <= 0 || total < offset || total > maximum || target.length() < offset
                || offset != total && offset % CHUNK_BYTES != 0
                || !strongEtag(validator) && httpDate(validator) == null || !CHECKSUM.matcher(checksum).matches()
                || input.read() != -1) return null;
            return new Resume(offset, total, validator, httpDate(lastModified), checksum);
        } catch (IOException error) { return null; }
    }

    private static void saveResume(File target, Resume resume, CheckpointGuard guard) throws IOException {
        File marker = resumeMarker(target), temporary = new File(marker.getPath() + ".tmp");
        try {
            try (FileOutputStream file = new FileOutputStream(temporary);
                 DataOutputStream output = new DataOutputStream(file)) {
                output.writeInt(1);
                output.writeLong(resume.offset);
                output.writeLong(resume.total);
                output.writeUTF(resume.validator);
                output.writeUTF(resume.lastModified == null ? "" : resume.lastModified);
                output.writeUTF(resume.checksum);
                output.flush();
                file.getFD().sync();
            }
            guard.run(() -> Files.move(temporary.toPath(), marker.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING));
        } finally { Files.deleteIfExists(temporary.toPath()); }
    }

    static void clearResume(File target) throws IOException { Files.deleteIfExists(resumeMarker(target).toPath()); }
    static File resumeMarker(File target) { return new File(target.getPath() + ".resume"); }
    private static boolean strongEtag(String etag) {
        return etag != null && etag.length() <= 4096 && STRONG_ETAG.matcher(etag).matches();
    }
    private static String httpDate(String value) {
        return parseHttpDate(value) == null ? null : value;
    }
    private static ZonedDateTime parseHttpDate(String value) {
        if (value == null || value.length() > 32 || !value.endsWith(" GMT")) return null;
        try { return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME); }
        catch (DateTimeParseException error) { return null; }
    }
    private static boolean strongDate(String modified, String responseDate) {
        ZonedDateTime lastChange = parseHttpDate(modified), sentAt = parseHttpDate(responseDate);
        // Require a clear clock margin before treating Last-Modified as strong.
        return lastChange != null && sentAt != null && !sentAt.isBefore(lastChange.plusSeconds(60));
    }

    private static long[] parseRange(String header) throws IOException {
        Matcher match = CONTENT_RANGE.matcher(header == null ? "" : header.trim());
        if (!match.matches()) throw new InvalidResponse("BBBike did not provide a valid Content-Range");
        try {
            long start = Long.parseLong(match.group(1)), end = Long.parseLong(match.group(2)), total = Long.parseLong(match.group(3));
            if (start < 0 || end < start || total <= end) throw new NumberFormatException();
            return new long[] {start, end, total};
        } catch (NumberFormatException error) { throw new InvalidResponse("Invalid archive range bounds"); }
    }

    private static byte[] readChunk(InputStream input, int required, long offset, long total,
                                    Progress progress) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream(required);
        byte[] buffer = new byte[32768];
        for (int count; (count = input.read(buffer)) != -1;) {
            checkCancelled();
            if (count > required - output.size()) throw new InvalidResponse("Archive range exceeds declared bounds");
            output.write(buffer, 0, count);
            progress.update(offset + output.size(), total);
        }
        if (output.size() != required) throw new IOException("Incomplete city archive range");
        return output.toByteArray();
    }

    private static long copyFull(InputStream input, RandomAccessFile output, long expected,
                                 long maximum, Progress progress) throws IOException {
        byte[] buffer = new byte[32768];
        long done = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            checkCancelled();
            if (count > maximum - done || (expected > 0 && count > expected - done))
                throw new InvalidResponse("City archive exceeds declared size");
            output.write(buffer, 0, count);
            done += count;
            progress.update(done, expected);
        }
        if (done == 0 || (expected > 0 && done != expected)) throw new IOException("Incomplete city archive");
        return done;
    }

    private static void checkCancelled() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("City archive download cancelled");
    }
}
