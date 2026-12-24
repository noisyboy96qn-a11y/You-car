#!/usr/bin/env python3
"""Apply the Brave adblock integration to the decoded You-car APK."""

from __future__ import annotations

import argparse
import re
import shutil
from pathlib import Path


BROWSER_CLIENT = Path(
    "smali/com/otonoj1301/ytcar/ui/PlayerScreen$BrowserClient.smali"
)
PLAYER_SCREEN = Path("smali/com/otonoj1301/ytcar/ui/PlayerScreen.smali")
BROWSER_TAB = Path("smali/com/otonoj1301/ytcar/ui/PlayerScreen$BrowserTab.smali")

INTERCEPT_METHOD = """.method public shouldInterceptRequest(Landroid/webkit/WebView;Landroid/webkit/WebResourceRequest;)Landroid/webkit/WebResourceResponse;
    .locals 1

    invoke-static {}, Lcom/otonoj1301/ytcar/adblock/AdblockRuntime;->isReady()Z
    move-result v0
    if-eqz v0, :legacy

    iget-object v0, p0, Lcom/otonoj1301/ytcar/ui/PlayerScreen$BrowserClient;->tab:Lcom/otonoj1301/ytcar/ui/PlayerScreen$BrowserTab;
    iget-object v0, v0, Lcom/otonoj1301/ytcar/ui/PlayerScreen$BrowserTab;->currentPageUrl:Ljava/lang/String;
    invoke-static {p2, v0}, Lcom/otonoj1301/ytcar/adblock/AdblockWebRequestInterceptor;->intercept(Landroid/webkit/WebResourceRequest;Ljava/lang/String;)Landroid/webkit/WebResourceResponse;
    move-result-object v0
    if-eqz v0, :allow
    return-object v0
    :allow
    invoke-super {p0, p1, p2}, Landroid/webkit/WebViewClient;->shouldInterceptRequest(Landroid/webkit/WebView;Landroid/webkit/WebResourceRequest;)Landroid/webkit/WebResourceResponse;
    move-result-object v0
    return-object v0

    :legacy
    invoke-static {p2}, Lcom/otonoj1301/ytcar/mod/MediaButtonHelper;->shouldInterceptAd(Landroid/webkit/WebResourceRequest;)Landroid/webkit/WebResourceResponse;
    move-result-object v0
    if-eqz v0, :allow
    return-object v0
.end method"""


def replace_method(source: str, signature: str, replacement: str, label: str) -> str:
    pattern = re.compile(
        re.escape(signature) + r".*?^\.end method\s*",
        flags=re.MULTILINE | re.DOTALL,
    )
    updated, count = pattern.subn(replacement + "\n\n", source, count=1)
    if count != 1:
        raise RuntimeError(f"Could not uniquely locate {label} in decoded APK")
    return updated


def apply_patches(decoded: Path) -> None:
    browser_client = decoded / BROWSER_CLIENT
    player_screen = decoded / PLAYER_SCREEN
    browser_tab = decoded / BROWSER_TAB

    for path in (browser_client, player_screen, browser_tab):
        if not path.is_file():
            raise FileNotFoundError(f"Expected Smali file is missing: {path}")

    client_text = browser_client.read_text(encoding="utf-8")
    if "AdblockWebRequestInterceptor;->intercept" not in client_text:
        client_text = replace_method(
            client_text,
            ".method public shouldInterceptRequest(Landroid/webkit/WebView;Landroid/webkit/WebResourceRequest;)Landroid/webkit/WebResourceResponse;",
            INTERCEPT_METHOD,
            "BrowserClient.shouldInterceptRequest",
        )
        browser_client.write_text(client_text, encoding="utf-8")

    screen_text = player_screen.read_text(encoding="utf-8")
    method_start = screen_text.find(
        ".method private configureWeb(Lcom/otonoj1301/ytcar/ui/PlayerScreen$BrowserTab;)V"
    )
    if method_start < 0:
        raise RuntimeError("Could not locate PlayerScreen.configureWeb")

    method_end = screen_text.find(".end method", method_start)
    if method_end < 0:
        raise RuntimeError("PlayerScreen.configureWeb has no end marker")

    method_text = screen_text[method_start:method_end]
    if "AdblockRuntime;->initialize" not in method_text:
        locals_match = re.search(r"(?m)^    \.locals (\d+)\s*$", method_text)
        if not locals_match:
            raise RuntimeError("Could not locate local-register declaration in configureWeb")
        local_count = int(locals_match.group(1))
        if local_count < 5:
            raise RuntimeError(
                f"Unexpected configureWeb local-register count: {local_count}"
            )
        locals_decl = locals_match.group(0)
        method_text = method_text.replace(
            locals_decl,
            "    .locals 6",
            1,
        )
        insertion = """
    iget-object v0, p0, Lcom/otonoj1301/ytcar/ui/PlayerScreen;->host:Lcom/otonoj1301/ytcar/ui/UiHost;
    invoke-interface {v0}, Lcom/otonoj1301/ytcar/ui/UiHost;->context()Landroid/content/Context;
    move-result-object v0
    invoke-static {v0}, Lcom/otonoj1301/ytcar/adblock/AdblockRuntime;->initialize(Landroid/content/Context;)V
"""
        insert_at = method_text.find("\n", locals_match.start())
        if insert_at < 0:
            raise RuntimeError("Could not insert adblock initialization")
        method_text = method_text[: insert_at + 1] + insertion + method_text[insert_at + 1 :]
        screen_text = screen_text[:method_start] + method_text + screen_text[method_end:]
        player_screen.write_text(screen_text, encoding="utf-8")

    tab_text = browser_tab.read_text(encoding="utf-8")
    old_field = ".field currentPageUrl:Ljava/lang/String;"
    new_field = ".field volatile currentPageUrl:Ljava/lang/String;"
    if new_field not in tab_text:
        if old_field not in tab_text:
            raise RuntimeError("Could not locate BrowserTab.currentPageUrl field")
        tab_text = tab_text.replace(old_field, new_field, 1)
        browser_tab.write_text(tab_text, encoding="utf-8")

    apktool_yml = decoded / "apktool.yml"
    yml_text = apktool_yml.read_text(encoding="utf-8")
    if "\n- so\n" not in yml_text and not yml_text.endswith("\n- so\n"):
        marker = "doNotCompress:\n"
        if marker not in yml_text:
            raise RuntimeError("apktool.yml has no doNotCompress section")
        yml_text = yml_text.replace(marker, marker + "- so\n", 1)
        apktool_yml.write_text(yml_text, encoding="utf-8")


def copy_native_libraries(source: Path, decoded: Path) -> None:
    for abi in ("arm64-v8a", "x86_64"):
        library = source / abi / "libyoucar_adblock.so"
        if not library.is_file():
            raise FileNotFoundError(f"Native library missing: {library}")
        destination = decoded / "lib" / abi / "libyoucar_adblock.so"
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(library, destination)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--decoded", type=Path, required=True)
    parser.add_argument("--native-libs", type=Path, required=True)
    args = parser.parse_args()

    apply_patches(args.decoded)
    copy_native_libraries(args.native_libs, args.decoded)

    print("Patched WebView interception and initialization hooks.")
    print("Marked currentPageUrl volatile for request-thread visibility.")
    print("Added arm64-v8a and x86_64 Brave native libraries.")
    print("Added .so to apktool's uncompressed file extensions.")


if __name__ == "__main__":
    main()
