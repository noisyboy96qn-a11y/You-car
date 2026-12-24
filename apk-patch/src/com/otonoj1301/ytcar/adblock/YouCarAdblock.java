package com.otonoj1301.ytcar.adblock;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/** Owns the native Brave adblock-rust engine handle. */
public final class YouCarAdblock implements AutoCloseable {
    static {
        System.loadLibrary("youcar_adblock");
    }

    private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();
    private long handle;

    public YouCarAdblock(String initialFilterLists) {
        handle = nativeCreateEngine(initialFilterLists == null ? "" : initialFilterLists);
    }

    public boolean isReady() {
        Lock lock = lifecycleLock.readLock();
        lock.lock();
        try {
            return handle != 0L;
        } finally {
            lock.unlock();
        }
    }

    public boolean shouldBlock(String url, String sourceUrl, String requestType, String method) {
        Lock lock = lifecycleLock.readLock();
        lock.lock();
        try {
            long current = handle;
            return current != 0L && nativeShouldBlock(
                    current,
                    url == null ? "" : url,
                    sourceUrl == null ? "" : sourceUrl,
                    requestType == null ? "other" : requestType,
                    method == null ? "GET" : method
            );
        } finally {
            lock.unlock();
        }
    }

    public boolean replaceFilterLists(String filterLists) {
        Lock lock = lifecycleLock.readLock();
        lock.lock();
        try {
            long current = handle;
            return current != 0L && nativeReplaceFilterLists(
                    current,
                    filterLists == null ? "" : filterLists
            );
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        Lock lock = lifecycleLock.writeLock();
        lock.lock();
        try {
            long current = handle;
            if (current != 0L) {
                handle = 0L;
                nativeDestroyEngine(current);
            }
        } finally {
            lock.unlock();
        }
    }

    private native long nativeCreateEngine(String filterListText);
    private native boolean nativeReplaceFilterLists(long handle, String filterListText);
    private native boolean nativeShouldBlock(
            long handle, String url, String sourceUrl, String requestType, String method);
    private native void nativeDestroyEngine(long handle);
}
