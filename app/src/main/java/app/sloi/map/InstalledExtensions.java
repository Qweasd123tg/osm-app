package app.sloi.map;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Build;
import android.os.PatternMatcher;
import android.webkit.WebResourceResponse;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Supplies WebView assets from the two separately installed, same-signer APKs. */
final class InstalledExtensions {
    static final String PATH_PREFIX = "/extensions/";
    static final int MAX_ASSET_BYTES = 256 * 1024;
    private static final Pattern STAMP = Pattern.compile("[1-9][0-9]{0,18}-[1-9][0-9]{0,18}");
    private static final Map<String, String> RESPONSE_HEADERS;

    static {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff");
        RESPONSE_HEADERS = Collections.unmodifiableMap(headers);
    }

    enum Extension {
        WIND("wind", "wind.js", "wind.css", "wind-field.js", "wind-forecast.js", "wind-overlay.js", "wind-render.js"),
        SKATE("skate", "skate.js", "skate.css");

        final String id;
        final String packageName;
        final String[] files;

        Extension(String id, String... files) {
            this.id = id;
            this.packageName = "app.sloi." + id;
            this.files = files;
        }
    }

    record AssetRequest(Extension extension, String stamp, String file) {
        static AssetRequest parse(String path) {
            if (path == null || path.length() > 80) return null;
            String[] parts = path.split("/", -1);
            if (parts.length != 3 || !STAMP.matcher(parts[1]).matches()) return null;
            for (Extension extension : Extension.values()) {
                if (extension.id.equals(parts[0]) && Arrays.asList(extension.files).contains(parts[2])) {
                    return new AssetRequest(extension, parts[1], parts[2]);
                }
            }
            return null;
        }

        String mimeType() {
            return file.endsWith(".css") ? "text/css" : "text/javascript";
        }
    }

    private record InstalledPackage(ApplicationInfo application, String stamp) {}

    private final Context context;
    private final PackageManager packages;
    private final Signature[] baseSigners;
    private BroadcastReceiver receiver;

    InstalledExtensions(Context context) {
        this.context = context;
        packages = context.getPackageManager();
        baseSigners = ownSigners();
    }

    String installedJson() {
        Map<String, String> installed = new LinkedHashMap<>();
        for (Extension extension : Extension.values()) {
            InstalledPackage match = trustedPackage(extension);
            if (match != null) installed.put(extension.id, match.stamp());
        }
        return new JSONObject(installed).toString();
    }

    WebResourceResponse serve(String path) {
        AssetRequest request = AssetRequest.parse(path);
        if (request == null) return notFound();
        InstalledPackage match = trustedPackage(request.extension());
        if (match == null || !match.stamp().equals(request.stamp())) return notFound();
        try (InputStream stream = packages.getResourcesForApplication(match.application()).getAssets().open(request.file())) {
            byte[] asset = readAsset(stream);
            // Recheck the package after reading in case Android removed or replaced it during the request.
            InstalledPackage current = trustedPackage(request.extension());
            if (current == null || !current.stamp().equals(request.stamp())
                || !current.application().sourceDir.equals(match.application().sourceDir)) return notFound();
            return new WebResourceResponse(request.mimeType(), "UTF-8", 200, "OK", RESPONSE_HEADERS,
                new ByteArrayInputStream(asset));
        } catch (IOException | PackageManager.NameNotFoundException | Resources.NotFoundException | SecurityException unavailable) {
            return notFound();
        }
    }

    static boolean ownsPath(String path) {
        return path != null && (path.equals("/extensions") || path.startsWith(PATH_PREFIX));
    }

