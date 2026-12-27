package app.sloi.map;

import android.content.res.AssetManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Reads just the visible labels. Called on WebView's asset thread, never on a gesture or UI thread. */
final class StopNameLayer {
    private static final int MAX_BYTES = 512 * 1024;
    private static volatile Boolean available;

    private static native boolean initialize(byte[] catalogue);
    private static native byte[] visible(double zoom, double west, double south, double east, double north);

    private static synchronized boolean load(AssetManager assets) {
        if (available != null) return available;
        try {
            System.loadLibrary("sloi_layers");
            try (InputStream stream = assets.open("modules/bus-stops-spb.json")) {
                available = initialize(readCatalogue(stream));
            }
        } catch (IOException | LinkageError error) {
            available = false;
        }
        return available;
    }

    static byte[] readCatalogue(InputStream stream) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.min(stream.available(), MAX_BYTES));
        byte[] buffer = new byte[16384];
        int count;
        while ((count = stream.read(buffer)) != -1) {
            if (count > MAX_BYTES - bytes.size()) throw new IOException("Stop catalogue exceeds size limit");
            bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
    }

    static double[] parseView(String path) {
        if (path == null || path.length() > 160) return null;
        String[] fields = path.split("/", -1);
        if (fields.length != 5) return null;
        double[] view = new double[5];
        try {
            for (int i = 0; i < fields.length; i++) {
                view[i] = Double.parseDouble(fields[i]);
                if (!Double.isFinite(view[i])) return null;
            }
        } catch (NumberFormatException invalid) { return null; }
        if (view[0] < 0 || view[0] > 24 || view[1] > view[3] || view[2] > view[4]
            || view[1] < -180 || view[3] > 180 || view[2] < -90 || view[4] > 90) return null;
        return view;
    }

    static byte[] read(AssetManager assets, String path) {
        double[] view = parseView(path);
        if (view == null) return null;
        boolean first = available == null;
        if (first ? !load(assets) : !available) return null;
        try {
            byte[] bytes = visible(view[0], view[1], view[2], view[3], view[4]);
            if (first && BuildConfig.DEBUG && bytes != null)
                Log.d("SloiMap", "Rust stop layer ready (" + bytes.length + " bytes)");
            return bytes;
        } catch (LinkageError unavailable) {
            available = false;
            return null;
        }
    }
}
