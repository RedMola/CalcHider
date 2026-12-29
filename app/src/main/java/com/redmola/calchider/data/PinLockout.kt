package com.redmola.calchider.data

/**
 * Delay applied after repeated wrong PIN attempts. Pure logic, unit tested.
 * The first [FREE_ATTEMPTS] failures are free; after that each extra failure adds
 * [BASE_DELAY_MS] up to [MAX_DELAY_MS].
 */
object PinLockout {
    const val FREE_ATTEMPTS = 5
    const val BASE_DELAY_MS = 30_000L
    const val MAX_DELAY_MS = 300_000L

    fun delayMillis(failedAttempts: Int): Long {
        if (failedAttempts < FREE_ATTEMPTS) return 0L
        val steps = failedAttempts - FREE_ATTEMPTS + 1
        return (BASE_DELAY_MS * steps).coerceAtMost(MAX_DELAY_MS)
    }

    fun remainingMillis(failedAttempts: Int, lastFailureElapsedMs: Long, nowElapsedMs: Long): Long {
        val delay = delayMillis(failedAttempts)
        if (delay <= 0L) return 0L
        val elapsed = (nowElapsedMs - lastFailureElapsedMs).coerceAtLeast(0L)
        return (delay - elapsed).coerceAtLeast(0L)
    }
}
