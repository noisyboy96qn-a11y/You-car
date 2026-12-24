# Brave adblock-rust integration plan — You-car

Status: **APK reconnaissance complete; source integration not started.**

## 1. APK findings

Analysis input: \`YoutubeCar-v17-Personal.apk\` from the \`main\` branch.

| Item | Observed value |
|---|---|
| Android package | \`com.ltdat.ytcar\` |
| Main activity | \`com.otonoj1301.ytcar.MainActivity\` |
| APK version metadata | \`versionName=0.1.1\`, \`versionCode=1\` |
| minSdk / targetSdk | 28 / 36 |
| DEX | 3 files |
| Native libraries in APK | No \`.so\` entries found |
| Browser technology | Android \`WebView\` |
| Main browser view | \`com.otonoj1301.ytcar.p017ui.PlaybackWebView\` |

The repository currently contains the APK and this analysis workflow, but not the original Gradle project or Android source tree. JADX source is reconstructed output, not a replacement for original source.

## 2. Existing browser and ad-blocking path

The decompiled APK identifies the following integration points:

- \`PlaybackWebView\` extends \`android.webkit.WebView\`.
- \`PlayerScreen.configureWeb(BrowserTab)\` enables JavaScript and DOM storage, configures media playback, sets \`BrowserClient\` / \`ChromeClient\`, and installs the \`YTCarBridge\` JavaScript message bridge.
- \`PlayerScreen.BrowserClient.shouldInterceptRequest(WebView, WebResourceRequest)\` currently calls \`MediaButtonHelper.shouldInterceptAd(request)\`; when that returns null it delegates to \`super.shouldInterceptRequest\`.
- \`MediaButtonHelper.shouldInterceptAd\` is a small host-substring blocklist for \`doubleclick.net\`, \`googlesyndication.com\`, \`googleadservices.com\`, and \`adservice.google.\`. A match returns an empty \`WebResourceResponse\`.
- App-specific sources do not show an installed \`ServiceWorkerClient\`; AndroidX WebKit service-worker classes are bundled in the APK.

**Recommended insertion point:** keep the existing \`BrowserClient\` callback and replace/compose the current static helper with a dedicated \`AdblockInterceptor\`. Preserve the current helper as a fallback during rollout.

Do not change the JavaScript player bridge, navigation allow/deny rules, media session, cookie settings, or tab lifecycle as part of the first integration patch.

## 3. Target architecture

\`\`\`text
WebView request
    |
    v
PlayerScreen.BrowserClient.shouldInterceptRequest(...)
    |
    v
AdblockInterceptor (Java/Kotlin adapter)
    |  URL, top-level source URL, method, request type (best effort)
    v
JNI bridge
    |
    v
Rust AdblockEngine
    |-- FilterSet (EasyList + EasyPrivacy; optional additional lists)
    |-- Engine::check_network_request(Request)
    v
Block decision
    |-- blocked --> empty WebResourceResponse (no network fetch)
    |-- allowed --> return null / preserve current WebView behavior
\`\`\`

The Rust layer should own filter parsing and matching only. Android should continue owning WebView lifecycle, cookies, media playback, tabs, UI, and request-response adaptation.

## 4. Rust crate and engine design

Use Brave's \`adblock\` crate, from the \`brave/adblock-rust\` repository. The inspected upstream \`Cargo.toml\` reports version \`0.14.0\`, Rust edition 2024, and toolchain channel \`1.100\`.

Initial Cargo configuration to evaluate:

\`\`\`toml
[lib]
crate-type = ["cdylib"]

[dependencies]
adblock = {
  version = "0.14.0",
  default-features = false,
  features = ["embedded-domain-resolver", "full-regex-handling"]
}
\`\`\`

Leaving out the \`single-thread\` feature allows the engine to be \`Send + Sync\`; the crate README notes that single-thread access is still preferable for performance. Serialize calls through a Rust mutex or a dedicated engine worker, and benchmark this choice on the actual WebView callback workload.

Engine lifecycle:

1. Load bundled starter lists and/or downloaded filter-list text into \`FilterSet\`.
2. Build one \`Engine::new_with_filter_set(filter_set)\` during application initialization, off the UI thread.
3. Reuse that engine for requests; never rebuild it per URL.
4. When subscriptions change, build a replacement engine and atomically swap it in. The API documents that an engine is not designed for rules being added/removed after initial construction.
5. Optionally persist \`Engine::serialize()\` output as a disposable cache. Tag it with the adblock crate version and filter-list revisions; rebuild it whenever either changes.

The JNI surface should be deliberately small: initialize/load lists, evaluate one request, update lists, return diagnostics. Keep Rust strings/objects and JNI local references scoped to one call; do not expose Rust pointers to Java.

## 5. Android request adapter: important limitations

The Android \`WebResourceRequest\` API exposes URL, method, request headers, main-frame state, redirect state and user-gesture state, but **does not expose the browser's resource type**. Brave's \`Request::new(url, source_url, request_type, method)\` requires a request type. An adapter therefore needs a tested heuristic:

- Main-frame request: \`document\`.
- Otherwise inspect \`Accept\` headers for image, stylesheet, media and script hints.
- Treat ambiguous requests conservatively as \`other\`; do not guess a type that could block YouTube media.
- Use the current top-level page URL as source context initially, documenting that it can be inaccurate for nested frames.

Android documents that \`shouldInterceptRequest\` runs off the UI thread, sees only the initial URL in a redirect chain, and is not called for \`javascript:\`, \`blob:\`, or Android asset URLs. It is not a universal interception point for every request made by a page.

A second integration point should be evaluated for service-worker traffic: AndroidX \`ServiceWorkerControllerCompat\` / \`ServiceWorkerClientCompat\`. It is a separate callback and is available only when the WebView feature is supported. Use the same Rust decision function from both callbacks.

Blocking should return a valid empty \`WebResourceResponse\` (for example a 204 response with an empty stream and appropriate headers), not fetch the resource and then discard it. Allow decisions should preserve current WebView behavior.

## 6. Cosmetic filtering — phase 2, not the first patch

After network filtering is stable:

- Query \`Engine::url_cosmetic_resources(pageUrl)\` when a page is about to finish loading.
- Inject page-specific CSS into the page through the existing WebView JavaScript path.
- If generic cosmetic filtering is needed, use the engine's hidden class/id selector APIs and add DOM observation carefully.
- Add uBlock resource/scriptlet support only after deciding how resource assets will be packaged, versioned, and updated.

The app already injects \`facebookLayoutScript\` and \`bridgeScript\` in \`onPageFinished\`. Keep those scripts intact and compose cosmetic CSS as a separate, narrowly scoped injection.

## 7. Delivery phases

### Phase 0 — source and baseline

- Obtain the original Android Studio/Gradle project and confirm the actual release ABIs, NDK version, minSdk and signing configuration.
- Record baseline behavior for YouTube playback, search, sign-in, cookies, multiple tabs, background playback, and car projection.
- Keep the current APK untouched.

### Phase 1 — Rust Android library

- Add a small Rust crate with \`cdylib\` output and JNI entry points.
- Build for the actual release ABIs (likely arm64-v8a first; add x86_64 for emulator/testing and 32-bit only if supported by the release policy).
- Package libraries in the app through Gradle \`jniLibs\` or the project's existing native build pipeline.
- Add unit tests for allow, block, exception, first-party, third-party and malformed URL cases.

### Phase 2 — network filtering

- Add \`AdblockInterceptor\` and connect it only to \`BrowserClient.shouldInterceptRequest\`.
- Preserve the existing Google-domain block helper as fallback during early rollout.
- Start with EasyList and EasyPrivacy; add other lists only after measuring rule compatibility and memory use.
- Add a fail-open state when engine initialization or list refresh fails, so browsing and playback continue.
- Add per-request diagnostics counters without logging full URLs or query strings by default.

### Phase 3 — service workers and cosmetic rules

- Test whether target WebView versions support service-worker interception, then install the separate client if needed.
- Add cosmetic CSS injection behind a setting/feature flag.
- Verify that player controls, subtitles, sign-in, consent prompts and video layouts are not hidden.

### Phase 4 — settings, updates and release

- Add enable/disable, list status, last update and exception-list settings.
- Update filter subscriptions over HTTPS with conditional requests and atomic replacement.
- Build signed APKs for supported ABIs and compare size, startup time, memory and request latency against baseline.

## 8. Acceptance tests and release gates

- YouTube video, audio, thumbnails, subtitles and playback controls continue working.
- Ads and tracking requests matched by enabled lists are blocked; exception rules still work.
- First-party media and authentication requests are not blocked by request-type guesswork.
- All tabs use the same current filter rules.
- Engine initialization/list updates do not block the UI thread.
- Missing/corrupt lists or unavailable native libraries do not prevent normal browsing.
- Service-worker and redirect behavior is documented in test results.
- APK size, cold start, memory and callback latency remain within agreed limits.
- The new APK is built and signed from the original project, not by editing this decompiled output.

## 9. Current blockers / required source inputs

The analysis repository has no \`settings.gradle\`, \`build.gradle\`, Gradle wrapper, Kotlin/Java source tree or NDK configuration. The APK proves the WebView interception point but cannot tell us the intended native build pipeline, supported ABIs, signing process, or source-level tests.

Before implementation, add the original Android project (or a source archive) to the repository. Do not use JADX output as the canonical project or commit a rebuilt APK until the original build/signing setup is recovered.

## 10. Evidence and references

- APK decompilation run and artifact: https://github.com/noisyboy96qn-a11y/You-car/actions/runs/51471128862
- Brave engine: https://github.com/brave/adblock-rust
- Brave Rust API: https://docs.rs/adblock/0.14.0/adblock/
- Android WebView interception: https://developer.android.com/reference/android/webkit/WebViewClient#shouldInterceptRequest(android.webkit.WebView,android.webkit.WebResourceRequest)
- Android service-worker interception: https://developer.android.com/reference/androidx/webkit/ServiceWorkerClientCompat
- JADX release used: https://github.com/skylot/jadx/releases/tag/v1.5.7
- Apktool release used: https://github.com/iBotPeaches/Apktool/releases/tag/v3.0.3


## Phase 2 implementation update (2026-12-24)

Added Android integration sources under `android-integration/`:

- process-wide filter-list runtime with cache-first startup and HTTPS refresh;
- WebView request adapter and optional Service Worker callback;
- JNI lifecycle lock for concurrent request checks and filter replacement;
- R8/ProGuard keep rules;
- exact PlayerScreen/BrowserClient source integration guide in `docs/PHASE-2-WEBVIEW-INTEGRATION.md`.

The current decompiled PlayerScreen source shows the precise interception point, but the original Gradle project is still absent. Therefore the phase 2 adapter has been authored and committed, while the final source merge, Android compile, device playback regression tests, and rebuilt APK remain blocked on restoring the original Android project.
