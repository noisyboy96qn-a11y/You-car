package com.otonoj1301.ytcar.adblock;

import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;

/** Maps WebView request metadata to Brave's ABP request model. */
public final class AdblockWebRequestInterceptor {
    private AdblockWebRequestInterceptor() {}

    private static String header(WebResourceRequest request, String name) {
        Map<String, String> headers = request.getRequestHeaders();
        if (headers == null) return null;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean isHttps(String value) {
        return value != null && value.regionMatches(true, 0, "https://", 0, 8);
    }

    private static String requestType(WebResourceRequest request) {
        if (request.isForMainFrame()) return "document";

        String destination = header(request, "Sec-Fetch-Dest");
        if (destination != null) {
            destination = destination.trim().toLowerCase(Locale.ROOT);
            switch (destination) {
                case "document": return "document";
                case "iframe":
                case "frame": return "subdocument";
                case "script":
                case "worker":
                case "sharedworker":
                case "serviceworker": return "script";
                case "style": return "stylesheet";
                case "image": return "image";
                case "font": return "font";
                case "audio":
                case "video":
                case "track": return "media";
                case "empty":
                    String mode = header(request, "Sec-Fetch-Mode");
                    if (mode != null) {
                        mode = mode.trim().toLowerCase(Locale.ROOT);
                        if ("cors".equals(mode) || "same-origin".equals(mode)
                                || "no-cors".equals(mode)) {
                            return "xmlhttprequest";
                        }
                    }
                    break;
                default:
                    break;
            }
        }

        String accept = header(request, "Accept");
        accept = accept == null ? "" : accept.toLowerCase(Locale.ROOT);
        if (accept.contains("text/css")) return "stylesheet";
        if (accept.contains("image/")) return "image";
        if (accept.contains("font/") || accept.contains("application/font")
                || accept.contains("application/vnd.ms-fontobject")) return "font";
        if (accept.contains("video/") || accept.contains("audio/")) return "media";
        if (accept.contains("javascript") || accept.contains("ecmascript")) return "script";
        return "other";
    }

    public static WebResourceResponse intercept(
            WebResourceRequest request, String topLevelPageUrl) {
        if (request == null || request.getUrl() == null) return null;

        String url = request.getUrl().toString();
        if (!isHttps(url)) return null;

        final String sourceUrl;
        if (request.isForMainFrame()) {
            sourceUrl = url;
        } else {
            if (!isHttps(topLevelPageUrl)) return null;
            sourceUrl = topLevelPageUrl;
        }

        boolean blocked = AdblockRuntime.shouldBlock(
                url,
                sourceUrl,
                requestType(request),
                request.getMethod()
        );
        return blocked ? blockedResponse() : null;
    }

    public static WebResourceResponse interceptServiceWorker(WebResourceRequest request) {
        String referer = header(request, "Referer");
        if (!isHttps(referer)) return null;
        return intercept(request, referer);
    }

    private static WebResourceResponse blockedResponse() {
        return new WebResourceResponse(
                "text/plain",
                "UTF-8",
                204,
                "No Content",
                Collections.<String, String>emptyMap(),
                new ByteArrayInputStream(new byte[0])
        );
    }
}
