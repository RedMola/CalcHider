package com.redmola.calchider.security

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLockTimerTest {

    @Test
    fun zeroTimeoutLocksAsSoonAsTheAppLeavesTheForeground() {
        val timer = AutoLockTimer()
        timer.timeoutMs = 0L
        timer.unlock()
        timer.onBackground(1_000L)
        assertFalse(timer.isUnlocked(1_000L))
    }

    @Test
    fun positiveTimeoutKeepsTheVaultOpenUntilTheDeadline() {
        val timer = AutoLockTimer()
        timer.timeoutMs = 60_000L
        timer.unlock()
        timer.onBackground(10_000L)
        assertTrue(timer.isUnlocked(69_999L))
        assertFalse(timer.isUnlocked(70_000L))
        assertFalse(timer.isUnlocked(80_000L))
    }

    @Test
    fun returningToTheForegroundBeforeTheDeadlineCancelsTheTimer() {
        val timer = AutoLockTimer()
        timer.timeoutMs = 60_000L
        timer.unlock()
        timer.onBackground(10_000L)
        timer.onForeground(20_000L)
        assertTrue(timer.isUnlocked(500_000L))
    }

    @Test
    fun returningToTheForegroundAfterTheDeadlineLocksTheVault() {
        val timer = AutoLockTimer()
        timer.timeoutMs = 60_000L
        timer.unlock()
        timer.onBackground(10_000L)
        timer.onForeground(70_000L)
        assertFalse(timer.isUnlocked(70_000L))
    }

    @Test
    fun backgroundWhileLockedDoesNotStartATimer() {
        val timer = AutoLockTimer()
        timer.timeoutMs = 60_000L
        timer.onBackground(10_000L)
        assertFalse(timer.isUnlocked(11_000L))
    }

    @Test
    fun explicitLockClearsTheDeadlineAndUnlockStartsFresh() {
        val timer = AutoLockTimer()
        timer.timeoutMs = 60_000L
        timer.unlock()
        timer.onBackground(10_000L)
        timer.lock()
        assertFalse(timer.isUnlocked(20_000L))
        timer.unlock()
        assertTrue(timer.isUnlocked(999_999L))
    }
}
