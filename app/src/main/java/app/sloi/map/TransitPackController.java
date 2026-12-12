package app.sloi.map;

import android.app.Activity;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.os.CancellationSignal;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

/** Owns the user-initiated transfer independently from the city and tile downloads. */
final class TransitPackController {
    static final int IMPORT = 1004;
    private final TransitPackStore store;
    private final Activity activity;
    private final Consumer<String> notify;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "sloi-transit-package");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private long generation;
    private boolean closed;
    private String phase;
    private Future<?> task;
    private CancellationSignal opening;
    private String state;

    TransitPackController(Activity activity, boolean choosing, Consumer<String> notify) {
        this.activity = activity;
        this.notify = notify;
        store = new TransitPackStore(activity.getFilesDir());
        phase = choosing ? "choose" : "restore";
        state = json(phase, 0, 0, "");
        worker.execute(() -> {
            store.restore();
            synchronized (this) {
                if (!closed && generation == 0) publish(0, choosing() ? "choose" : "idle", 0, 0, "");
            }
        });
    }

    private String json(String name, long done, long total, String error) {
        return "{\"record\":" + store.record() + ",\"phase\":" + JSONObject.quote(name)
            + ",\"done\":" + done + ",\"total\":" + total + ",\"error\":" + JSONObject.quote(error) + "}";
    }

    private synchronized void publish(long token, String name, long done, long total, String error) {
        if (closed || token != generation) return;
        phase = name;
        state = json(name, done, total, error == null ? "" : error);
        notify.accept(state);
    }

    synchronized String state() { return state; }
    synchronized boolean choosing() { return "choose".equals(phase); }
    InputStream open(String path) { return store.open(path); }

    private void cancelOpening() {
        final CancellationSignal signal = opening;
        opening = null;
        if (signal != null) {
            // A cloud document provider can block even before a stream exists.
            Thread cancel = new Thread(signal::cancel, "sloi-transit-document-cancel");
            cancel.setDaemon(true);
            cancel.start();
        }
    }

    synchronized void request(String action) {
        if (closed) return;
        if ("cancel".equals(action)) {
            if ("idle".equals(phase) || "delete".equals(phase) || "restore".equals(phase) || choosing()) return;
            ++generation;
            store.cancel();
            if (task != null) task.cancel(true);
            cancelOpening();
            publish(generation, "idle", 0, 0, "");
            return;
        }
        if (!"idle".equals(phase)) return;
        if ("import".equals(action)) {
            long token = ++generation;
            publish(token, "choose", 0, 0, "");
            activity.runOnUiThread(() -> choose(token));
        } else if ("download".equals(action) || "delete".equals(action)) {
            start(++generation, action, null);
        }
    }

    @SuppressWarnings("deprecation")
    private synchronized void choose(long token) {
        if (closed || token != generation) return;
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip", "application/x-zip-compressed", "application/octet-stream"
            });
            activity.startActivityForResult(intent, IMPORT);
        } catch (RuntimeException error) {
            publish(token, "idle", 0, 0, "Не удалось открыть выбор файла");
        }
    }

    synchronized void picked(int resultCode, Intent data) {
        if (closed || !"choose".equals(phase)) return;
        Uri uri = data == null ? null : data.getData();
        if (resultCode != Activity.RESULT_OK || uri == null) publish(generation, "idle", 0, 0, "");
        else if (!"content".equals(uri.getScheme())) publish(generation, "idle", 0, 0, "Выберите ZIP через системный диалог");
        else start(++generation, "import", uri);
    }

    private void start(long token, String action, Uri uri) {
        publish(token, action, 0, 0, "");
        final CancellationSignal signal = uri == null ? null : new CancellationSignal();
        opening = signal;
        task = worker.submit(() -> {
            TransitPackStore.Progress progress = (name, current, total) -> publish(token, name, current, total, "");
            try {
                if ("delete".equals(action)) store.delete();
                else if (uri == null) store.download(progress);
                else try (AssetFileDescriptor file = activity.getContentResolver().openAssetFileDescriptor(uri, "r", signal)) {
                    if (file == null) throw new java.io.IOException("Не удалось открыть архив транспорта");
                    synchronized (this) {
                        if (closed || token != generation) return;
                        opening = null;
                    }
                    store.importPackage(file.createInputStream(), file.getLength(), progress);
                }
                publish(token, "idle", 0, 0, "");
            } catch (Exception error) {
                String message = error.getMessage();
                if (error instanceof InterruptedIOException) message = "Загрузка транспорта прервана";
                else if (error instanceof java.net.UnknownHostException || error instanceof javax.net.ssl.SSLException)
                    message = "Нет связи с порталом транспорта. Можно выбрать скачанный ZIP.";
                else if (message == null || !message.matches(".*[А-Яа-яЁё].*")) message = "Не удалось подготовить данные транспорта";
                publish(token, "idle", 0, 0, message);
            } finally {
                synchronized (this) {
                    if (opening == signal) opening = null;
                }
            }
        });
    }

    synchronized void close() {
        closed = true; ++generation;
        store.close();
        cancelOpening();
        worker.shutdownNow();
    }
}
