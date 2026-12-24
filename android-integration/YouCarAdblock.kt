package com.otonoj1301.ytcar.adblock

/**
 * Thin Kotlin owner for the native Brave adblock-rust engine.
 *
 * Copy this file into the Android app source tree after restoring the original Gradle project.
 * Calls are synchronized so close()/replaceFilterLists() cannot race with request evaluation.
 */
class YouCarAdblock(initialFilterLists: String) : AutoCloseable {
    companion object {
        init {
            System.loadLibrary("youcar_adblock")
        }
    }

    private var handle: Long = nativeCreateEngine(initialFilterLists)

    val isReady: Boolean
        @Synchronized get() = handle != 0L

    /**
     * Returns true when the loaded filter rules say this request must be blocked.
     *
     * Pass the top-level page URL as sourceUrl when available. WebResourceRequest does not
     * expose the browser's true resource type, so requestType must be inferred conservatively.
     */
    @Synchronized
    fun shouldBlock(
        url: String,
        sourceUrl: String,
        requestType: String = "other",
        method: String = "GET",
    ): Boolean {
        val current = handle
        if (current == 0L) return false
        return nativeShouldBlock(current, url, sourceUrl, requestType, method)
    }

    /**
     * Compiles a complete replacement ruleset off-lock, then swaps it into the live engine.
     * Pass all current list contents joined with newline separators.
     */
    @Synchronized
    fun replaceFilterLists(filterLists: String): Boolean {
        val current = handle
        if (current == 0L) return false
        return nativeReplaceFilterLists(current, filterLists)
    }

    @Synchronized
    override fun close() {
        val current = handle
        if (current != 0L) {
            handle = 0L
            nativeDestroyEngine(current)
        }
    }

    private external fun nativeCreateEngine(filterListText: String): Long
    private external fun nativeReplaceFilterLists(handle: Long, filterListText: String): Boolean
    private external fun nativeShouldBlock(
        handle: Long,
        url: String,
        sourceUrl: String,
        requestType: String,
        method: String,
    ): Boolean
    private external fun nativeDestroyEngine(handle: Long)
}
