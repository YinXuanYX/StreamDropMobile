package dev.streamdroplet.engine

import java.util.concurrent.locks.ReentrantReadWriteLock

/** Analyses and downloads hold the read side. An update or rollback takes the write side once they finish. */
internal class EngineLock {
    @PublishedApi internal val lock = ReentrantReadWriteLock(true)

    inline fun <T> read(action: () -> T): T {
        lock.readLock().lock()
        try {
            return action()
        } finally {
            lock.readLock().unlock()
        }
    }

    /** Runs [onWait] first when a reader holds the lock. New readers queue behind the waiting writer. */
    inline fun <T> write(onWait: () -> Unit = {}, action: () -> T): T {
        val write = lock.writeLock()
        if (!write.tryLock()) {
            onWait()
            write.lock()
        }
        try {
            return action()
        } finally {
            write.unlock()
        }
    }
}
