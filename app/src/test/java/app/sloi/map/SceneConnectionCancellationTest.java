package app.sloi.map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.net.ssl.HttpsURLConnection;
import java.io.IOException;
import java.io.OutputStream;
import java.net.URL;
import java.security.cert.Certificate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public final class SceneConnectionCancellationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void bridgeCancellationAndCloseDoNotWaitForSocketDisconnect() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch disconnecting = new CountDownLatch(1);
        CountDownLatch releaseSocket = new CountDownLatch(1);
        HttpsURLConnection connection = new HttpsURLConnection(new URL("https://example.invalid")) {
            @Override public OutputStream getOutputStream() { return new java.io.ByteArrayOutputStream(); }
            @Override public int getResponseCode() throws IOException {
                reading.countDown();
                await(releaseSocket);
                throw new IOException("Disconnected test socket");
            }
            @Override public void disconnect() {
                disconnecting.countDown();
                await(releaseSocket);
            }
            @Override public boolean usingProxy() { return false; }
            @Override public void connect() {}
            @Override public String getCipherSuite() { return ""; }
            @Override public Certificate[] getLocalCertificates() { return null; }
            @Override public Certificate[] getServerCertificates() { return null; }
        };
        OnDeviceSceneEngine engine = new OnDeviceSceneEngine(temp.newFolder(), temp.newFolder(),
            temp.newFolder(), null, null, address -> connection);
        OnDeviceSceneEngine.SceneRequest request = new OnDeviceSceneEngine.SceneRequest(
            "blocking", OnDeviceSceneEngine.Bbox.around(59.94, 30.32, 120), "2026-06-24", 180, 720, "");
        ExecutorService worker = Executors.newSingleThreadExecutor();
        ExecutorService bridge = Executors.newSingleThreadExecutor();
        try {
            Future<OnDeviceSceneEngine.SceneBuildResult> scene = worker.submit(() -> engine.buildScene(request, null));
            assertTrue(reading.await(2, TimeUnit.SECONDS));
            bridge.submit(engine::cancelActiveRequests).get(2, TimeUnit.SECONDS);
            assertTrue(disconnecting.await(2, TimeUnit.SECONDS));
            bridge.submit(engine::close).get(2, TimeUnit.SECONDS);
            assertFalse("The fake socket remains blocked until released", scene.isDone());
            releaseSocket.countDown();
            try {
                scene.get(2, TimeUnit.SECONDS);
                fail("The closed engine must not retry another network connection");
            } catch (ExecutionException cancelled) {
                assertTrue(cancelled.getCause() instanceof OnDeviceSceneEngine.CancelledException);
            }
        } finally {
            releaseSocket.countDown();
            engine.close();
            worker.shutdownNow();
            bridge.shutdownNow();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(7, TimeUnit.SECONDS)) throw new AssertionError("Socket was not released");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Test cancelled", error);
        }
    }
}
