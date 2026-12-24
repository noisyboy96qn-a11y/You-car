# You-car native adblock integration contract

Phase 1 builds the Rust engine and exposes a small JNI wrapper. It does not modify the APK or install the library into the app because the repository does not yet contain the original Android/Gradle project.

## Build output

The GitHub Actions workflow uploads libyoucar_adblock.so for:

- arm64-v8a — primary Android device ABI.
- x86_64 — Android emulator ABI.

The files are laid out as Android expects:

    app/src/main/jniLibs/
      arm64-v8a/libyoucar_adblock.so
      x86_64/libyoucar_adblock.so

The workflow builds for Android API 28, matching the minSdk observed in the supplied APK. Confirm the original project's minSdk and ABI support before copying the libraries into a production build.

## Kotlin wrapper

YouCarAdblock.kt is the reference wrapper. Copy it into the restored Android app under:

    app/src/main/java/com/otonoj1301/ytcar/adblock/YouCarAdblock.kt

The native library name must remain youcar_adblock.

## Request type mapping

WebResourceRequest does not provide the browser's true resource type. The caller must map with a conservative heuristic:

| Android hint | Brave request type |
|---|---|
| isForMainFrame | document |
| Accept: image/* | image |
| Accept: text/css | stylesheet |
| Accept: video/* or audio/* | media |
| Accept: font/* | font |
| Accept: javascript / script context where known | script |
| Accept: */* or ambiguous | other |

Do not guess media vs script for ambiguous YouTube requests. Unknown requests should use other and fail open if there is uncertainty.

## API behavior

- Create one engine with the complete newline-separated filter text.
- Reuse it for all tabs and requests.
- Use the current top-level page URL for sourceUrl when known.
- shouldBlock() returns false on invalid input/closed engine/poisoned lock (fail-open).
- Replace the full ruleset by calling replaceFilterLists(); do not try to mutate a compiled engine.
- Call close() exactly once when the app-level engine owner is shut down.

## Still required in the app project

1. Restore the original Gradle/Kotlin project and verify the exact package and build variants.
2. Add the .so files under app/src/main/jniLibs/.
3. Copy the Kotlin wrapper to the app source tree.
4. Initialize the engine off the main thread using filter list text loaded from assets or the app's storage.
5. Integrate the decision into the existing BrowserClient.shouldInterceptRequest() and separately assess Service Worker interception.
6. Return a valid empty WebResourceResponse only for a positive block decision; return null for allow decisions so WebView keeps its existing network path.

Do not use JADX output as the canonical source project. The existing media/player bridge, tab model, cookies and navigation policy must remain unchanged during the first integration patch.
