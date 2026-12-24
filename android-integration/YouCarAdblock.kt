package com.otonoj1301.ytcar.adblock

import androidx.annotation.Keep
import java.util.concurrent.locks.ReentrantReadWriteLock

/**
 * Thin Kotlin owner for the native Brave adblock-rust engine.
 *
 * A read/write lifecycle lock lets request checks continue while Rust compiles a replacement
 * filter engine. close() takes the exclusive lock so the native handle cannot be freed while
 * any JNI call is in flight.
 */
@Keep
class YouCarAdblock(initialFilterLists: String) : AutoCloseable {
    companion object {
        init {
            System.loadLibrary("youcar_adblock")
        }
    }

    private val lifecycleLock = ReentrantReadWriteLock()
    private var handle: Long = nativeCreateEngine(initialFilterLists)

    val isReady: Boolean
        get() {
            val lock = lifecycleLock.readLock()
            lock.lock()
            return try {
                handle != 0L
            } finally {
                lock.unlock()
            }
        }

    /**
     * Returns true when the loaded filter rules say this request must be blocked.
     * WebResourceRequest does not expose the browser's true resource type, so callers map it
     * conservatively and pass the current top-level page as sourceUrl when known.
     */
    fun shouldBlock(
        url: String,
        sourceUrl: String,
        requestType: String = "other",
        method: String = "GET",
    ): Boolean {
        val lock = lifecycleLock.readLock()
        lock.lock()
        return try {
            val current = handle
            current != 0L && nativeShouldBlock(current, url, sourceUrl, requestType, method)
        } finally {
            lock.unlock()
        }
    }

    /**
     * Compiles a complete replacement ruleset in Rust before swapping it into the live engine.
     * Concurrent request checks can keep using the previous engine during compilation.
     */
    fun replaceFilterLists(filterLists: String): Boolean {
        val lock = lifecycleLock.readLock()
        lock.lock()
        return try {
            val current = handle
            current != 0L && nativeReplaceFilterLists(current, filterLists)
        } finally {
            lock.unlock()
        }
    }

    override fun close() {
        val lock = lifecycleLock.writeLock()
        lock.lock()
        try {
            val current = handle
            if (current != 0L) {
                handle = 0L
                nativeDestroyEngine(current)
            }
        } finally {
            lock.unlock()
        }
    }

    @Keep
    private external fun nativeCreateEngine(filterListText: String): Long

    @Keep
    private external fun nativeReplaceFilterLists(handle: Long, filterListText: String): Boolean

    @Keep
    private external fun nativeShouldBlock(
        handle: Long,
        url: String,
        sourceUrl: String,
        requestType: String,
        method: String,
    ): Boolean

    @Keep
    private external fun nativeDestroyEngine(handle: Long)
}
