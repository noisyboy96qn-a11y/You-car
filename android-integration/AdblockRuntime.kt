package com.otonoj1301.ytcar.adblock

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import android.webkit.WebResourceRequest
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * Process-wide owner of the Brave engine and filter-list cache.
 * initialize() is non-blocking: cached rules load and network refresh run on a worker thread.
 */
object AdblockRuntime {
    private const val TAG = "YouCarAdblock"
    private const val PREFS = "youcar_adblock"
    private const val MAX_LIST_BYTES = 10 * 1024 * 1024
    private const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L

    private data class Subscription(val id: String, val url: String, val fileName: String)

    private val subscriptions = listOf(
        Subscription("easylist", "https://easylist.to/easylist/easylist.txt", "easylist.txt"),
        Subscription("easyprivacy", "https://easylist.to/easylist/easyprivacy.txt", "easyprivacy.txt"),
    )

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "youcar-adblock-updater").apply { isDaemon = true }
    }

    @Volatile private var engine: YouCarAdblock? = null
    @Volatile private var initialized = false
    private var appContext: Context? = null

    /** Safe to call from PlayerScreen.configureWeb(); performs no I/O on the caller's thread. */
    @JvmStatic
    fun initialize(context: Context) {
        synchronized(this) {
            if (initialized) return
            initialized = true
            appContext = context.applicationContext
        }

        installServiceWorkerClientIfSupported()

        worker.execute {
            val app = appContext ?: return@execute
            val cached = loadCachedLists(app)
            if (cached.isNotEmpty()) activateRules(cached)

            val preferences = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val lastAttempt = preferences.getLong("last_refresh_attempt", 0L)
            val shouldRefresh = cached.isEmpty() ||
                System.currentTimeMillis() - lastAttempt >= REFRESH_INTERVAL_MS

            if (shouldRefresh) {
                preferences.edit()
                    .putLong("last_refresh_attempt", System.currentTimeMillis())
                    .apply()
                refreshSubscriptions(app)
            }
        }
    }

    @JvmStatic
    fun isReady(): Boolean = engine?.isReady == true

    /** Fail open when rules/native engine are not ready or a JNI operation fails. */
    @JvmStatic
    fun shouldBlock(url: String, sourceUrl: String, requestType: String, method: String): Boolean {
        val current = engine ?: return false
        return try {
            current.shouldBlock(url, sourceUrl, requestType, method)
        } catch (error: Throwable) {
            Log.w(TAG, "Native request check failed; allowing request", error)
            false
        }
    }

    private fun installServiceWorkerClientIfSupported() {
        try {
            if (!WebViewFeature.isFeatureSupported(
                    WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST
                )
            ) {
                Log.i(TAG, "Service Worker interception is not supported by this WebView")
                return
            }

            ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest) =
                        AdblockWebRequestInterceptor.interceptServiceWorker(request)
                }
            )
            Log.i(TAG, "Service Worker ad-block callback installed")
        } catch (error: Throwable) {
            Log.w(TAG, "Could not install Service Worker callback", error)
        }
    }

    private fun cacheFile(context: Context, subscription: Subscription): File {
        val directory = File(context.filesDir, "adblock").apply { mkdirs() }
        return File(directory, subscription.fileName)
    }

    private fun readCachedList(context: Context, subscription: Subscription): String? {
        val file = cacheFile(context, subscription)
        if (!file.isFile || file.length() !in 1..MAX_LIST_BYTES.toLong()) return null

        return try {
            AtomicFile(file).openRead().bufferedReader(StandardCharsets.UTF_8).use {
                it.readText()
            }.takeIf(::isPlausibleList)
        } catch (error: IOException) {
            Log.w(TAG, "Could not read cached ${subscription.id}", error)
            null
        }
    }

    private fun loadCachedLists(context: Context): List<String> =
        subscriptions.mapNotNull { readCachedList(context, it) }

    private fun refreshSubscriptions(context: Context) {
        val currentLists = mutableListOf<String>()

        subscriptions.forEach { subscription ->
            val list = try {
                fetchSubscription(context, subscription)
            } catch (error: Throwable) {
                Log.w(TAG, "Refresh failed for ${subscription.id}; using cache", error)
                readCachedList(context, subscription)
            }
            if (!list.isNullOrBlank()) currentLists += list
        }

        if (currentLists.isNotEmpty()) {
            activateRules(currentLists)
        } else {
            Log.w(TAG, "No filter lists are available; legacy fallback remains active")
        }
    }

    private fun fetchSubscription(context: Context, subscription: Subscription): String? {
        val atomicFile = AtomicFile(cacheFile(context, subscription))
        val preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val connection = URL(subscription.url).openConnection() as HttpsURLConnection

        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "YouCar/17 BraveAdblock/0.14.0")
            connection.setRequestProperty("Accept", "text/plain,*/*;q=0.8")

            preferences.getString("${subscription.id}.etag", null)?.let {
                connection.setRequestProperty("If-None-Match", it)
            }
            val lastModified = preferences.getLong("${subscription.id}.last_modified", 0L)
            if (lastModified > 0L) connection.setIfModifiedSince(lastModified)

            val responseCode = connection.responseCode
            if (connection.url.protocol != "https") {
                throw IOException("Filter-list redirect left HTTPS")
            }
            if (responseCode == HttpsURLConnection.HTTP_NOT_MODIFIED) {
                return readCachedList(context, subscription)
            }
            if (responseCode != HttpsURLConnection.HTTP_OK) {
                throw IOException("HTTP $responseCode for ${subscription.id}")
            }

            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_LIST_BYTES) {
                        throw IOException("${subscription.id} exceeds the 10 MiB limit")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }

            val text = String(bytes, StandardCharsets.UTF_8)
            if (!isPlausibleList(text)) {
                throw IOException("Downloaded ${subscription.id} is empty or not a filter list")
            }

            val output = atomicFile.startWrite()
            try {
                output.write(bytes)
                output.fd.sync()
                atomicFile.finishWrite(output)
            } catch (error: Throwable) {
                atomicFile.failWrite(output)
                throw error
            }

            preferences.edit()
                .putString("${subscription.id}.etag", connection.getHeaderField("ETag"))
                .putLong("${subscription.id}.last_modified", connection.lastModified)
                .apply()

            return text
        } finally {
            connection.disconnect()
        }
    }

    private fun isPlausibleList(value: String): Boolean {
        if (value.isBlank() || value.length < 20) return false
        val prefix = value.trimStart().take(200).lowercase()
        return !prefix.startsWith("<!doctype html") &&
            !prefix.startsWith("<html") &&
            !prefix.startsWith("{\"error\"")
    }

    private fun activateRules(lists: List<String>) {
        val combined = lists.joinToString(separator = "\n")
        if (combined.isBlank()) return

        try {
            val current = engine
            if (current == null || !current.isReady) {
                val replacement = YouCarAdblock(combined)
                if (replacement.isReady) {
                    engine = replacement
                    Log.i(TAG, "Brave engine initialized with ${lists.size} filter list(s)")
                } else {
                    replacement.close()
                    Log.w(TAG, "Native engine did not initialize")
                }
                return
            }

            if (current.replaceFilterLists(combined)) {
                Log.i(TAG, "Brave filter lists replaced")
            } else {
                val replacement = YouCarAdblock(combined)
                if (replacement.isReady) {
                    engine = replacement
                    current.close()
                    Log.i(TAG, "Brave engine recreated with refreshed rules")
                } else {
                    replacement.close()
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "Could not activate refreshed filter lists", error)
        }
    }
}