    static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", RESPONSE_HEADERS, null);
    }

    static byte[] readAsset(InputStream stream) throws IOException {
        ByteArrayOutputStream asset = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int size;
        while ((size = stream.read(buffer)) != -1) {
            if (size > MAX_ASSET_BYTES - asset.size()) throw new IOException("Extension asset exceeds size limit");
            asset.write(buffer, 0, size);
        }
        return asset.toByteArray();
    }

    void watch(Runnable onChanged) {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        for (Extension extension : Extension.values()) {
            filter.addDataSchemeSpecificPart(extension.packageName, PatternMatcher.PATTERN_LITERAL);
        }
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context ignored, Intent intent) {
                if (Intent.ACTION_PACKAGES_SUSPENDED.equals(intent.getAction())
                    || Intent.ACTION_PACKAGES_UNSUSPENDED.equals(intent.getAction())) {
                    String[] changed = intent.getStringArrayExtra(Intent.EXTRA_CHANGED_PACKAGE_LIST);
                    if (changed != null) for (Extension extension : Extension.values()) {
                        if (Arrays.asList(changed).contains(extension.packageName)) {
                            onChanged.run();
                            return;
                        }
                    }
                    return;
                }
                Uri data = intent.getData();
                if (data != null && "package".equals(data.getScheme())
                    && isPackageChange(intent.getAction(), data.getEncodedSchemeSpecificPart(),
                        intent.getBooleanExtra(Intent.EXTRA_REPLACING, false))) onChanged.run();
            }
        };
        // Suspension broadcasts carry a list instead of a package: URI.
        IntentFilter suspension = new IntentFilter(Intent.ACTION_PACKAGES_SUSPENDED);
        suspension.addAction(Intent.ACTION_PACKAGES_UNSUSPENDED);
        for (IntentFilter changes : new IntentFilter[]{ filter, suspension }) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, changes, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(receiver, changes);
            }
        }
    }

    void unwatch() {
        if (receiver == null) return;
        context.unregisterReceiver(receiver);
        receiver = null;
    }

    static boolean isPackageChange(String action, String packageName, boolean replacing) {
        if (Intent.ACTION_PACKAGE_ADDED.equals(action) || Intent.ACTION_PACKAGE_REMOVED.equals(action)) {
            if (replacing) return false;
        } else if (!Intent.ACTION_PACKAGE_CHANGED.equals(action) && !Intent.ACTION_PACKAGE_REPLACED.equals(action)) {
            return false;
        }
        for (Extension extension : Extension.values()) {
            if (extension.packageName.equals(packageName)) return true;
        }
        return false;
    }

    private InstalledPackage trustedPackage(Extension extension) {
        try {
            PackageInfo info = packages.getPackageInfo(extension.packageName, signerFlag());
            ApplicationInfo application = info.applicationInfo;
            if (!extension.packageName.equals(info.packageName) || application == null || !application.enabled
                || (application.flags & ApplicationInfo.FLAG_INSTALLED) == 0
                || (application.flags & (ApplicationInfo.FLAG_HAS_CODE | ApplicationInfo.FLAG_SUSPENDED)) != 0
                || application.sourceDir == null || !sameSigners(baseSigners, currentSigners(info))
                || packages.checkSignatures(context.getPackageName(), extension.packageName) != PackageManager.SIGNATURE_MATCH) {
                return null;
            }
            long version = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ? info.getLongVersionCode() : info.versionCode;
            if (version <= 0 || info.lastUpdateTime <= 0) return null;
            return new InstalledPackage(application, version + "-" + info.lastUpdateTime);
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return null;
        }
    }

    private Signature[] ownSigners() {
        try {
            return currentSigners(packages.getPackageInfo(context.getPackageName(), signerFlag()));
        } catch (PackageManager.NameNotFoundException | SecurityException unavailable) {
            return null;
        }
    }

    private static int signerFlag() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
            ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
    }

    private static Signature[] currentSigners(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners();
        }
        return info.signatures;
    }

    private static boolean sameSigners(Signature[] expected, Signature[] actual) {
        return expected != null && actual != null && expected.length != 0 && expected.length == actual.length
            && new HashSet<>(Arrays.asList(expected)).equals(new HashSet<>(Arrays.asList(actual)));
    }
}
