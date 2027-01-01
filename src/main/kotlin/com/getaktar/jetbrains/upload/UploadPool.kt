package com.getaktar.jetbrains.upload

import java.util.concurrent.Executor

/** A file as [UploadPool] sees it. */
class PoolItem(
    val name: String,
    /** How much memory it takes while it goes up, about. */
    val bytes: Long,
)

/**
 * Uploads several files at once: at most [MAX_AT_ONCE], and only as many as
 * fit in [MAX_BYTES] together, since each is held in memory whole (one that
 * is bigger than that goes up alone). They start in order. Two files with the
 * same name are never on their way at the same time: the second one has to
 * see the first in the bucket, or in the app, to get a name of its own.
 */
object UploadPool {
    const val MAX_AT_ONCE = 3
    const val MAX_BYTES = 64L * 1024 * 1024

    /** How often a wait looks whether it was canceled. */
    private const val CANCEL_CHECK_MS = 100L

    /**
     * Calls `work` with each item's index on `executor`, and returns when all
     * of them are done. Once `isCanceled`, nothing more starts; the ones on
     * their way are waited for.
     */
    fun run(items: List<PoolItem>, executor: Executor, isCanceled: () -> Boolean, work: (Int) -> Unit) {
        val lock = Object()
        val waiting = items.indices.toMutableList()
        val running = HashSet<Int>()
        var failure: Throwable? = null

        fun canStart(index: Int): Boolean {
            if (running.isEmpty()) return true
            if (running.size >= MAX_AT_ONCE) return false
            return running.sumOf { items[it].bytes } + items[index].bytes <= MAX_BYTES &&
                running.none { items[it].name.equals(items[index].name, ignoreCase = true) }
        }

        synchronized(lock) {
            while (true) {
                val stopped = failure != null || isCanceled()
                // Only the first in line: a small file doesn't keep passing a big one.
                while (!stopped && waiting.isNotEmpty() && canStart(waiting.first())) {
                    val index = waiting.removeAt(0)
                    running.add(index)
                    try {
                        executor.execute {
                            try {
                                work(index)
                            } catch (error: Throwable) {
                                synchronized(lock) { if (failure == null) failure = error }
                            } finally {
                                synchronized(lock) {
                                    running.remove(index)
                                    lock.notifyAll()
                                }
                            }
                        }
                    } catch (error: Exception) {
                        running.remove(index)
                        failure = error
                        break
                    }
                }
                if (running.isEmpty() && (waiting.isEmpty() || failure != null || isCanceled())) break
                lock.wait(CANCEL_CHECK_MS)
            }
        }
        failure?.let { throw it }
    }
}
