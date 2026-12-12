package app.sloi.map;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public final class CityArchiveDownloaderTest {
    static final String CHECKSUM = "3410cd82822424350035ecf99a96e282";
    static final int CHUNK = CityArchiveDownloader.CHUNK_BYTES;
    static final long LIMIT = 5L * CHUNK;
    private static byte[] payload(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) data[i] = (byte) (i * 31 + i / 251);
        return data;
    }

    private static class Server implements CityArchiveDownloader.Connections {
        final byte[] data;
        final List<String> ranges = new ArrayList<>();
        final List<Integer> timeouts = new ArrayList<>();
        final List<String> validators = new ArrayList<>();
        int opened, closed, forcedStatus;
        long failFrom = Long.MAX_VALUE;
        String etag = "\"revision-one\"";
        String lastModified, responseDate;
        boolean full, fullAfterFirst, failFirst, failOnce, failAlways, malformed, oversize, cancel, weakEtag, omitValidator;
        Server(byte[] data) { this.data = data; }
        @Override public HttpURLConnection open() throws IOException {
            int attempt = ++opened;
            return new HttpURLConnection(new URL("https://example.test/city.zip")) {
                long start, end;
                private boolean fullResponse() { return full || (fullAfterFirst && attempt > 1); }
                @Override public int getResponseCode() {
                    String range = getRequestProperty("Range");
                    ranges.add(range);
                    validators.add(getRequestProperty("If-Range"));
                    String[] parts = range.substring(6).split("-");
                    start = Long.parseLong(parts[0]); end = Math.min(data.length - 1L, Long.parseLong(parts[1]));
                    return forcedStatus != 0 ? forcedStatus : fullResponse() ? 200 : start >= data.length ? 416 : 206;
                }
                @Override public long getContentLengthLong() { return fullResponse() ? data.length : end - start + 1; }
                @Override public String getHeaderField(String name) {
                    if (name.equals("ETag")) return omitValidator ? null : weakEtag ? "W/\"revision-one\"" : etag;
                    if (name.equals("Last-Modified")) return lastModified;
                    if (name.equals("Date")) return responseDate;
                    if (!name.equals("Content-Range")) return null;
                    return "bytes " + (malformed ? start + 1 : start) + "-" + end + "/" + (oversize ? data.length + 1L : data.length);
                }
                @Override public InputStream getInputStream() {
                    byte[] body = fullResponse() ? data : Arrays.copyOfRange(data, (int) start, (int) end + 1);
                    if (cancel || failAlways || start >= failFrom || (failFirst && attempt == 1) || (failOnce && attempt == 2)) {
                        return new ByteArrayInputStream(body) {
                            int reads;
                            @Override public synchronized int read(byte[] buffer, int offset, int length) {
                                if (reads++ == 1) {
                                    if (cancel) Thread.currentThread().interrupt();
                                    throw new ReadFailure();
                                }
                                return super.read(buffer, offset, Math.min(length, 100));
                            }
                        };
                    }
                    return new ByteArrayInputStream(body);
                }
                @Override public void disconnect() {}
                @Override public boolean usingProxy() { return false; }
                @Override public void connect() {}
            };
        }
        @Override public void close(HttpURLConnection connection) { closed++; timeouts.add(connection.getReadTimeout()); connection.disconnect(); }
    }

    // ByteArrayInputStream cannot declare IOException on its override. Translate
    // it through a separate wrapper below, preserving a real checked read error.
    private static final class ReadFailure extends RuntimeException {}
    private static CityArchiveDownloader.Connections checked(Server server) {
        return new CityArchiveDownloader.Connections() {
            @Override public HttpURLConnection open() throws IOException {
                HttpURLConnection original = server.open();
                return new HttpURLConnection(new URL("https://example.test/city.zip")) {
                    @Override public void setRequestProperty(String k, String v) { original.setRequestProperty(k, v); }
                    @Override public int getResponseCode() throws IOException { return original.getResponseCode(); }
                    @Override public String getHeaderField(String name) { return original.getHeaderField(name); }
                    @Override public long getContentLengthLong() { return original.getContentLengthLong(); }
                    @Override public InputStream getInputStream() throws IOException {
                        InputStream input = original.getInputStream();
                        return new InputStream() {
                            @Override public int read() throws IOException { return input.read(); }
                            @Override public int read(byte[] b, int off, int len) throws IOException {
                                try { return input.read(b, off, len); }
                                catch (ReadFailure error) { throw new IOException("Simulated partial socket failure"); }
                            }
                            @Override public void close() throws IOException { input.close(); }
                        };
                    }
                    @Override public void disconnect() { original.disconnect(); }
                    @Override public boolean usingProxy() { return false; }
                    @Override public void connect() {}
                };
            }
            @Override public void close(HttpURLConnection c) { server.close(c); }
        };
    }

    @Test public void reconstructsArchiveFromValidatedRangesAndClosesEveryConnection() throws Exception {
        Server server = new Server(payload(2 * CityArchiveDownloader.CHUNK_BYTES + 123));
        File target = File.createTempFile("city-range-", ".zip");
        List<Long> progress = new ArrayList<>();
        try {
            CityArchiveDownloader.download(target, server.data.length, server.data.length, checked(server), (current,total) -> progress.add(current));
            assertArrayEquals(server.data, Files.readAllBytes(target.toPath()));
            assertEquals(3, server.opened); assertEquals(server.opened, server.closed);
            assertEquals(Arrays.asList(10000,10000,10000),server.timeouts);
            assertEquals("bytes=0-1048575", server.ranges.get(0));
            assertEquals(Long.valueOf(0), progress.get(0));
            assertEquals(Long.valueOf(server.data.length), progress.get(progress.size()-1));
        } finally { target.delete(); }
    }

    @Test public void retriesPartialSecondRangeWithoutDuplicatingCommittedBytes() throws Exception {
        Server server = new Server(payload(CityArchiveDownloader.CHUNK_BYTES + 123)); server.failOnce = true;
        File target = File.createTempFile("city-range-", ".zip");
        List<Long> updates = new ArrayList<>();
        List<Integer> retryAttempts = new ArrayList<>();
        try {
            CityArchiveDownloader.download(target, server.data.length, server.data.length, checked(server),
                new CityArchiveDownloader.Progress() {
                    @Override public void update(long a, long b) { updates.add(a); }
                    @Override public void retry(int attempt, int total) {
                        assertEquals(3, total);
                        retryAttempts.add(attempt);
                    }
                });
            assertArrayEquals(server.data, Files.readAllBytes(target.toPath()));
            assertEquals(3, server.opened); assertEquals(server.opened, server.closed);
            assertEquals(server.ranges.get(1), server.ranges.get(2));
            assertEquals(java.util.Collections.singletonList(2), retryAttempts);
            assertTrue("Partial data must be visible before a stalled range is committed",
                updates.contains((long)CityArchiveDownloader.CHUNK_BYTES + 100));
        } finally { target.delete(); }
    }

    @Test public void derivesLiveLengthFromRangesWithoutAHeadOrCatalogueSize() throws Exception {
        for (int length : new int[]{1024, CityArchiveDownloader.CHUNK_BYTES + 123}) {
            Server server = new Server(payload(length));
            File target = File.createTempFile("city-range-", ".zip");
            List<Long> totals = new ArrayList<>();
            try {
                CityArchiveDownloader.download(target, 0, 2L * CityArchiveDownloader.CHUNK_BYTES, checked(server),
                    (current, total) -> totals.add(total));
                assertEquals("bytes=0-1048575", server.ranges.get(0));
                assertArrayEquals(server.data, Files.readAllBytes(target.toPath()));
                assertEquals(Long.valueOf(0), totals.get(0));
                assertEquals(Long.valueOf(length), totals.get(totals.size() - 1));
            } finally { target.delete(); }
        }
    }

    @Test public void weakEtagCannotBeUsedForIfRangeOrDurableResume() throws Exception {
        Server server = new Server(payload(CityArchiveDownloader.CHUNK_BYTES + 123));
        server.weakEtag = true;
        server.lastModified = "Sun, 06 Dec 2026 05:49:28 GMT";
        server.responseDate = "Fri, 11 Dec 2026 22:17:25 GMT";
        File target = File.createTempFile("city-range-", ".zip");
        try {
            downloadWithCheckpoint(target, server, CHECKSUM, (a,b) -> {});
            assertEquals(Arrays.asList(null, null), server.validators);
            assertNull(CityArchiveDownloader.getResume(target, LIMIT));
            assertArrayEquals(server.data, Files.readAllBytes(target.toPath()));
        } finally { target.delete(); }
    }

    @Test public void strongLastModifiedDateCanResumeAfterRestartWithoutAnEtag() throws Exception {
        byte[] data = payload(2 * CHUNK);
        String modified = "Sun, 06 Dec 2026 05:49:28 GMT";
        File target = File.createTempFile("city-range-", ".zip");
        try {
            Server first = new Server(data);
            first.omitValidator = true;
            first.lastModified = modified;
            first.responseDate = "Fri, 11 Dec 2026 22:17:25 GMT";
            first.failFrom = CHUNK;
            assertThrows(IOException.class, () -> downloadWithCheckpoint(target, first, CHECKSUM, (a,b) -> {}));
            Server next = new Server(data);
            next.omitValidator = true;
            next.lastModified = modified;
            downloadWithCheckpoint(target, next, CHECKSUM, (a,b) -> {});
            assertEquals(Arrays.asList(modified), next.validators);
            assertArrayEquals(data, Files.readAllBytes(target.toPath()));
        } finally {
            CityArchiveDownloader.clearResume(target);
            target.delete();
        }
    }

    @Test public void supportsServerIgnoringRangesOnlyFromOffsetZero() throws Exception {
        Server server = new Server(payload(1000)); server.full = true;
        File target = File.createTempFile("city-range-", ".zip");
        try {
            CityArchiveDownloader.download(target, 1000, 1000, checked(server), (a,b) -> {});
            assertArrayEquals(server.data, Files.readAllBytes(target.toPath()));
            assertEquals(1, server.closed);
        } finally { target.delete(); }
    }

    @Test public void neverAppendsAFullResponseToAnAlreadyCommittedRange() throws Exception {
        Server server = new Server(payload(CityArchiveDownloader.CHUNK_BYTES + 123));
        server.fullAfterFirst = true;
        File target = File.createTempFile("city-range-", ".zip");
        try {
            CityArchiveDownloader.download(target,server.data.length,server.data.length,checked(server),(a,b)->{});
            assertEquals(2, server.opened); assertEquals(2, server.closed);
            assertArrayEquals(server.data,Files.readAllBytes(target.toPath()));
        } finally { target.delete(); }
    }

    private static void downloadWithCheckpoint(File file, Server server, String checksum, CityArchiveDownloader.Progress progress) throws IOException {
        CityArchiveDownloader.download(file, 0, LIMIT, checked(server), progress, checksum,
            CityArchiveDownloader.CheckpointAction::run);
    }

    static void interruptedZip(File file, byte[] data, boolean missingValidator) throws Exception {
        Server first = new Server(data);
        first.failFrom = CHUNK;
        first.omitValidator = missingValidator;
        assertThrows(IOException.class, () -> downloadWithCheckpoint(file, first, CHECKSUM, (a,b) -> {}));
        assertEquals(CHUNK, file.length());
    }

    @Test public void durableCheckpointResumesConfirmedRangesAndTruncatesCrashTail() throws Exception {
        byte[] data = payload(2 * CHUNK + 123);
        File target = File.createTempFile("city-resume-", ".zip");
        try {
            interruptedZip(target, data, false);
            assertEquals(CHUNK, CityArchiveDownloader.getResume(target, LIMIT).offset);
            try (RandomAccessFile file = new RandomAccessFile(target, "rw")) {
                file.seek(CHUNK);
                file.write(new byte[1234]);
            }
            Server next = new Server(data);
            List<Long> progress = new ArrayList<>();
            downloadWithCheckpoint(target, next, CHECKSUM, (current,total) -> progress.add(current));
            assertEquals(Long.valueOf(CHUNK), progress.get(0));
            assertEquals("bytes=1048576-2097151", next.ranges.get(0));
            assertEquals("\"revision-one\"", next.validators.get(0));
            assertArrayEquals(data, Files.readAllBytes(target.toPath()));
            assertEquals(data.length, CityArchiveDownloader.getResume(target, LIMIT).offset);
            Server afterComplete = new Server(data);
            downloadWithCheckpoint(target, afterComplete, CHECKSUM, (a,b) -> {});
            assertEquals(0, afterComplete.opened);
        } finally {
            CityArchiveDownloader.clearResume(target);
            target.delete();
        }
    }

    @Test public void successfulFullFallbackUsesItsOwnBodyWithoutAnExtraRequest() throws Exception {
        byte[] before = payload(2 * CHUNK), after = payload(CHUNK + 456);
        after[0] = 42;
        File target = File.createTempFile("city-resume-", ".zip");
        try {
            interruptedZip(target, before, false);
            Server next = new Server(after);
            next.full = true;
            downloadWithCheckpoint(target, next, CHECKSUM, (a,b) -> {});
            assertEquals(Arrays.asList("bytes=1048576-2097151"), next.ranges);
            assertNull(CityArchiveDownloader.getResume(target, LIMIT));
            assertArrayEquals(after, Files.readAllBytes(target.toPath()));
        } finally {
            CityArchiveDownloader.clearResume(target);
            target.delete();
        }
    }

    @Test public void startsAtZeroIfResumedResponseHasAnotherRevisionOrLengthOrRangeUnsatisfiable() throws Exception {
        byte[] before = payload(2 * CHUNK);
        for (int replacementLength : new int[]{2 * CHUNK, CHUNK + 42, 123}) {
            File target = File.createTempFile("city-resume-", ".zip");
            try {
                interruptedZip(target, before, false);
                byte[] newRevision = payload(replacementLength);
                newRevision[0] = 42;
                Server changed = new Server(newRevision);
                if (replacementLength == before.length) changed.etag = "\"revision-two\"";
                downloadWithCheckpoint(target, changed, CHECKSUM, (a,b) -> {});
                assertEquals("bytes=1048576-2097151", changed.ranges.get(0));
                assertEquals("bytes=0-1048575", changed.ranges.get(1));
                assertNull(changed.validators.get(1));
                assertArrayEquals(newRevision, Files.readAllBytes(target.toPath()));
            } finally {
                CityArchiveDownloader.clearResume(target);
                target.delete();
            }
        }
    }

    @Test public void staleChecksumOrMissingValidatorOrShortenedFileAreNeverResumed() throws Exception {
        byte[] data = payload(2 * CHUNK);
        for (String mode : Arrays.asList("checksum", "validator", "shortened")) {
            File target = File.createTempFile("city-resume-", ".zip");
            try {
                interruptedZip(target, data, mode.equals("validator"));
                if (mode.equals("shortened")) {
                    try (RandomAccessFile file = new RandomAccessFile(target, "rw")) { file.setLength(CHUNK - 1); }
                    assertNull(CityArchiveDownloader.getResume(target, LIMIT));
                }
                Server next = new Server(data);
                String currentHash = mode.equals("checksum") ? "11111111111111111111111111111111" : CHECKSUM;
                downloadWithCheckpoint(target, next, currentHash, (a,b) -> {});
                assertEquals("bytes=0-1048575", next.ranges.get(0));
                assertNull(next.validators.get(0));
                assertArrayEquals(data, Files.readAllBytes(target.toPath()));
            } finally {
                CityArchiveDownloader.clearResume(target);
                target.delete();
            }
        }
    }

    @Test public void fullResponseRetryOverwritesItsPartialBytes() throws Exception {
        Server server = new Server(payload(1000)); server.full = true; server.failFirst = true;
        File target = File.createTempFile("city-range-", ".zip");
        try {
            CityArchiveDownloader.download(target,1000,1000,checked(server),(a,b)->{});
            assertArrayEquals(server.data,Files.readAllBytes(target.toPath()));
            assertEquals(2, server.opened); assertEquals(2, server.closed);
        } finally { target.delete(); }
    }

    @Test public void rejectsRangeMismatchAndChangedOrOversizedArchiveWithoutRetry() throws Exception {
        for (boolean wrongStart : new boolean[] {true, false}) {
            Server server = new Server(payload(1000)); server.malformed = wrongStart; server.oversize = !wrongStart;
            File target = File.createTempFile("city-range-", ".zip");
            try {
                try { CityArchiveDownloader.download(target,1000,1000,checked(server),(a,b)->{}); fail("invalid range"); }
                catch (IOException expected) { assertTrue(expected.getMessage().contains("range")); }
                assertEquals(1, server.opened); assertEquals(1, server.closed); assertEquals(0, target.length());
            } finally { target.delete(); }
        }
    }

    @Test public void rateLimitDoesNotTriggerImmediateRetries() throws Exception {
        Server server = new Server(payload(1000)); server.forcedStatus = 429;
        File target = File.createTempFile("city-range-", ".zip");
        try {
            try { CityArchiveDownloader.download(target,1000,1000,checked(server),(a,b)->{}); fail("rate limited"); }
            catch (IOException expected) { assertTrue(expected.getMessage().contains("429")); }
            assertEquals(1,server.opened); assertEquals(1,server.closed);
        } finally { target.delete(); }
    }

    @Test public void capsRetriesAndDoesNotRetryCancellation() throws Exception {
        for (boolean cancel : new boolean[] {false,true}) {
            Server server = new Server(payload(1000)); server.failAlways = true; server.cancel = cancel;
            File target = File.createTempFile("city-range-", ".zip");
            try {
                try { CityArchiveDownloader.download(target,1000,1000,checked(server),(a,b)->{}); fail("must fail"); }
                catch (IOException expected) { assertEquals(cancel ? 1 : 3, server.opened); }
                assertEquals(server.opened, server.closed); assertEquals(0, target.length());
            } finally { Thread.interrupted(); target.delete(); }
        }
    }
}
