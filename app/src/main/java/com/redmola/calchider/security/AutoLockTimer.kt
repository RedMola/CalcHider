package com.redmola.calchider.security

/**
 * Lock state with an optional delay after the app goes to the background.
 * [timeoutMs] == 0 keeps the old behaviour: lock immediately on background.
 * Pure JVM code, unit tested; VaultSession supplies the real clock.
 */
class AutoLockTimer {
    var unlocked: Boolean = false
        private set
    var timeoutMs: Long = 0L
    private var deadlineMs: Long = 0L

    fun unlock() {
        unlocked = true
        deadlineMs = 0L
    }

    fun lock() {
        unlocked = false
        deadlineMs = 0L
    }

    /** App left the foreground. Starts the grace period or locks right away. */
    fun onBackground(nowMs: Long) {
        if (!unlocked) return
        if (timeoutMs <= 0L) {
            lock()
        } else {
            deadlineMs = nowMs + timeoutMs
        }
    }

    /**
     * An activity became visible again. If the grace period already ran out while the app
     * was in the background, lock now; otherwise cancel the pending deadline.
     */
    fun onForeground(nowMs: Long) {
        if (deadlineMs > 0L && nowMs >= deadlineMs) {
            lock()
        } else {
            deadlineMs = 0L
        }
    }

    fun isUnlocked(nowMs: Long): Boolean {
        if (!unlocked) return false
        if (deadlineMs > 0L && nowMs >= deadlineMs) {
            lock()
            return false
        }
        return true
    }
}
