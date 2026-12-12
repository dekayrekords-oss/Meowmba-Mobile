package com.meowmba.shared.core

import java.util.concurrent.locks.ReentrantLock

/**
 * Android actual.
 *
 * `ReentrantLock` rather than the `@Synchronized` the original used, for the
 * same reason the JVM actual uses it: identical reentrancy semantics, but
 * reachable from code that is also compiled for iOS.
 */
actual class PlatformLock actual constructor() {
    private val lock = ReentrantLock()

    actual fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
