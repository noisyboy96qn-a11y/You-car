package com.otonoj1301.ytcar.adblock

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Adapts Android WebResourceRequest metadata to Brave's Request model.
 * Unknown request types remain "other"; missing page context is allowed rather than guessed.
 */
object AdblockWebRequestInterceptor {
    private fun header(request: WebResourceRequest, name: String): String? =
        request.requestHeaders.entries.firstOrNull {
            it.key.equals(name, ignoreCase = true)
        }?.value

    private fun isHttps(value: String?): Boolean =
        value?.startsWith("https://", ignoreCase = true) == true

    private fun requestType(request: WebResourceRequest): String {
        if (request.isForMainFrame) return "document"

        val destination = header(request, "Sec-Fetch-Dest")
            ?.trim()
            ?.lowercase(Locale.ROOT)

        when (destination) {
            "document" -> return "document"
            "iframe", "frame" -> return "subdocument"
            "script", "worker", "sharedworker", "serviceworker" -> return "script"
            "style" -> return "stylesheet"
            "image" -> return "image"
            "font" -> return "font"
            "audio", "video", "track" -> return "media"
            "empty" -> {
                val mode = header(request, "Sec-Fetch-Mode")
                    ?.trim()
                    ?.lowercase(Locale.ROOT)
                if (mode == "cors" || mode == "same-origin" || mode == "no-cors") {
                    return "xmlhttprequest"
                }
            }
        }

        val accept = header(request, "Accept")?.lowercase(Locale.ROOT).orEmpty()
        return when {
            accept.contains("text/css") -> "stylesheet"
            accept.contains("image/") -> "image"
            accept.contains("font/") ||
                accept.contains("application/font") ||
                accept.contains("application/vnd.ms-fontobject") -> "font"
            accept.contains("video/") || accept.contains("audio/") -> "media"
            accept.contains("javascript") || accept.contains("ecmascript") -> "script"
            else -> "other"
        }
    }

    /** 204 empty response for positive block decisions; null preserves normal WebView behavior. */
    @JvmStatic
    fun intercept(
        request: WebResourceRequest,
        topLevelPageUrl: String?,
    ): WebResourceResponse? {
        val url = request.url?.toString() ?: return null
        if (!isHttps(url)) return null

        val sourceUrl = if (request.isForMainFrame) {
            url
        } else {
            topLevelPageUrl?.takeIf(::isHttps) ?: return null
        }

        val blocked = AdblockRuntime.shouldBlock(
            url = url,
            sourceUrl = sourceUrl,
            requestType = requestType(request),
            method = request.method ?: "GET",
        )
        return if (blocked) blockedResponse() else null
    }

    /**
     * Service Worker callbacks are global and do not identify their owning WebView/tab.
     * Use HTTPS Referer only when provided; otherwise fail open.
     */
    @JvmStatic
    fun interceptServiceWorker(request: WebResourceRequest): WebResourceResponse? {
        val referer = header(request, "Referer")?.takeIf(::isHttps) ?: return null
        return intercept(request, referer)
    }

    private fun blockedResponse() = WebResourceResponse(
        "text/plain",
        "UTF-8",
        204,
        "No Content",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )
}
