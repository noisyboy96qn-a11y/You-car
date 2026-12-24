# APK-level Phase 2 build pipeline

This repository does not contain the original Android Gradle project. The Phase 2 integration is therefore applied to the decoded APK rather than compiled as part of an original app module.

## What the workflow does

The GitHub Actions workflow `.github/workflows/build-patched-apk.yml`:

1. Builds the Brave `adblock-rust` JNI library for `arm64-v8a` and `x86_64`.
2. Decodes `YoutubeCar-v17-Personal.apk` with Apktool 3.0.3.
3. Applies the WebView hook and marks `BrowserTab.currentPageUrl` volatile using `apk-patch/patch_apk.py`.
4. Compiles the Java JNI/runtime/interceptor adapters in `apk-patch/src` against Android API 36 and the APK's AndroidX WebKit version (1.14.0), then converts them to an additional DEX file.
5. Rebuilds the APK, adds the additional DEX, aligns native libraries and signs a test APK.
6. Uploads `You-car-Brave-Adblock.apk`, `apk-signature-report.txt` and `apk-sha256.txt` as the workflow artifact.

The app's existing package ID and app resources are retained. The existing four-host blocklist remains as a bootstrap fallback until EasyList/EasyPrivacy rules are available. Once Brave is ready, a non-blocked request is allowed through to WebView without applying the legacy blocklist afterward, so filter exceptions are respected.

## Test APK signing caveat

The workflow currently creates an ephemeral test keystore for each run because no persistent signing key is configured in this repository. As a result:

- The generated APK can be installed as a test build.
- It cannot update the original APK in place; uninstall the original first if Android reports a signature mismatch.
- An APK signed by a different workflow run will not update an earlier test build.
- Do not distribute this as a production release. Configure a persistent, protected release keystore in GitHub Actions secrets before publishing or expecting in-place upgrades.

## Coverage and verification boundary

The workflow builds two 64-bit ABIs: `arm64-v8a` and `x86_64`. Other ABIs do not have the new native engine and will retain only the legacy blocklist behavior.

A successful workflow confirms that the APK was decoded, patched, rebuilt, DEX-injected, aligned and signed. It does **not** prove device installation, correct runtime library loading, filter-list download success, or playback compatibility. Those require installation and playback tests on real Android devices/System WebView versions. Test video/audio segments, seeking/range requests, captions, thumbnails, background playback, login and consent flows before treating the build as release-ready.
