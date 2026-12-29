package app.sloi.map;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.webkit.ConsoleMessage;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import androidx.webkit.WebViewAssetLoader;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;

public final class MainActivity extends Activity {
    private static final String TAG = "SloiMap";
    private static final String APP_ORIGIN = "https://appassets.androidplatform.net";
    private static final String APP_HOST = "appassets.androidplatform.net";
    private static final String APP_URL = APP_ORIGIN + "/assets/index.html";
    private static final String VULKAN_ACTIVITY = "app.sloi.map.NativeMapActivity";

    interface NativeHost { boolean hasNativeWindow(); }

    private boolean nativeWindowOpen() {
        return getApplication() instanceof NativeHost host && host.hasNativeWindow();
    }
    private static final String OPEN_VULKAN = "app.sloi.map.OPEN_VULKAN";
    // VK_MAKE_API_VERSION(0, 1, 0, 3), MapLibre Native's minimum Vulkan version.
    private static final int VULKAN_VERSION = 0x00400003;
    private static final int LOCATION_PERMISSION_REQUEST = 1001;
    private static final int GEOJSON_IMPORT_REQUEST = 1002;
    private static final int CITY_PACK_IMPORT_REQUEST = 1003;
    private static final int VEHICLE_WATCH_PERMISSION_REQUEST = 1005;
    private static final int MAX_GEOJSON_BYTES = 2 * 1024 * 1024;

    private WebView webView;
    private String pendingGeoUri;
    private int navigationInsetPx;
    private ExtensionStateStore extensionStateStore;
    private InstalledExtensions installedExtensions;
    private boolean appPageFinished;
    private OnDeviceSceneEngine sceneEngine;
    private CityPackStore cityPackStore;
    private TransitPackController transitPacks;
    private OfflineBasemapStore offlineBasemapStore;
    private OfflinePlaceStore offlinePlaceStore;
    private CityStreetStore cityStreetStore;
    private OfflineRouteStore offlineRouteStore;
    private OfflineCityIndexes offlineIndexes;
    private ExecutorService localRouteExecutor;
    private Future<?> localRouteFuture;
    private long localRouteGeneration;
    private String localRouteId;
    private ExecutorService engineExecutor;
    private ExecutorService packExecutor;
    private ThreadPoolExecutor viewportExecutor;
    private ExecutorService importExecutor;
    private ExecutorService searchExecutor;
    private java.util.concurrent.ThreadPoolExecutor nearestPlaceExecutor;
    private final java.util.concurrent.ConcurrentHashMap<String, NearestPlaceRequest> nearestPlaceRequests = new java.util.concurrent.ConcurrentHashMap<>();
    private ExecutorService offlineBasemapExecutor;
    private PlaceSearchService placeSearch;
    private ExecutorService offlinePlaceExecutor;
    private Future<?> offlinePlaceFuture;
    private volatile long offlinePlaceGeneration;
    private long offlinePlaceProgressAt;
    private final Object taskLock = new Object();
    private Future<?> sceneFuture;
    private Future<?> frameFuture;
    private Future<?> searchFuture;
    private Future<?> packFuture;
    private Future<?> packCatalogFuture;
    private Future<?> viewportFuture;
    private CityPackStore.ViewportCancellation viewportCancellation;
    private Future<?> importFuture;
    private Future<?> offlineBasemapFuture;
    private long sceneGeneration;
    private long frameGeneration;
    private long searchGeneration;
    private long packGeneration;
    private long packCatalogGeneration;
    private long viewportGeneration;
    private long importGeneration;
    private long offlineBasemapGeneration;
    private String sceneRequestId;
    private boolean geoJsonChooserPending;
    private String cityPackChooserId;
    private long cityPackChooserGeneration;
    private volatile boolean destroyed;
    private Object backInvokedCallback;
    private GeolocationPermissions.Callback pendingLocationCallback;
    private String pendingLocationOrigin;
    private volatile boolean locationPermissionRequestInFlight;
    private boolean activityResumed;
    private boolean vehicleWatchPermissionInFlight;
    private VehicleWatchFeed.Request pendingVehicleWatch;
    private final java.util.function.Consumer<JSONObject> vehicleWatchListener = this::publishVehicleWatchState;

