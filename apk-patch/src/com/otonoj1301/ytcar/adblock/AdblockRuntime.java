package com.otonoj1301.ytcar.adblock;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AtomicFile;
import android.util.Log;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import androidx.webkit.ServiceWorkerClientCompat;
import androidx.webkit.ServiceWorkerControllerCompat;
import androidx.webkit.WebViewFeature;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HttpsURLConnection;

/**
 * Process-wide Brave engine and filter-list updater for the APK-level integration.
 * Initialization is non-blocking and all disk/network work runs on a worker thread.
 */
public final class AdblockRuntime {
    private static final String TAG = "YouCarAdblock";
    private static final String PREFS = "youcar_adblock";
    private static final int MAX_LIST_BYTES = 10 * 1024 * 1024;
    private static final long REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final Object INIT_LOCK = new Object();

    private static final class Subscription {
        final String id;
        final String url;
        final String fileName;

        Subscription(String id, String url, String fileName) {
            this.id = id;
            this.url = url;
            this.fileName = fileName;
        }
    }

    private static final List<Subscription> SUBSCRIPTIONS = Collections.unmodifiableList(
            Arrays.asList(
                    new Subscription("easylist",
                            "https://easylist.to/easylist/easylist.txt", "easylist.txt"),
                    new Subscription("easyprivacy",
                            "https://easylist.to/easylist/easyprivacy.txt", "easyprivacy.txt")
            )
    );

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            new java.util.concurrent.ThreadFactory() {
                @Override
                public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable, "youcar-adblock-updater");
                    thread.setDaemon(true);
                    return thread;
                }
            });

    private static volatile YouCarAdblock engine;
    private static volatile boolean initialized;
    private static volatile Context appContext;

    private AdblockRuntime() {}

    /** Safe to call from PlayerScreen.configureWeb(); does no disk or network I/O inline. */
    public static void initialize(Context context) {
        if (context == null) return;
        synchronized (INIT_LOCK) {
            if (initialized) return;
            initialized = true;
            appContext = context.getApplicationContext();
        }

        installServiceWorkerClientIfSupported();

        WORKER.execute(new Runnable() {
            @Override
            public void run() {
                Context app = appContext;
                if (app == null) return;

                List<String> cached = loadCachedLists(app);
                if (!cached.isEmpty()) activateRules(cached);

                SharedPreferences preferences =
                        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                long lastAttempt = preferences.getLong("last_refresh_attempt", 0L);
                boolean shouldRefresh = cached.isEmpty()
                        || System.currentTimeMillis() - lastAttempt >= REFRESH_INTERVAL_MS;

                if (shouldRefresh) {
                    preferences.edit()
                            .putLong("last_refresh_attempt", System.currentTimeMillis())
                            .apply();
                    refreshSubscriptions(app);
                }
            }
        });
    }

    public static boolean isReady() {
        YouCarAdblock current = engine;
        return current != null && current.isReady();
    }

    /** Fail open while the engine is unavailable or a JNI check fails. */
    public static boolean shouldBlock(
            String url, String sourceUrl, String requestType, String method) {
        YouCarAdblock current = engine;
        if (current == null) return false;
        try {
            return current.shouldBlock(url, sourceUrl, requestType, method);
        } catch (Throwable error) {
            Log.w(TAG, "Native request check failed; allowing request", error);
            return false;
        }
    }

    private static void installServiceWorkerClientIfSupported() {
        try {
            if (!WebViewFeature.isFeatureSupported(
                    WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) {
                Log.i(TAG, "Service Worker interception is not supported by this WebView");
                return;
            }

            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                    new ServiceWorkerClientCompat() {
                        @Override
                        public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                            return AdblockWebRequestInterceptor.interceptServiceWorker(request);
                        }
                    }
            );
            Log.i(TAG, "Service Worker ad-block callback installed");
        } catch (Throwable error) {
            Log.w(TAG, "Could not install Service Worker callback", error);
        }
    }

    private static File cacheFile(Context context, Subscription subscription) {
        File directory = new File(context.getFilesDir(), "adblock");
        if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory()) {
            Log.w(TAG, "Could not create filter cache directory");
        }
        return new File(directory, subscription.fileName);
    }

    private static String readCachedList(Context context, Subscription subscription) {
        File file = cacheFile(context, subscription);
        if (!file.isFile() || file.length() < 1L || file.length() > MAX_LIST_BYTES) {
            return null;
        }

        try (InputStream input = new AtomicFile(file).openRead();
             BufferedReader reader = new BufferedReader(
                     new InputStreamReader(input, StandardCharsets.UTF_8))) {
            StringBuilder value = new StringBuilder((int) Math.min(file.length(), 65536L));
            char[] buffer = new char[8192];
            int count;
            while ((count = reader.read(buffer)) != -1) {
                value.append(buffer, 0, count);
                if (value.length() > MAX_LIST_BYTES) return null;
            }
            String result = value.toString();
            return isPlausibleList(result) ? result : null;
        } catch (IOException error) {
            Log.w(TAG, "Could not read cached " + subscription.id, error);
            return null;
        }
    }

    private static List<String> loadCachedLists(Context context) {
        List<String> result = new ArrayList<>();
        for (Subscription subscription : SUBSCRIPTIONS) {
            String cached = readCachedList(context, subscription);
            if (cached != null) result.add(cached);
        }
        return result;
    }

    private static void refreshSubscriptions(Context context) {
        List<String> currentLists = new ArrayList<>();
        for (Subscription subscription : SUBSCRIPTIONS) {
            String value;
            try {
                value = fetchSubscription(context, subscription);
            } catch (Throwable error) {
                Log.w(TAG, "Refresh failed for " + subscription.id + "; using cache", error);
                value = readCachedList(context, subscription);
            }
            if (value != null && !value.trim().isEmpty()) currentLists.add(value);
        }

        if (!currentLists.isEmpty()) {
            activateRules(currentLists);
        } else {
            Log.w(TAG, "No filter lists are available; legacy fallback remains active");
        }
    }

    private static String fetchSubscription(Context context, Subscription subscription)
            throws IOException {
        AtomicFile atomicFile = new AtomicFile(cacheFile(context, subscription));
        SharedPreferences preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        HttpsURLConnection connection =
                (HttpsURLConnection) new URL(subscription.url).openConnection();

        try {
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(15000);
            connection.setReadTimeout(20000);
            connection.setInstanceFollowRedirects(true);
            connection.setRequestProperty("User-Agent", "YouCar/17 BraveAdblock/0.14.0");
            connection.setRequestProperty("Accept", "text/plain,*/*;q=0.8");

            String etag = preferences.getString(subscription.id + ".etag", null);
            if (etag != null) connection.setRequestProperty("If-None-Match", etag);

            long lastModified = preferences.getLong(subscription.id + ".last_modified", 0L);
            if (lastModified > 0L) connection.setIfModifiedSince(lastModified);

            int responseCode = connection.getResponseCode();
            if (!"https".equalsIgnoreCase(connection.getURL().getProtocol())) {
                throw new IOException("Filter-list redirect left HTTPS");
            }
            if (responseCode == HttpsURLConnection.HTTP_NOT_MODIFIED) {
                return readCachedList(context, subscription);
            }
            if (responseCode != HttpsURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + responseCode + " for " + subscription.id);
            }

            byte[] bytes;
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                int total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > MAX_LIST_BYTES) {
                        throw new IOException(subscription.id + " exceeds 10 MiB");
                    }
                    output.write(buffer, 0, count);
                }
                bytes = output.toByteArray();
            }

            String value = new String(bytes, StandardCharsets.UTF_8);
            if (!isPlausibleList(value)) {
                throw new IOException("Downloaded " + subscription.id
                        + " is empty or not a filter list");
            }

            FileOutputStream output = atomicFile.startWrite();
            try {
                output.write(bytes);
                output.getFD().sync();
                atomicFile.finishWrite(output);
            } catch (Throwable error) {
                atomicFile.failWrite(output);
                if (error instanceof IOException) throw (IOException) error;
                throw new IOException("Could not persist " + subscription.id, error);
            }

            preferences.edit()
                    .putString(subscription.id + ".etag", connection.getHeaderField("ETag"))
                    .putLong(subscription.id + ".last_modified", connection.getLastModified())
                    .apply();
            return value;
        } finally {
            connection.disconnect();
        }
    }

    private static boolean isPlausibleList(String value) {
        if (value == null || value.trim().isEmpty() || value.length() < 20) return false;
        String prefix = value.trim().substring(0, Math.min(value.trim().length(), 200))
                .toLowerCase(Locale.ROOT);
        return !prefix.startsWith("<!doctype html")
                && !prefix.startsWith("<html")
                && !prefix.startsWith("{\"error\"");
    }

    private static synchronized void activateRules(List<String> lists) {
        StringBuilder combined = new StringBuilder();
        for (String list : lists) {
            if (list == null || list.trim().isEmpty()) continue;
            if (combined.length() > 0) combined.append('\n');
            combined.append(list);
        }
        if (combined.length() == 0) return;

        try {
            YouCarAdblock current = engine;
            if (current == null || !current.isReady()) {
                YouCarAdblock replacement = new YouCarAdblock(combined.toString());
                if (replacement.isReady()) {
                    engine = replacement;
                    Log.i(TAG, "Brave engine initialized with " + lists.size() + " filter list(s)");
                } else {
                    replacement.close();
                    Log.w(TAG, "Native engine did not initialize");
                }
                return;
            }

            if (current.replaceFilterLists(combined.toString())) {
                Log.i(TAG, "Brave filter lists replaced");
                return;
            }

            YouCarAdblock replacement = new YouCarAdblock(combined.toString());
            if (replacement.isReady()) {
                engine = replacement;
                current.close();
                Log.i(TAG, "Brave engine recreated with refreshed rules");
            } else {
                replacement.close();
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not activate refreshed filter lists", error);
        }
    }
}
