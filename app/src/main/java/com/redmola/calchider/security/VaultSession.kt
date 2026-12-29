package com.redmola.calchider.security

/**
 * In-memory unlock state. The state is locked when the app goes to the background,
 * except while the photo picker or a permission dialog is open.
 */
object VaultSession {
    const val SLOT_MAIN = "main"
    const val SLOT_DECOY = "decoy"

    @Volatile
    var isUnlocked: Boolean = false
        private set

    /** Which vault is open right now: the real one or the empty decoy vault. */
    @Volatile
    var vaultSlot: String = SLOT_MAIN
        private set

    @Volatile
    private var externalFlowDepth = 0

    fun unlock(slot: String = SLOT_MAIN) {
        vaultSlot = if (slot == SLOT_DECOY) SLOT_DECOY else SLOT_MAIN
        isUnlocked = true
        externalFlowDepth = 0
    }

    fun lock() {
        isUnlocked = false
        vaultSlot = SLOT_MAIN
        externalFlowDepth = 0
    }

    fun enterExternalFlow() {
        externalFlowDepth++
    }

    fun exitExternalFlow() {
        externalFlowDepth = 0
    }

    fun onAllActivitiesStopped() {
        if (externalFlowDepth == 0) {
            isUnlocked = false
            vaultSlot = SLOT_MAIN
        }
    }
}
