package com.redmola.calchider.security

import android.os.SystemClock

/**
 * In-memory unlock state. When the app goes to the background it locks immediately, or
 * after [autoLockTimeoutMs] (0 = immediately), except while an external picker or a
 * permission dialog is open.
 */
object VaultSession {
    const val SLOT_MAIN = "main"
    const val SLOT_DECOY = "decoy"

    private val timer = AutoLockTimer()

    /** Which vault is open right now: the real one or the empty decoy vault. */
    @Volatile
    var vaultSlot: String = SLOT_MAIN
        private set

    @Volatile
    private var externalFlowDepth = 0

    var autoLockTimeoutMs: Long
        get() = timer.timeoutMs
        set(value) {
            timer.timeoutMs = value.coerceAtLeast(0L)
        }

    val isUnlocked: Boolean
        get() {
            val open = timer.isUnlocked(SystemClock.elapsedRealtime())
            if (!open) vaultSlot = SLOT_MAIN
            return open
        }

    fun unlock(slot: String = SLOT_MAIN) {
        vaultSlot = if (slot == SLOT_DECOY) SLOT_DECOY else SLOT_MAIN
        timer.unlock()
        externalFlowDepth = 0
    }

    fun lock() {
        timer.lock()
        vaultSlot = SLOT_MAIN
        externalFlowDepth = 0
    }

    fun enterExternalFlow() {
        externalFlowDepth++
    }

    fun exitExternalFlow() {
        externalFlowDepth = 0
    }

    fun onForeground() {
        val now = SystemClock.elapsedRealtime()
        timer.onForeground(now)
        if (!timer.isUnlocked(now)) vaultSlot = SLOT_MAIN
    }

    fun onAllActivitiesStopped() {
        if (externalFlowDepth != 0) return
        val now = SystemClock.elapsedRealtime()
        timer.onBackground(now)
        if (!timer.isUnlocked(now)) vaultSlot = SLOT_MAIN
    }
}
