package com.redmola.calchider.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PinLockoutTest {

    @Test
    fun firstFiveFailuresHaveNoDelay() {
        for (attempts in 0..PinLockout.FREE_ATTEMPTS - 1) {
            assertEquals(0L, PinLockout.delayMillis(attempts))
        }
        assertEquals(PinLockout.BASE_DELAY_MS, PinLockout.delayMillis(PinLockout.FREE_ATTEMPTS))
    }

    @Test
    fun delayGrowsAndIsCapped() {
        assertEquals(PinLockout.BASE_DELAY_MS * 2, PinLockout.delayMillis(PinLockout.FREE_ATTEMPTS + 1))
        assertEquals(PinLockout.MAX_DELAY_MS, PinLockout.delayMillis(100))
    }

    @Test
    fun remainingTimeCountsDownAndNeverGoesNegative() {
        val attempts = PinLockout.FREE_ATTEMPTS
        assertEquals(30_000L, PinLockout.remainingMillis(attempts, 1_000L, 1_000L))
        assertEquals(10_000L, PinLockout.remainingMillis(attempts, 1_000L, 21_000L))
        assertEquals(0L, PinLockout.remainingMillis(attempts, 1_000L, 60_000L))
        assertEquals(0L, PinLockout.remainingMillis(1, 1_000L, 2_000L))
    }
}
