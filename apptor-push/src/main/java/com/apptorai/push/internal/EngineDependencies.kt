package com.apptorai.push.internal

/**
 * What the engine takes from outside, replaceable in tests.
 *
 * @property flushExecutor null in the app: flushes run as WorkManager work.
 *   Tests pass one so a flush runs at once on it.
 */
internal class EngineDependencies(
    val clock: () -> Long = System::currentTimeMillis,
    val authTimeoutMillis: Long = 10_000,
    val flushExecutor: SerialExecutor? = null,
)