    @Override
    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState == null && (launchesFromHome(getIntent())
                || "app.sloi.map.WATCH".equals(getIntent().getAction())
                || (Intent.ACTION_VIEW.equals(getIntent().getAction()) && "geo".equals(getIntent().getScheme())))
                && supportsVulkan()
                && (nativeWindowOpen() || getSharedPreferences("renderer", MODE_PRIVATE).getBoolean("vulkan", true))
                && openVulkan()) return;
        if (savedInstanceState == null) acceptGeoIntent(getIntent());

        SharedPreferences extensionPreferences = getSharedPreferences("extension-state", MODE_PRIVATE);
        extensionStateStore = new ExtensionStateStore(new ExtensionStateStore.Backend() {
            @Override public String read(String key) { return extensionPreferences.getString(key, null); }
            @Override public boolean write(String key, String value) {
                // JavascriptInterface calls run off the UI thread. Report a
                // saved collection only after Android has committed the file.
                return extensionPreferences.edit().putString(key, value).commit();
            }
        });

        Window window = getWindow();
        int startupColor = getColor(R.color.startup_surface);
        window.setStatusBarColor(startupColor);
        window.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.setNavigationBarDividerColor(Color.TRANSPARENT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
        } else {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }

        webView = new WebView(this);
        webView.setBackgroundColor(startupColor);
        // Draw the map under navigation, and reserve the navigation inset for
        // web controls. A docked keyboard still resizes the whole web viewport.
        FrameLayout content = new FrameLayout(this);
        content.addView(webView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(content);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        content.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                android.graphics.Insets safe = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                int keyboardBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
                view.setPadding(safe.left, safe.top, safe.right, keyboardBottom);
                updateNavigationInset(keyboardBottom > 0 ? 0 : safe.bottom);
                return WindowInsets.CONSUMED;
            }
            // On older Android, the resize inset includes the keyboard when
            // it exceeds the stable navigation bar height.
            int bottom = insets.getSystemWindowInsetBottom();
            boolean keyboardVisible = bottom > insets.getStableInsetBottom();
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), keyboardVisible ? bottom : 0);
            updateNavigationInset(keyboardVisible ? 0 : bottom);
            return insets.consumeSystemWindowInsets();
        });
        content.requestApplyInsets();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backInvokedCallback = Api33Back.register(this, this::handleBackPressed);
        }

        File generatedDir = new File(getFilesDir(), "generated-scenes");
        File viewportDir = new File(getFilesDir(), "viewport-tiles");
        cityPackStore = new CityPackStore(getFilesDir());
        transitPacks = new TransitPackController(this, savedInstanceState != null
            && savedInstanceState.getBoolean("choosingTransitZip"), state ->
            dispatchJavascript("window.SloiApp?.onTransitPack?.(" + state + ")"));
        offlineBasemapExecutor = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "sloi-offline-basemap"));
        offlineBasemapStore = new OfflineBasemapStore(getFilesDir(), offlineBasemapExecutor);
        offlinePlaceStore = new OfflinePlaceStore(getFilesDir());
        cityStreetStore = new CityStreetStore(getFilesDir(), () -> getAssets().open("vendor/neva.gpb"));
        offlineRouteStore = new OfflineRouteStore(getFilesDir());
        offlineIndexes = new OfflineCityIndexes(offlinePlaceStore, cityStreetStore, offlineRouteStore);
        localRouteExecutor = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(1), runnable ->
                new Thread(runnable, "sloi-local-route"), new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
        placeSearch = new PlaceSearchService(offlinePlaceStore::search, offlinePlaceStore::covers, this::isSearchNetworkAvailable);
        sceneEngine = new OnDeviceSceneEngine(
            new File(getFilesDir(), "scene-cache"),
            generatedDir,
            viewportDir,
            cityPackStore,
            offlineBasemapStore,
            false
        );
        engineExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sloi-on-device-engine");
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        engineExecutor.submit(sceneEngine::prepareSceneCache);
        packExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sloi-city-pack-store");
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        // A moving map only needs the running group and its latest replacement.
        viewportExecutor = new ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(1), runnable -> {
            Thread thread = new Thread(runnable, "sloi-viewport-buildings");
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        // The viewport and shadow caches have different writers.
        viewportExecutor.submit(() -> { sceneEngine.prepareViewportBatch(); });
        importExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "sloi-geojson-import");
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        searchExecutor = PlaceSearchService.newSearchExecutor();
        nearestPlaceExecutor = new java.util.concurrent.ThreadPoolExecutor(2, 2, 15,
            java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(4), runnable -> {
                Thread thread = new Thread(runnable, "sloi-nearest-place");
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());
        nearestPlaceExecutor.allowCoreThreadTimeOut(true);
        offlinePlaceExecutor = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0,
            java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(1), runnable -> {
                Thread thread = new Thread(runnable, "sloi-address-index");
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            }, new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
        WebViewAssetLoader.InternalStoragePathHandler basemapFiles =
            new WebViewAssetLoader.InternalStoragePathHandler(this, offlineBasemapStore.directory());
        installedExtensions = new InstalledExtensions(this);
        WebViewAssetLoader.Builder loader = new WebViewAssetLoader.Builder();
        if (BuildConfig.DEBUG && BuildConfig.NATIVE_LAYER_BENCHMARK) {
            loader.addPathHandler("/layers/stops/", path -> {
                byte[] labels = StopNameLayer.read(getAssets(), path);
                return new WebResourceResponse("application/json", "UTF-8",
                    labels == null ? 204 : 200, labels == null ? "No Content" : "OK",
                    java.util.Collections.singletonMap("Cache-Control", "no-store"),
                    labels == null ? null : new java.io.ByteArrayInputStream(labels));
            });
        }
        WebViewAssetLoader assetLoader = loader
            .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler(InstalledExtensions.PATH_PREFIX, installedExtensions::serve)
            .addPathHandler("/transit-pack/", path -> {
                InputStream file = transitPacks.open(path);
                return file == null ? new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    java.util.Collections.emptyMap(), null)
                    : new WebResourceResponse("application/json", "UTF-8", 200, "OK",
                        java.util.Collections.singletonMap("Cache-Control", "no-store"), file);
            })
            .addPathHandler("/city-map/", path -> {
                InputStream body = cityStreetStore.open(path);
                if (body == null) return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    java.util.Collections.emptyMap(), null);
                boolean json = path.endsWith(".json");
                return new WebResourceResponse(json ? "application/json" : "application/x-protobuf",
                    json ? "UTF-8" : null, 200, "OK", java.util.Collections.singletonMap("Cache-Control", "no-store"), body);
            })
            .addPathHandler(
                "/generated/",
                new WebViewAssetLoader.InternalStoragePathHandler(this, generatedDir)
            )
            .addPathHandler(
                "/viewport/",
                new WebViewAssetLoader.InternalStoragePathHandler(this, viewportDir)
            )
            .addPathHandler(
                "/basemap/",
                path -> {
                    WebResourceResponse response = basemapFiles.handle(path);
                    if (response != null && path.endsWith(".pbf")) {
                        response.setMimeType("application/x-protobuf");
                        response.setEncoding(null);
                    }
                    return response;
                }
            )
            .build();

        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setUserAgentString(settings.getUserAgentString()
            + " Sloi/" + BuildConfig.VERSION_NAME + " (+https://github.com/Qweasd123tg/osm-app)");
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setGeolocationEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSafeBrowsingEnabled(true);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidHost");
        // The origin-scoped bridge identifies the calling frame. A regular
        // JavascriptInterface cannot distinguish it from an embedded frame.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.addWebMessageListener(webView, "VehicleWatchHost", java.util.Collections.singleton(APP_ORIGIN),
                (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                    if (destroyed || !isMainFrame || !LocationAccessPolicy.isAppOrigin(sourceOrigin.toString())
                            || !APP_URL.equals(view.getUrl())) return;
                    if (message.getType() == androidx.webkit.WebMessageCompat.TYPE_STRING)
                        handleVehicleWatchMessage(message.getData());
                });
            VehicleWatchService.listen(vehicleWatchListener);
            if (supportsVulkan()) {
                // Navigation is an origin-scoped message, since JavascriptInterface
                // cannot establish the origin of an embedded calling frame.
                WebViewCompat.addWebMessageListener(webView, "VulkanRendererHost",
                    java.util.Collections.singleton(APP_ORIGIN),
                    (view, message, sourceOrigin, isMainFrame, replyProxy) -> {
                        if (destroyed || !activityResumed || !isMainFrame
                                || !LocationAccessPolicy.isAppOrigin(sourceOrigin.toString())
                                || !APP_URL.equals(view.getUrl())
                                || message.getType() != androidx.webkit.WebMessageCompat.TYPE_STRING
                                || !"open".equals(message.getData())) return;
                        if (!openVulkan()) {
                            android.widget.Toast.makeText(this, "Не удалось открыть карту Vulkan",
                                android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
            }
        }
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                Log.d(
                    TAG,
                    message.message() + " @" + message.lineNumber() + ":" + message.sourceId()
                );
                return true;
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(
                String origin,
                GeolocationPermissions.Callback callback
            ) {
                if (destroyed || !LocationAccessPolicy.isAppOrigin(origin)) {
                    callback.invoke(origin, false, false);
                    return;
                }
                boolean precise = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                // Users of older APKs may only have COARSE. Offer the new precise
                // choice once, then honour an approximate choice on later requests.
                boolean preciseChoiceOffered = getPreferences(MODE_PRIVATE)
                    .getBoolean("location-precise-choice-offered", false);
                if (precise || (hasLocationPermission() && preciseChoiceOffered)) {
                    callback.invoke(origin, true, false);
                    return;
                }

                clearPendingLocationRequest(false);
                pendingLocationOrigin = origin;
                pendingLocationCallback = callback;
                if (locationPermissionRequestInFlight) return;
                locationPermissionRequestInFlight = true;
                getPreferences(MODE_PRIVATE).edit()
                    .putBoolean("location-permission-requested", true)
                    .putBoolean("location-precise-choice-offered", true).apply();
                // Request both together so Android 12+ can offer Precise / Approximate.
                requestPermissions(new String[] {
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                }, LOCATION_PERMISSION_REQUEST);
            }

            @Override
            public void onGeolocationPermissionsHidePrompt() {
                // The page can cancel its position request while the OS dialog is open.
                // Keep the in-flight guard until its permission result arrives.
                clearPendingLocationRequest(false);
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                appPageFinished = false;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (APP_URL.equals(url)) {
                    appPageFinished = true;
                    publishNavigationInset();
                    deliverGeoIntent();
                    refreshInstalledExtensions();
                    publishVehicleWatchState(VehicleWatchService.state());
                }
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(
                WebView view,
                WebResourceRequest request
            ) {
                Uri uri = request.getUrl();
                String path = uri.getPath();
                if (APP_HOST.equalsIgnoreCase(uri.getHost()) && InstalledExtensions.ownsPath(path)) {
                    if (request.isForMainFrame() || !"GET".equals(request.getMethod())
                        || !"https".equals(uri.getScheme()) || !APP_HOST.equals(uri.getEncodedAuthority())
                        || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null
                        || !path.equals(uri.getEncodedPath())) return InstalledExtensions.notFound();
                    WebResourceResponse response = assetLoader.shouldInterceptRequest(uri);
                    return response == null ? InstalledExtensions.notFound() : response;
                }
                return assetLoader.shouldInterceptRequest(uri);
            }

            @Override
            public boolean shouldOverrideUrlLoading(
                WebView view,
                WebResourceRequest request
            ) {
                Uri uri = request.getUrl();
                String scheme = uri.getScheme();
                if ("https".equals(scheme) && APP_HOST.equals(uri.getHost())) {
                    return false;
                }
                if ("http".equals(scheme) || "https".equals(scheme)) {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    return true;
                }
                return true;
            }

            @Override
            public void onReceivedError(
                WebView view,
                WebResourceRequest request,
                WebResourceError error
            ) {
                if (request.isForMainFrame()) {
                    view.evaluateJavascript(
                        "window.SloiApp && window.SloiApp.showFatal(" +
                            "'Не удалось открыть локальную карту')",
                        null
                    );
                }
            }
        });

        installedExtensions.watch(this::refreshInstalledExtensions);
        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(APP_URL);
        }
        onCityDataChangedForSearch();
    }

    private static boolean launchesFromHome(Intent intent) {
        return intent != null && Intent.ACTION_MAIN.equals(intent.getAction())
            && intent.hasCategory(Intent.CATEGORY_LAUNCHER) && intent.getData() == null;
    }

    private boolean supportsVulkan() {
        return BuildConfig.SLOI_VULKAN && getPackageManager()
            .hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_VERSION);
    }

    private boolean openVulkan() {
        if (!supportsVulkan() || destroyed || isFinishing()) return false;
        // A native initialization crash must not trap the next launcher start
        // in a loop. NativeMapActivity restores the choice when the renderer is ready.
        // A second geo link can arrive before the first style has finished loading.
        // Deliver it to the existing window without changing the crash recovery preference.
        if (!nativeWindowOpen() && !getSharedPreferences("renderer", MODE_PRIVATE).edit().putBoolean("vulkan", false).commit())
            return false;
        try {
            Intent target = new Intent(OPEN_VULKAN).setClassName(this, VULKAN_ACTIVITY)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (Intent.ACTION_VIEW.equals(getIntent().getAction()) && "geo".equals(getIntent().getScheme())
                    && getIntent().getDataString().length() <= 1024) target.setData(getIntent().getData());
            if ("app.sloi.map.WATCH".equals(getIntent().getAction())) target.putExtra("watch", true);
            startActivity(target);
            finish();
            return true;
        } catch (ActivityNotFoundException | SecurityException failure) {
            Log.w(TAG, "Vulkan activity unavailable", failure);
            return false;
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        acceptGeoIntent(intent);
        deliverGeoIntent();
    }

    private void acceptGeoIntent(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || !"geo".equals(intent.getScheme())) return;
        String uri = intent.getDataString();
        if (uri != null && uri.length() <= 1024) pendingGeoUri = uri;
    }

    private void deliverGeoIntent() {
        if (pendingGeoUri == null || destroyed || webView == null || !APP_URL.equals(webView.getUrl())) return;
        String uri = pendingGeoUri;
        webView.evaluateJavascript("Boolean(window.SloiApp?.openGeo?.(" + quoted(uri) + "))", accepted -> {
            if ("true".equals(accepted) && uri.equals(pendingGeoUri)) pendingGeoUri = null;
        });
    }

    private void updateNavigationInset(int pixels) {
        if (navigationInsetPx != pixels) {
            navigationInsetPx = pixels;
            publishNavigationInset();
        }
    }

    private void publishNavigationInset() {
        if (destroyed || webView == null || !APP_URL.equals(webView.getUrl())) return;
        // Convert Android pixels using the renderer's current CSS pixel ratio.
        webView.evaluateJavascript(
            "if(document.documentElement)document.documentElement.style.setProperty(" +
                "'--native-navigation-inset'," + navigationInsetPx +
                "/(window.devicePixelRatio||1)+'px')",
            null
        );
    }

    @Override
    public void onRequestPermissionsResult(
        int requestCode,
        String[] permissions,
        int[] grantResults
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (webView == null) return;
        if (requestCode == VEHICLE_WATCH_PERMISSION_REQUEST) {
            vehicleWatchPermissionInFlight = false;
            VehicleWatchFeed.Request watch = pendingVehicleWatch;
            pendingVehicleWatch = null;
            if (watch != null && !destroyed) {
                if (VehicleWatchService.permitted(this)) VehicleWatchService.start(this, watch);
                else VehicleWatchService.error("Разрешите уведомления транспорта в настройках Android");
            }
            return;
        }
        if (requestCode != LOCATION_PERMISSION_REQUEST) {
            return;
        }
        locationPermissionRequestInFlight = false;
        boolean granted = hasLocationPermission() || LocationAccessPolicy.grantedResult(
            permissions, grantResults, PackageManager.PERMISSION_GRANTED);
        clearPendingLocationRequest(!destroyed && granted);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (webView == null) return;
        if (requestCode == TransitPackController.IMPORT) {
            transitPacks.picked(resultCode, data);
            return;
        }
        if (requestCode == CITY_PACK_IMPORT_REQUEST) {
            onCityPackImportResult(resultCode, data);
            return;
        }
        if (requestCode != GEOJSON_IMPORT_REQUEST) return;
        final long generation;
        synchronized (taskLock) {
            if (destroyed || !geoJsonChooserPending) return;
            geoJsonChooserPending = false;
            generation = importGeneration;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            dispatchJavascriptIfCurrent(
                () -> generation == importGeneration,
                "window.SloiApp&&window.SloiApp.onGeoJsonImportCancelled()"
            );
            return;
        }
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) {
            dispatchJavascriptIfCurrent(
                () -> generation == importGeneration,
                "window.SloiApp&&window.SloiApp.onGeoJsonImportError(" +
                    quoted("Можно импортировать только файл, выбранный через системный диалог") + ")"
            );
            return;
        }
        synchronized (taskLock) {
            if (generation != importGeneration || destroyed) return;
            cancel(importFuture);
            importFuture = importExecutor.submit(() -> importGeoJson(uri, generation));
        }
    }

    private void onCityPackImportResult(int resultCode, Intent data) {
        final String id;
        final long generation;
        synchronized (taskLock) {
            id = cityPackChooserId; generation = cityPackChooserGeneration;
            cityPackChooserId = null;
            if (destroyed || id == null || generation != packGeneration) return;
        }
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            dispatchJavascriptIfCurrent(() -> generation == packGeneration,
                "window.SloiApp&&window.SloiApp.onCityPackChanged(" + quoted(cityPackStore.listPacksJson(false)) + ")");
            return;
        }
        final Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) {
            dispatchJavascriptIfCurrent(() -> generation == packGeneration,
                "window.SloiApp&&window.SloiApp.onCityPackError(" + quoted(id) + ","
                    + quoted("Выберите ZIP или GeoPackage через системный диалог") + ")");
            return;
        }
        synchronized (taskLock) {
            if (destroyed || generation != packGeneration) return;
            cancel(packFuture);
            packFuture = packExecutor.submit(() -> importCityPack(uri, id, generation));
        }
    }

    private void importCityPack(Uri uri, String id, long generation) {
        try {
            String name = "city-package"; long size = -1;
            try (Cursor cursor = getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) name = cursor.getString(nameColumn);
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn);
                }
            }
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                cityPackStore.importPackage(id, input, name, size, (phase, current, total) ->
                    dispatchJavascriptIfCurrent(() -> generation == packGeneration,
                        "window.SloiApp&&window.SloiApp.onCityPackProgress(" + quoted(id) + "," + quoted(phase)
                            + "," + current + "," + total + ")"));
            }
            onCityDataChangedForSearch();
            if (!invalidateViewportForPack(generation)) return;
            dispatchJavascriptIfCurrent(() -> generation == packGeneration,
                "window.SloiApp&&window.SloiApp.onCityPackChanged(" + quoted(cityPackStore.listPacksJson(false)) + ")");
        } catch (Throwable error) {
            Log.w(TAG, "City package import failed", error);
            dispatchJavascriptIfCurrent(() -> generation == packGeneration,
                "window.SloiApp&&window.SloiApp.onCityPackError(" + quoted(id) + "," + quoted(messageOf(error)) + ")");
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        if (webView != null) {
            outState.putBoolean("choosingTransitZip", transitPacks.choosing());
            webView.saveState(outState);
        }
        super.onSaveInstanceState(outState);
    }

    @Override
    @SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBackPressed();
    }

    private void handleBackPressed() {
        if (webView == null) {
            finishAfterTransition();
            return;
        }
        webView.evaluateJavascript(
            "Boolean(window.SloiApp && window.SloiApp.closeTransientUi())",
            result -> {
                if ("true".equals(result)) {
                    return;
                }
                if (webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finishAfterTransition();
                }
            }
        );
    }

    private void handleVehicleWatchMessage(String message) {
        if (message == null || message.length() > 4096) return;
        try {
            JSONObject data = new JSONObject(message);
            switch (data.optString("action")) {
                case "state" -> publishVehicleWatchState(VehicleWatchService.state());
                case "stop" -> {
                    pendingVehicleWatch = null;
                    VehicleWatchService.stop();
                    publishVehicleWatchState(VehicleWatchService.state());
                }
                case "start" -> {
                    if (!activityResumed) {
                        VehicleWatchService.error("Вернитесь на карту и включите наблюдение ещё раз");
                        return;
                    }
                    VehicleWatchFeed.Request watch = VehicleWatchFeed.Request.parse(data.optJSONObject("watch"));
                    if (Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        pendingVehicleWatch = watch;
                        publishVehicleWatchState(VehicleWatchService.state());
                        if (!vehicleWatchPermissionInFlight) {
                            vehicleWatchPermissionInFlight = true;
                            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, VEHICLE_WATCH_PERMISSION_REQUEST);
                        }
                    } else VehicleWatchService.start(this, watch);
                }
                default -> { }
            }
        } catch (Exception invalid) {
            pendingVehicleWatch = null;
            vehicleWatchPermissionInFlight = false;
            VehicleWatchService.error("Не удалось начать наблюдение. Проверьте транспорт и точку назначения");
        }
    }

    private void publishVehicleWatchState(JSONObject state) {
        if (destroyed || webView == null || !APP_URL.equals(webView.getUrl())) return;
        if (pendingVehicleWatch != null) {
            try {
                state = new JSONObject(state.toString()).put("pending", true).put("watch", pendingVehicleWatch.json());
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
        }
        // Pass data as JSON text rather than source code, including stop names.
        webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('sloi-vehicle-watch',{detail:JSON.parse("
            + quoted(state.toString()) + ")}))", null);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView == null) return;
        activityResumed = true;
        webView.onResume();
        refreshInstalledExtensions();
        publishVehicleWatchState(VehicleWatchService.state());
    }

    private void refreshInstalledExtensions() {
        if (!destroyed && appPageFinished && APP_URL.equals(webView.getUrl())) {
            webView.evaluateJavascript("window.SloiApp?.refreshExtensions?.()", null);
        }
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        if (webView == null) {
            super.onDestroy();
            return;
        }
        VehicleWatchService.unlisten(vehicleWatchListener);
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
            WebViewCompat.removeWebMessageListener(webView, "VehicleWatchHost");
            if (supportsVulkan()) WebViewCompat.removeWebMessageListener(webView, "VulkanRendererHost");
        }
        installedExtensions.unwatch();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            && backInvokedCallback != null) {
            Api33Back.unregister(this, backInvokedCallback);
            backInvokedCallback = null;
        }
        clearPendingLocationRequest(false);
        // Stop the reader before closing the city store. Its current query
        // can hold the installed-pack lock while decoding a dense cell.
        stopViewport();
        sceneEngine.close();
        cityPackStore.close();
        transitPacks.close();
        placeSearch.close();
        offlinePlaceStore.close();
        cityStreetStore.close();
        offlineRouteStore.close();
        offlineBasemapStore.close();
        synchronized (taskLock) {
            importGeneration++;
            geoJsonChooserPending = false;
            cityPackChooserId = null;
            cancel(sceneFuture);
            cancel(frameFuture);
            cancel(searchFuture);
            localRouteGeneration++;
            cancel(localRouteFuture);
            cancel(packFuture);
            cancel(packCatalogFuture);
            cancel(importFuture);
            offlineBasemapGeneration++;
            cancel(offlineBasemapFuture);
            offlinePlaceGeneration++;
            cancel(offlinePlaceFuture);
        }
        engineExecutor.shutdownNow();
        packExecutor.shutdownNow();
        viewportExecutor.shutdownNow();
        importExecutor.shutdownNow();
        searchExecutor.shutdownNow();
        for (NearestPlaceRequest request : nearestPlaceRequests.values()) cancel(request.future);
        nearestPlaceRequests.clear();
        nearestPlaceExecutor.shutdownNow();
        offlineBasemapExecutor.shutdownNow();
        offlinePlaceExecutor.shutdownNow();
        localRouteExecutor.shutdownNow();
        sceneEngine.clearMemory();
        webView.removeJavascriptInterface("AndroidHost");
        webView.destroy();
        super.onDestroy();
    }

    private void clearPendingLocationRequest(boolean allowed) {
        GeolocationPermissions.Callback callback = pendingLocationCallback;
        String origin = pendingLocationOrigin;
        pendingLocationCallback = null;
        pendingLocationOrigin = null;
        if (callback != null && origin != null) callback.invoke(origin, allowed, false);
    }

    private boolean hasLocationPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean locationEnabled() {
        LocationManager manager = (LocationManager) getSystemService(LOCATION_SERVICE);
        if (manager == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return manager.isLocationEnabled();
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void openLocationSettingsIntent(Intent intent) {
        runOnUiThread(() -> {
            if (destroyed || webView == null) return;
            Uri page = Uri.parse(webView.getUrl() == null ? "" : webView.getUrl());
            if (!"https".equals(page.getScheme()) || !APP_HOST.equals(page.getHost())
                || (page.getPort() != -1 && page.getPort() != 443)
                || page.getUserInfo() != null || !"/assets/index.html".equals(page.getPath())) return;
            try { startActivity(intent); }
            catch (ActivityNotFoundException error) { Log.w(TAG, "Location settings unavailable", error); }
        });
    }

    private static void cancel(Future<?> future) {
        if (future != null) {
            future.cancel(true);
        }
    }

    private static final class NearestPlaceRequest {
        volatile Future<?> future;
    }

    private void cancelNearestPlace(String requestId) {
        NearestPlaceRequest request = nearestPlaceRequests.remove(requestId);
        if (request == null) return;
        cancel(request.future);
        if (request.future instanceof Runnable) nearestPlaceExecutor.remove((Runnable) request.future);
    }

    private void dispatchJavascript(String script) {
        if (destroyed || webView == null) {
            return;
        }
        webView.post(() -> {
            if (!destroyed && webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private interface DispatchGuard { boolean isCurrent(); }

    /** Re-checks ownership on the WebView thread immediately before enqueueing JavaScript. */
    private void dispatchJavascriptIfCurrent(DispatchGuard guard, String script) {
        if (destroyed || webView == null) return;
        webView.post(() -> {
            synchronized (taskLock) {
                if (!destroyed && webView != null && guard.isCurrent()) {
                    webView.evaluateJavascript(script, null);
                }
            }
        });
    }

    private void invalidatePackCatalogLocked() {
        packCatalogGeneration++;
        cancel(packCatalogFuture);
    }

    private void importGeoJson(Uri uri, long generation) {
        try {
            String displayName = geoJsonDisplayName(uri);
            String text;
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new java.io.IOException("Не удалось открыть выбранный файл");
                text = OnDeviceSceneEngine.readUtf8Limited(input, MAX_GEOJSON_BYTES);
            }
            validateGeoJson(text);
            dispatchJavascriptIfCurrent(
                () -> generation == importGeneration,
                "window.SloiApp&&window.SloiApp.onGeoJsonImported(" + quoted(displayName) +
                    "," + quoted(text) + ")"
            );
        } catch (Throwable error) {
            dispatchJavascriptIfCurrent(
                () -> generation == importGeneration,
                "window.SloiApp&&window.SloiApp.onGeoJsonImportError(" +
                    quoted(messageOf(error)) + ")"
            );
        }
    }

    private static void validateGeoJson(String text) throws java.io.IOException {
        try {
            String type = new JSONObject(text).optString("type", "");
            switch (type) {
                case "FeatureCollection": case "Feature": case "GeometryCollection":
                case "Point": case "MultiPoint": case "LineString": case "MultiLineString":
                case "Polygon": case "MultiPolygon": return;
                default: throw new java.io.IOException("Файл не содержит объект GeoJSON");
            }
        } catch (org.json.JSONException error) {
            throw new java.io.IOException("Файл не содержит корректный JSON", error);
        }
    }

    private String geoJsonDisplayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(
            uri,
            new String[] {OpenableColumns.DISPLAY_NAME},
            null,
            null,
            null
        )) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
        } catch (RuntimeException ignored) {
            // Providers are allowed to omit or reject metadata queries; reading may still work.
        }
        if (name == null || name.trim().isEmpty()) name = "import.geojson";
        name = name.trim();
        return name.length() <= 200 ? name : name.substring(0, 200);
    }

    private static String quoted(String value) {
        return JSONObject.quote(value == null ? "" : value);
    }

    private static String messageOf(Throwable error) {
        Throwable current = error;
        String message = null;
        while (current != null) {
            if (current instanceof java.net.SocketTimeoutException) {
                return "Передача данных остановилась. Проверьте соединение или маршрут VPN и повторите попытку.";
            }
            if (current instanceof java.net.UnknownHostException) {
                return "Не удалось найти сервер. Проверьте подключение к сети.";
            }
            String currentMessage = current.getMessage();
            if (message == null && currentMessage != null && !currentMessage.trim().isEmpty()) {
                message = currentMessage;
            }
            current = current.getCause();
        }
        return message != null
            ? message
            : error == null ? "Неизвестная ошибка" : error.getClass().getSimpleName();
    }

    private boolean isViewportCurrent(long generation) {
        synchronized (taskLock) {
            return !destroyed && generation == viewportGeneration;
        }
    }

    // taskLock protects the current Java task. Native cancellation is invoked
    // afterwards, so a cursor cannot deadlock with the bridge during delivery.
    private CityPackStore.ViewportCancellation cancelViewportLocked() {
        viewportGeneration++;
        cancel(viewportFuture);
        if (viewportFuture instanceof Runnable) viewportExecutor.remove((Runnable) viewportFuture);
        viewportFuture = null;
        CityPackStore.ViewportCancellation previous = viewportCancellation;
        viewportCancellation = null;
        return previous;
    }

    private void stopViewport() {
        final CityPackStore.ViewportCancellation previous;
        synchronized (taskLock) {
            previous = cancelViewportLocked();
        }
        if (previous != null) previous.cancel();
    }

    /** Cancels tile streaming only when the pack operation still owns delivery. */
    private boolean invalidateViewportForPack(long generation) {
        final CityPackStore.ViewportCancellation previous;
        synchronized (taskLock) {
            if (destroyed || generation != packGeneration) return false;
            previous = cancelViewportLocked();
        }
        if (previous != null) previous.cancel();
        dispatchJavascript("window.SloiApp&&window.SloiApp.onViewportInvalidated()");
        return true;
    }

    private void dispatchViewportJavascript(long generation, String script) {
        if (!isViewportCurrent(generation) || webView == null) return;
        webView.post(() -> {
            if (isViewportCurrent(generation) && webView != null) {
                webView.evaluateJavascript(script, null);
            }
        });
    }

    private static String viewportErrorCode(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof OnDeviceSceneEngine.ViewportException) {
                return ((OnDeviceSceneEngine.ViewportException) current).code;
            }
            if (current instanceof CityPackStore.ViewportTooDenseException) return "TOO_DENSE";
            current = current.getCause();
        }
        return error instanceof IllegalArgumentException ? "INVALID_REQUEST" : "BUILD_FAILED";
    }

    @androidx.annotation.RequiresApi(33)
    private static final class Api33Back {
        static Object register(Activity activity, Runnable action) {
            OnBackInvokedCallback callback = action::run;
            activity.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback
            );
            return callback;
        }

        static void unregister(Activity activity, Object callback) {
            activity.getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                (OnBackInvokedCallback) callback
            );
        }
    }

    private boolean isSearchNetworkAvailable() {
        try {
            android.net.ConnectivityManager manager = getSystemService(android.net.ConnectivityManager.class);
            android.net.Network network = manager == null ? null : manager.getActiveNetwork();
            android.net.NetworkCapabilities capabilities = network == null ? null : manager.getNetworkCapabilities(network);
            return capabilities != null && capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (RuntimeException error) { return true; }
    }

    private JSONObject offlinePlacesState() { return offlineIndexes.describe(); }

    private void dispatchOfflinePlacesState(long generation, boolean force) {
        if (destroyed || generation != offlinePlaceGeneration) return;
        long now = System.nanoTime();
        if (!force && now - offlinePlaceProgressAt < 150_000_000L) return;
        offlinePlaceProgressAt = now;
        dispatchJavascriptIfCurrent(() -> generation == offlinePlaceGeneration,
            "window.SloiApp&&window.SloiApp.onOfflinePlacesState&&window.SloiApp.onOfflinePlacesState(" + offlinePlacesState() + ")");
    }

    /** Build sidecars sequentially without modifying the installed GeoPackage. */
    private void onCityDataChangedForSearch() {
        synchronized (taskLock) {
            if (destroyed) return;
            long generation = ++offlinePlaceGeneration;
            offlineIndexes.cancel();
            cancel(offlinePlaceFuture);
            offlinePlaceFuture = offlinePlaceExecutor.submit(() -> offlineIndexes.prepare(
                cityPackStore.installedSearchSources(),
                () -> generation == offlinePlaceGeneration && !destroyed,
                force -> dispatchOfflinePlacesState(generation, force)));
        }
    }

    private void localRoute(String requestId, String payload) {
        if (requestId == null || !requestId.matches("route-[0-9-]{1,48}")) return;
        synchronized (taskLock) {
            if (destroyed) return;
            final long generation = ++localRouteGeneration;
            cancel(localRouteFuture);
            localRouteId = requestId;
            localRouteFuture = localRouteExecutor.submit(() -> {
                String data = "null", failure = "null";
                try { data = offlineRouteStore.plan(payload); }
                catch (Exception error) { failure = quoted(messageOf(error)); }
                dispatchJavascriptIfCurrent(() -> generation == localRouteGeneration,
                    "window.SloiLocalRouting&&window.SloiLocalRouting.deliver(" + quoted(requestId) + "," + data + "," + failure + ")");
            });
        }
    }

    public final class AndroidBridge {
        @JavascriptInterface
        public String getTransitPackState() { return transitPacks.state(); }

        @JavascriptInterface
        public void transitPackAction(String action) { transitPacks.request(action); }

        @JavascriptInterface
        public void planOfflineRoute(String requestId, String payload) { localRoute(requestId, payload); }

        @JavascriptInterface
        public void cancelOfflineRoute(String requestId) {
            synchronized (taskLock) {
                if (requestId == null || !requestId.equals(localRouteId)) return;
                localRouteId = null;
                localRouteGeneration++;
                cancel(localRouteFuture);
                localRouteFuture = null;
            }
        }

        @JavascriptInterface
        public void sharePlace(String name, double latitude, double longitude) {
            if (destroyed || name == null || name.length() > 240
                    || !(Math.abs(latitude) <= 85) || !(Math.abs(longitude) <= 180)) return;
            String lat = String.format(java.util.Locale.ROOT, "%.6f", latitude);
            String lon = String.format(java.util.Locale.ROOT, "%.6f", longitude);
            String link = "https://www.openstreetmap.org/?mlat=" + lat + "&mlon=" + lon + "#map=17/" + lat + "/" + lon;
            runOnUiThread(() -> {
                if (destroyed || webView == null || !APP_URL.equals(webView.getUrl())) return;
                Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, name.trim() + "\n" + link);
                try { startActivity(Intent.createChooser(send, "Поделиться местом")); }
                catch (ActivityNotFoundException unavailable) { copyPoint(link); }
            });
        }

        @JavascriptInterface
        public void copyCoordinates(double latitude, double longitude) {
            if (destroyed || !(Math.abs(latitude) <= 85) || !(Math.abs(longitude) <= 180)) return;
            String text = String.format(java.util.Locale.ROOT, "%.6f, %.6f", latitude, longitude);
            runOnUiThread(() -> {
                if (!destroyed && webView != null && APP_URL.equals(webView.getUrl())) copyPoint(text);
            });
        }

        private void copyPoint(String text) {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("Место", text));
        }

        @JavascriptInterface
        public String listImportedLayers() {
            if (destroyed) return null;
            try { return new NativeImportsStore(MainActivity.this).list(); }
            catch (java.io.IOException failure) { return null; }
        }

        @JavascriptInterface
        public String putImportedLayer(String record, boolean update) {
            if (destroyed) return null;
            try { return new NativeImportsStore(MainActivity.this).put(record, update); }
            catch (java.io.IOException failure) { return null; }
        }

        @JavascriptInterface
        public String updateImportedPackage(String record, int expectedRevision) {
            if (destroyed) return "";
            try { return new NativeImportsStore(MainActivity.this).updatePackage(record, expectedRevision); }
            catch (java.io.IOException failure) { return ""; }
        }

        @JavascriptInterface
        public boolean removeImportedLayer(String id) {
            if (destroyed) return false;
            try { new NativeImportsStore(MainActivity.this).delete(id); return true; }
            catch (java.io.IOException failure) { return false; }
        }

        @JavascriptInterface
        public boolean migrateImportedLayers(String records) {
            if (destroyed) return false;
            try { return new NativeImportsStore(MainActivity.this).migrate(records); }
            catch (java.io.IOException failure) { return false; }
        }

        @JavascriptInterface
        public boolean setImportedLayerDisplay(String settings) {
            if (destroyed) return false;
            try { return new NativeImportsStore(MainActivity.this).display(settings); }
            catch (java.io.IOException failure) { return false; }
        }

        @JavascriptInterface
        public String readExtensionState(String key) {
            return destroyed ? null : extensionStateStore.read(key);
        }

        @JavascriptInterface
        public boolean writeExtensionState(String key, String json) {
            return !destroyed && extensionStateStore.write(key, json);
        }

        @JavascriptInterface
        public String getInstalledExtensions() {
            return destroyed ? "{}" : installedExtensions.installedJson();
        }

        @JavascriptInterface
        public int compareAndSetExtensionState(String key, String expected, String json) {
            return destroyed ? -1 : extensionStateStore.compareAndSet(key, expected, json);
        }

        @JavascriptInterface
        public void listOfflinePlaces() {
            dispatchJavascript("window.SloiApp&&window.SloiApp.onOfflinePlacesState&&window.SloiApp.onOfflinePlacesState(" + offlinePlacesState() + ")");
        }

        @JavascriptInterface
        public String getOfflinePlacesState() { return offlinePlacesState().toString(); }

        @JavascriptInterface
        public void prepareOfflinePlaces() { onCityDataChangedForSearch(); }
        @JavascriptInterface
        public String getOfflineBasemap() {
            JSONObject record = offlineBasemapStore.record();
            return record == null ? "null" : record.toString();
        }

        @JavascriptInterface
        public void listOfflineBasemap() {
            JSONObject record = offlineBasemapStore.record();
            dispatchJavascript("window.SloiApp&&window.SloiApp.onOfflineBasemap(" + (record == null ? "null" : record.toString()) + ")");
        }

        @JavascriptInterface
        public void downloadOfflineBasemap(String requestJson) {
            final OfflineBasemapStore.Request request;
            try { request = OfflineBasemapStore.Request.parse(requestJson); }
            catch (Throwable error) {
                dispatchJavascript("window.SloiApp&&window.SloiApp.onOfflineBasemapError(\"\"," + quoted(messageOf(error)) + ")");
                return;
            }
            synchronized (taskLock) {
                if (destroyed) return;
                long generation = ++offlineBasemapGeneration;
                offlineBasemapStore.cancel();
                cancel(offlineBasemapFuture);
                offlineBasemapFuture = offlineBasemapExecutor.submit(() -> {
                    try {
                        JSONObject record = offlineBasemapStore.download(request, (phase, current, total) ->
                            dispatchJavascriptIfCurrent(() -> generation == offlineBasemapGeneration,
                                "window.SloiApp&&window.SloiApp.onOfflineBasemapProgress(" + quoted(request.requestId) + ","
                                    + quoted(phase) + "," + current + "," + total + ")"));
                        dispatchJavascriptIfCurrent(() -> generation == offlineBasemapGeneration,
                            "window.SloiApp&&window.SloiApp.onOfflineBasemapChanged(" + record.toString() + ")");
                    } catch (Throwable error) {
                        Log.w(TAG, "Offline basemap download failed", error);
                        dispatchJavascriptIfCurrent(() -> generation == offlineBasemapGeneration,
                            "window.SloiApp&&window.SloiApp.onOfflineBasemapError(" + quoted(request.requestId) + ","
                                + quoted(messageOf(error)) + ")");
                    }
                });
            }
        }

        @JavascriptInterface
        public void cancelOfflineBasemap() {
            synchronized (taskLock) {
                if (destroyed) return;
                long generation = ++offlineBasemapGeneration;
                offlineBasemapStore.cancel();
                cancel(offlineBasemapFuture);
                offlineBasemapFuture = null;
                // cancel() invalidates the previous generation before returning.
                // Do not queue the acknowledgement behind a blocked network read.
                JSONObject record = offlineBasemapStore.record();
                dispatchJavascriptIfCurrent(() -> generation == offlineBasemapGeneration,
                    "window.SloiApp&&window.SloiApp.onOfflineBasemapChanged(" + (record == null ? "null" : record.toString()) + ")");
            }
        }

        @JavascriptInterface
        public void deleteOfflineBasemap() {
            deleteStoredMap(null);
        }

        @JavascriptInterface
        public void deleteOfflineBasemapArea(String id) {
            if (id == null || !id.matches("p-[a-f0-9]{32}")) return;
            deleteStoredMap(id);
        }

        private void deleteStoredMap(String id) {
            synchronized (taskLock) {
                if (destroyed) return;
                long generation = ++offlineBasemapGeneration;
                offlineBasemapStore.cancel();
                cancel(offlineBasemapFuture);
                offlineBasemapFuture = offlineBasemapExecutor.submit(() -> {
                    try {
                        if (id != null) offlineBasemapStore.deleteArea(id);
                        else offlineBasemapStore.delete();
                        JSONObject remaining = offlineBasemapStore.record();
                        dispatchJavascriptIfCurrent(() -> generation == offlineBasemapGeneration,
                            "window.SloiApp&&window.SloiApp.onOfflineBasemapChanged("
                                + (remaining == null ? "null" : remaining.toString()) + ")");
                    } catch (Throwable error) {
                        dispatchJavascriptIfCurrent(() -> generation == offlineBasemapGeneration,
                            "window.SloiApp&&window.SloiApp.onOfflineBasemapError(\"\"," + quoted(messageOf(error)) + ")");
                    }
                });
            }
        }

        @JavascriptInterface
        public String getLocationState() {
            boolean fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
            boolean requested = getPreferences(MODE_PRIVATE).getBoolean("location-permission-requested", false);
            boolean rationale = shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)
                || shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION);
            JSONObject state = new JSONObject();
            try {
                state.put("permission", LocationAccessPolicy.permissionState(fine, coarse, requested, rationale));
                state.put("enabled", locationEnabled());
                state.put("requestPending", locationPermissionRequestInFlight);
            } catch (org.json.JSONException impossible) { throw new IllegalStateException(impossible); }
            return state.toString();
        }

        @JavascriptInterface
        public void openLocationSettings() {
            openLocationSettingsIntent(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        }

        @JavascriptInterface
        public void openAppSettings() {
            openLocationSettingsIntent(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
        }

        @JavascriptInterface
        public String getAppVersion() { return BuildConfig.VERSION_NAME; }

        @JavascriptInterface
        public boolean isDarkTheme() {
            return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        }

        @JavascriptInterface
        public void setSystemBarTheme(boolean dark) {
            runOnUiThread(() -> {
                if (destroyed) return;
                getTheme().applyStyle(dark ? R.style.SloiControlsDark : R.style.SloiControlsLight, true);
                int color = dark ? Color.rgb(30, 33, 39) : Color.WHITE;
                getWindow().setStatusBarColor(color);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowInsetsController controller = getWindow().getInsetsController();
                    if (controller != null) {
                        int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                        controller.setSystemBarsAppearance(dark ? 0 : lightBars, lightBars);
                    }
                } else {
                    View decor = getWindow().getDecorView();
                    int lightFlags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                    decor.setSystemUiVisibility(dark ? decor.getSystemUiVisibility() & ~lightFlags
                        : decor.getSystemUiVisibility() | lightFlags);
                }
                webView.setBackgroundColor(color);
                if (webView.getParent() instanceof View) ((View) webView.getParent()).setBackgroundColor(color);
            });
        }

        @JavascriptInterface
        public String platform() {
            return "android";
        }

        @JavascriptInterface
        public void haptic() {
            webView.post(
                () -> webView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            );
        }

        @JavascriptInterface
        public void listCityPacks() {
            final long generation;
            synchronized (taskLock) {
                generation = ++packCatalogGeneration;
                cancel(packCatalogFuture);
                // Keep catalog reads on the pack executor so their filesystem snapshot cannot
                // race an atomic install/delete, but do not cancel or invalidate that operation.
                packCatalogFuture = packExecutor.submit(() -> {
                    try {
                        String payload = cityPackStore.listPacksJson(false);
                        dispatchJavascriptIfCurrent(
                            () -> generation == packCatalogGeneration,
                            "window.SloiApp&&window.SloiApp.onCityPacks(" +
                                quoted(payload) + ")"
                        );
                    } catch (Throwable error) {
                        dispatchJavascriptIfCurrent(
                            () -> generation == packCatalogGeneration,
                            "window.SloiApp&&window.SloiApp.onCityPackError(" +
                                quoted("") + "," + quoted(messageOf(error)) + ")"
                        );
                    }
                });
            }
        }

        @JavascriptInterface
        public void importCityPack(String id) {
            try { CityPackStore.requireId(id); }
            catch (IllegalArgumentException error) {
                dispatchJavascript("window.SloiApp&&window.SloiApp.onCityPackError(" + quoted(id) + "," + quoted(messageOf(error)) + ")");
                return;
            }
            final long generation;
            synchronized (taskLock) {
                if (destroyed || cityPackChooserId != null) return;
                invalidatePackCatalogLocked();
                generation = ++packGeneration;
                cityPackStore.cancelActiveRequests();
                cancel(packFuture);
                cityPackChooserId = id;
                cityPackChooserGeneration = generation;
            }
            runOnUiThread(() -> {
                synchronized (taskLock) {
                    if (destroyed || generation != packGeneration || !id.equals(cityPackChooserId)) return;
                }
                try {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                        "application/zip", "application/x-zip-compressed", "application/geopackage+sqlite3",
                        "application/vnd.sqlite3", "application/x-sqlite3", "application/octet-stream",
                    });
                    intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
                    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(intent, CITY_PACK_IMPORT_REQUEST);
                } catch (ActivityNotFoundException | SecurityException error) {
                    synchronized (taskLock) { if (generation == packGeneration) cityPackChooserId = null; }
                    dispatchJavascriptIfCurrent(() -> generation == packGeneration,
                        "window.SloiApp&&window.SloiApp.onCityPackError(" + quoted(id) + ","
                            + quoted("Не удалось открыть системный выбор файла") + ")");
                }
            });
        }

        @JavascriptInterface
        public void downloadCityPack(String id) {
            final long generation;
            synchronized (taskLock) {
                invalidatePackCatalogLocked();
                generation = ++packGeneration;
                cityPackStore.cancelActiveRequests();
                cancel(packFuture);
                packFuture = packExecutor.submit(() -> {
                    try {
                        cityPackStore.download(id, (phase, current, total) -> {
                            dispatchJavascriptIfCurrent(
                                () -> generation == packGeneration,
                                "window.SloiApp&&window.SloiApp.onCityPackProgress(" +
                                    quoted(id) + "," + quoted(phase) + "," +
                                    current + "," + total + ")"
                            );
                        });
                        // download() returns only after the validated .ready file has been atomically installed.
                        onCityDataChangedForSearch();
                        if (!invalidateViewportForPack(generation)) return;
                        dispatchJavascriptIfCurrent(
                            () -> generation == packGeneration,
                            "window.SloiApp&&window.SloiApp.onCityPackChanged(" +
                                quoted(cityPackStore.listPacksJson(false)) + ")"
                        );
                    } catch (Throwable error) {
                        Log.w(TAG, "City pack installation failed", error);
                        dispatchJavascriptIfCurrent(
                            () -> generation == packGeneration,
                            "window.SloiApp&&window.SloiApp.onCityPackError(" +
                                quoted(id) + "," + quoted(messageOf(error)) + ","
                                + quoted(cityPackStore.listPacksJson(false)) + ")"
                        );
                    }
                });
            }
        }

        @JavascriptInterface
        public void cancelCityPack(String id) {
            try { CityPackStore.requireId(id); }
            catch (IllegalArgumentException invalid) { return; }
            final long generation;
            synchronized (taskLock) {
                invalidatePackCatalogLocked();
                generation = ++packGeneration;
                cityPackStore.cancelDownload(id);
                cancel(packFuture);
                packFuture = packExecutor.submit(() -> {
                    String payload = cityPackStore.listPacksJson(false);
                    dispatchJavascriptIfCurrent(
                        () -> generation == packGeneration,
                        "window.SloiApp&&window.SloiApp.onCityPackChanged(" +
                            quoted(payload) + ")"
                    );
                });
            }
        }

        @JavascriptInterface
        public void deleteCityPack(String id) {
            final long generation;
            synchronized (taskLock) {
                invalidatePackCatalogLocked();
                generation = ++packGeneration;
                cityPackStore.cancelActiveRequests();
                cancel(packFuture);
                packFuture = packExecutor.submit(() -> {
                    try {
                        cityPackStore.delete(id);
                        onCityDataChangedForSearch();
                        if (!invalidateViewportForPack(generation)) return;
                        dispatchJavascriptIfCurrent(
                            () -> generation == packGeneration,
                            "window.SloiApp&&window.SloiApp.onCityPackChanged(" +
                                quoted(cityPackStore.listPacksJson(false)) + ")"
                        );
                    } catch (Throwable error) {
                        dispatchJavascriptIfCurrent(
                            () -> generation == packGeneration,
                            "window.SloiApp&&window.SloiApp.onCityPackError(" +
                                quoted(id) + "," + quoted(messageOf(error)) + ")"
                        );
                    }
                });
            }
        }

        @JavascriptInterface
        public void acceptScene(String sceneId) {
            sceneEngine.acceptScene(sceneId);
        }

        @JavascriptInterface
        public void cancelScene(String requestId) {
            synchronized (taskLock) {
                if (requestId == null || !requestId.equals(sceneRequestId)) return;
                sceneGeneration++;
                frameGeneration++;
                sceneRequestId = null;
                sceneEngine.cancelActiveRequests();
                cancel(sceneFuture);
                cancel(frameFuture);
            }
        }

        @JavascriptInterface
        public void importGeoJson() {
            runOnUiThread(() -> {
                final long generation;
                synchronized (taskLock) {
                    if (destroyed) return;
                    if (geoJsonChooserPending) {
                        dispatchJavascript(
                            "window.SloiApp&&window.SloiApp.onGeoJsonImportError(" +
                                quoted("Выбор файла уже открыт") + ")"
                        );
                        return;
                    }
                    generation = ++importGeneration;
                    geoJsonChooserPending = true;
                    cancel(importFuture);
                }
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("*/*")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivityForResult(intent, GEOJSON_IMPORT_REQUEST);
                } catch (ActivityNotFoundException error) {
                    synchronized (taskLock) {
                        if (generation == importGeneration) geoJsonChooserPending = false;
                    }
                    dispatchJavascriptIfCurrent(
                        () -> generation == importGeneration,
                        "window.SloiApp&&window.SloiApp.onGeoJsonImportError(" +
                            quoted("В системе нет доступного выбора файлов") + ")"
                    );
                }
            });
        }

        @JavascriptInterface
        public void requestScene(String requestJson) {
            String parsedRequestId = "";
            final OnDeviceSceneEngine.SceneRequest request;
            try {
                parsedRequestId = new JSONObject(requestJson).optString("requestId", "");
                request = OnDeviceSceneEngine.SceneRequest.fromJson(requestJson);
            } catch (Exception error) {
                dispatchJavascript(
                    "window.SloiApp&&window.SloiApp.onSceneError(" +
                        quoted(parsedRequestId) + "," + quoted(messageOf(error)) + ")"
                );
                return;
            }

            final long generation;
            synchronized (taskLock) {
                generation = ++sceneGeneration;
                sceneRequestId = request.requestId;
                frameGeneration++;
                sceneEngine.cancelActiveRequests();
                cancel(sceneFuture);
                cancel(frameFuture);
                sceneFuture = engineExecutor.submit(() -> {
                    try {
                        OnDeviceSceneEngine.SceneBuildResult result = sceneEngine.buildScene(
                            request,
                            (stage, current, total) -> {
                                dispatchJavascriptIfCurrent(
                                    () -> generation == sceneGeneration && request.requestId.equals(sceneRequestId),
                                    "window.SloiApp&&window.SloiApp.onSceneProgress(" +
                                        quoted(request.requestId) + "," + quoted(stage) + "," +
                                        current + "," + total + ")"
                                );
                            }
                        );
                        String url = APP_ORIGIN + "/generated/" + result.file;
                        dispatchJavascriptIfCurrent(
                            () -> generation == sceneGeneration && request.requestId.equals(sceneRequestId),
                            "window.SloiApp&&window.SloiApp.onSceneReady(" +
                                quoted(request.requestId) + "," + quoted(url) + ")"
                        );
                    } catch (Throwable error) {
                        dispatchJavascriptIfCurrent(
                            () -> generation == sceneGeneration && request.requestId.equals(sceneRequestId),
                            "window.SloiApp&&window.SloiApp.onSceneError(" +
                                quoted(request.requestId) + "," + quoted(messageOf(error)) + ")"
                        );
                    }
                });
            }
        }

        @JavascriptInterface
        public void requestViewportBuildings(String requestJson) {
            String parsedRequestId = "";
            final OnDeviceSceneEngine.ViewportRequest request;
            try {
                parsedRequestId = new JSONObject(requestJson).optString("requestId", "");
                request = OnDeviceSceneEngine.ViewportRequest.fromJson(requestJson);
            } catch (Throwable error) {
                dispatchJavascript(
                    "window.SloiApp&&window.SloiApp.onViewportTileError(" + quoted(parsedRequestId)
                        + "," + quoted("") + "," + quoted("INVALID_REQUEST") + ","
                        + quoted(messageOf(error)) + ")"
                );
                return;
            }
            final long generation;
            final CityPackStore.ViewportCancellation previous;
            final CityPackStore.ViewportCancellation cancellation = new CityPackStore.ViewportCancellation();
            synchronized (taskLock) {
                if (destroyed) return;
                previous = cancelViewportLocked();
                generation = viewportGeneration;
                viewportCancellation = cancellation;
                viewportFuture = viewportExecutor.submit(() -> {
                    if (!isViewportCurrent(generation)) return;
                    sceneEngine.prepareViewportBatch();
                    if (!isViewportCurrent(generation)) return;
                    try (CityPackStore.ViewportReader reader = cityPackStore.openViewportReader(cancellation)) {
                        for (OnDeviceSceneEngine.ViewportTile tile : request.tiles) {
                            if (!isViewportCurrent(generation)) return;
                            try {
                                OnDeviceSceneEngine.ViewportTileBuildResult result = sceneEngine.buildViewportTile(tile, reader);
                                if (!isViewportCurrent(generation)) return;
                                String url = APP_ORIGIN + "/viewport/" + result.file;
                                dispatchViewportJavascript(generation,
                                    "window.SloiApp&&window.SloiApp.onViewportTileReady("
                                        + quoted(request.requestId) + "," + quoted(result.tileId) + ","
                                        + quoted(url) + ")"
                                );
                            } catch (Throwable error) {
                                if (!isViewportCurrent(generation)) return;
                                dispatchViewportJavascript(generation,
                                    "window.SloiApp&&window.SloiApp.onViewportTileError("
                                        + quoted(request.requestId) + "," + quoted(tile.id()) + ","
                                        + quoted(viewportErrorCode(error)) + "," + quoted(messageOf(error)) + ")"
                                );
                            }
                        }
                    }
                    if (isViewportCurrent(generation)) {
                        dispatchViewportJavascript(generation,
                            "window.SloiApp&&window.SloiApp.onViewportBatchComplete("
                                + quoted(request.requestId) + ")"
                        );
                    }
                });
            }
            if (previous != null) previous.cancel();
        }

        @JavascriptInterface
        public void cancelViewportBuildings() {
            stopViewport();
        }

        @JavascriptInterface
        public void cancelShadowFrame() {
            synchronized (taskLock) {
                frameGeneration++;
                cancel(frameFuture);
            }
        }

        @JavascriptInterface
        public void requestShadowFrame(String sceneId, int frameIndex, String requestId) {
            final long generation;
            synchronized (taskLock) {
                generation = ++frameGeneration;
                cancel(frameFuture);
                frameFuture = engineExecutor.submit(() -> {
                    try {
                        OnDeviceSceneEngine.FrameBuildResult result = sceneEngine.buildFrame(
                            sceneId,
                            frameIndex,
                            null
                        );
                        String url = APP_ORIGIN + "/generated/" + result.file;
                        dispatchJavascriptIfCurrent(
                            () -> generation == frameGeneration,
                            "window.SloiApp&&window.SloiApp.onFrameReady(" +
                                quoted(result.sceneId) + "," + result.frameIndex + "," +
                                quoted(requestId) + "," + quoted(url) + ")"
                        );
                    } catch (Throwable error) {
                        dispatchJavascriptIfCurrent(
                            () -> generation == frameGeneration,
                            "window.SloiApp&&window.SloiApp.onFrameError(" +
                                quoted(sceneId) + "," + frameIndex + "," + quoted(requestId) + "," +
                                quoted(messageOf(error)) + ")"
                        );
                    }
                });
            }
        }

        /** Each endpoint owns its request; picking B must not cancel the name of A. */
        @JavascriptInterface
        public void reversePlaceLookup(String requestJson) {
            String parsedId = "";
            try {
                if (destroyed) return;
                JSONObject value = new JSONObject(requestJson);
                parsedId = value.getString("requestId");
                if (!parsedId.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("Invalid lookup request");
                final String requestId = parsedId;
                final double latitude = value.getDouble("latitude"), longitude = value.getDouble("longitude");
                OfflinePlaceStore.validatePoint(latitude, longitude);
                cancelNearestPlace(requestId);
                NearestPlaceRequest request = new NearestPlaceRequest();
                java.util.concurrent.FutureTask<Void> task = new java.util.concurrent.FutureTask<>(() -> {
                    JSONObject result = null;
                    try { result = offlinePlaceStore.nearest(latitude, longitude); }
                    catch (Exception error) { Log.d(TAG, "Nearest offline label unavailable", error); }
                    String payload = result == null ? "null" : result.toString();
                    dispatchJavascriptIfCurrent(() -> nearestPlaceRequests.remove(requestId, request),
                        "window.SloiPlaceNames&&window.SloiPlaceNames.onNativeResult(" + quoted(requestId) + "," + payload + ")");
                    return null;
                });
                request.future = task;
                nearestPlaceRequests.put(requestId, request);
                try { nearestPlaceExecutor.execute(task); }
                catch (java.util.concurrent.RejectedExecutionException busy) {
                    nearestPlaceRequests.remove(requestId, request);
                    dispatchJavascript("window.SloiPlaceNames&&window.SloiPlaceNames.onNativeResult(" + quoted(requestId) + ",null)");
                }
            } catch (Exception error) {
                dispatchJavascript("window.SloiPlaceNames&&window.SloiPlaceNames.onNativeResult(" + quoted(parsedId) + ",null)");
            }
        }

        @JavascriptInterface
        public void cancelPlaceNameLookup(String requestId) { cancelNearestPlace(requestId); }

        @JavascriptInterface
        public void searchPlaces(String requestJson) {
            String parsedRequestId = "";
            final String requestId;
            final String query;
            final int limit;
            final double latitude, longitude, zoom;
            try {
                JSONObject request = new JSONObject(requestJson);
                parsedRequestId = request.optString("requestId", "");
                requestId = parsedRequestId;
                query = request.getString("query");
                limit = request.optInt("limit", 5);
                latitude = request.optDouble("latitude", Double.NaN);
                longitude = request.optDouble("longitude", Double.NaN);
                zoom = request.optDouble("zoom", 12);
            } catch (Exception error) {
                dispatchJavascript(
                    "window.SloiApp&&window.SloiApp.onPlacesError(" +
                        quoted(parsedRequestId) + "," + quoted(messageOf(error)) + ")"
                );
                return;
            }

            final long generation;
            synchronized (taskLock) {
                if (destroyed) return;
                generation = ++searchGeneration;
                placeSearch.cancel();
                cancel(searchFuture);
                searchFuture = searchExecutor.submit(() -> {
                    try {
                        String payload = placeSearch.search(query, limit, latitude, longitude, zoom);
                        dispatchJavascriptIfCurrent(() -> generation == searchGeneration,
                            "window.SloiApp&&window.SloiApp.onPlacesReady(" +
                                quoted(requestId) + "," + quoted(payload) + ")"
                        );
                    } catch (Throwable error) {
                        dispatchJavascriptIfCurrent(() -> generation == searchGeneration,
                            "window.SloiApp&&window.SloiApp.onPlacesError(" +
                                quoted(requestId) + "," + quoted(messageOf(error)) + ")"
                        );
                    }
                });
            }
        }

        @JavascriptInterface
        public void cancelPlaceSearch() {
            synchronized (taskLock) {
                if (destroyed) return;
                searchGeneration++;
                placeSearch.cancel();
                cancel(searchFuture);
            }
        }
    }
}
