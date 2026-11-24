package com.apptorai.push.internal

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs blocks one at a time, in order, on one daemon thread. A block that
 * throws is logged and never takes the app down. Counts what it was given
 * and what it finished, so tests can wait until nothing is left.
 */
internal class SerialExecutor(name: String) {
    private val posted = AtomicLong()
    private val finished = AtomicLong()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }

    fun execute(block: () -> Unit) {
        posted.incrementAndGet()
        try {
            executor.execute {
                try {
                    block()
                } catch (e: Exception) {
                    ApptorLog.error("push SDK task failed", e)
                } finally {
                    finished.incrementAndGet()
                }
            }
        } catch (e: RejectedExecutionException) {
            finished.incrementAndGet() // shut down
        }
    }

    /** True when every block given so far has finished. */
    val settled: Boolean get() = posted.get() == finished.get()

    /** Waits until every block given before this call has run. */
    fun drain() {
        val latch = CountDownLatch(1)
        try {
            executor.execute { latch.countDown() }
        } catch (e: RejectedExecutionException) {
            return
        }
        latch.await(30, TimeUnit.SECONDS)
    }

    fun shutdown() = executor.shutdownNow()
}
