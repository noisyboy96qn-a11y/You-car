# Phase 2 — WebView network interception

## Confirmed integration points from the supplied APK

The JADX output confirms:

- PlayerScreen.configureWeb(BrowserTab) creates each PlaybackWebView.
- BrowserClient.shouldInterceptRequest(WebView, WebResourceRequest) currently calls MediaButtonHelper.shouldInterceptAd(request).
- The helper blocks only four Google ad host patterns: DoubleClick, Google Syndication, Google Ad Services and Google AdService.
- BrowserTab.currentPageUrl is the current top-level page/source context.
- No app-owned Service Worker callback was found in the decompiled application sources.

This phase adds Android-side integration classes and a precise source-level change for those locations. It does not modify or repack the decompiled APK.

## Added files

- android-integration/AdblockRuntime.kt: process-wide engine owner, cached filter lists, HTTPS refresh and a separate Service Worker callback.
- android-integration/AdblockWebRequestInterceptor.kt: maps Android request metadata to Brave request types and returns an empty 204 response for positive block decisions.
- android-integration/YouCarAdblock.kt: JNI lifecycle lock. Request checks can continue against the old engine while Rust compiles a replacement ruleset.
- android-integration/proguard-rules.pro: preserves native JNI method names.

Copy the Kotlin files into:

    app/src/main/java/com/otonoj1301/ytcar/adblock/

Merge the ProGuard rules into the app's R8/ProGuard rules file.

## Exact source integration

### 1. Start the runtime from PlayerScreen.configureWeb

At the beginning of configureWeb(BrowserTab browserTab), before assigning the WebViewClient, add:

    AdblockRuntime.initialize(host.context());

This only schedules cache and network work; it does not block the UI thread.

### 2. Make the current page URL safe to read from the WebView callback thread

In BrowserTab, change the current page field to:

    volatile String currentPageUrl;

The field is updated by page navigation callbacks and read by shouldInterceptRequest, which WebView may invoke away from the UI thread.

### 3. Replace BrowserClient.shouldInterceptRequest

The decompiled implementation currently behaves like this:

~~~java
WebResourceResponse old = MediaButtonHelper.shouldInterceptAd(webResourceRequest);
return old != null ? old : super.shouldInterceptRequest(webView, webResourceRequest);
~~~

Replace the body with:

~~~java
if (AdblockRuntime.isReady()) {
    WebResourceResponse brave = AdblockWebRequestInterceptor.intercept(
        webResourceRequest,
        this.tab.currentPageUrl
    );
    return brave != null
        ? brave
        : super.shouldInterceptRequest(webView, webResourceRequest);
}

// Keep the old fallback active until the first usable filter lists are loaded.
WebResourceResponse legacy = MediaButtonHelper.shouldInterceptAd(webResourceRequest);
return legacy != null
    ? legacy
    : super.shouldInterceptRequest(webView, webResourceRequest);
~~~

Do not run the legacy host blocklist after Brave says "allow": that would override EasyList exception rules. The old helper is only a bootstrap fallback before the native engine has usable rules.

## Filter subscriptions and cache

The runtime uses these HTTPS subscriptions:

- EasyList: https://easylist.to/easylist/easylist.txt
- EasyPrivacy: https://easylist.to/easylist/easyprivacy.txt

Behavior:

1. On startup, read any cached list from the app's private files directory.
2. Activate cached rules before attempting network refresh.
3. Refresh at most once every 24 hours, or immediately when no cached list exists.
4. Send ETag and Last-Modified validators.
5. Enforce a 10 MiB maximum per list and reject empty/HTML error responses.
6. Write refreshed content with Android AtomicFile and replace the in-memory engine only after parsing a complete replacement ruleset.
7. If lists or the native library are unavailable, fail open and keep the legacy fallback active.

The inspected APK already declares the INTERNET permission. The runtime does not require a new permission.

Review subscription terms before redistributing or mirroring filter-list contents. The lists are downloaded at runtime rather than bundled in this repository.

## Request type and source URL mapping

The Android API does not expose the browser's canonical resource type. The interceptor therefore prefers Sec-Fetch-Dest and Sec-Fetch-Mode, then uses Accept headers. Unknown requests remain other.

For main-frame requests, the request URL is its source URL. For subresources, the current top-level page URL is required. When there is no valid HTTPS source context, the interceptor fails open instead of guessing first-party/third-party status.

## Service Worker path

The runtime checks WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST and installs ServiceWorkerClientCompat only when supported.

Service Worker callbacks are global and do not identify the owning WebView/tab. This adapter uses HTTPS Referer as source context. If no usable Referer is supplied, it fails open. Confirm this behavior on the target Android System WebView version; do not assume every Service Worker request contains a usable Referer.

## Validation checklist

The repository still has no original Gradle/Android Studio project. These files therefore have not yet been compiled against the app's exact AndroidX dependency versions or installed into a new APK.

After restoring the original project:

1. Build a debug APK with minSdk 28 and the intended native ABIs.
2. Test offline cold start: native rules are unavailable and the legacy fallback remains active.
3. Test online first launch: both lists download, cache, and activate without blocking the UI thread.
4. Test subsequent launch: cached rules activate before refresh.
5. Test DASH/HLS segments, range requests, audio-only/background playback, thumbnails, subtitles, fonts, player scripts, sign-in, consent and account endpoints.
6. Verify that YouTube media requests are never incorrectly blocked. If an error occurs, refine request-type/source mapping or add a narrow exception backed by a reproducible test; do not broadly allow all Google domains.
7. Test Service Worker requests on the installed WebView version. Disable that path if Referer/source context is unreliable.
8. Compare playback, network errors, startup latency and memory with the unmodified app.
9. Build and sign from the original Android project. Do not repack the decompiled APK as the production build.

## Scope boundary

This phase does not rewrite the JavaScript player bridge, navigation rules, cookies, tab model, media session or UI. It does not create a new APK because the original Gradle source project is not present in this repository.
