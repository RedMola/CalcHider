package com.redmola.calchider.security

/**
 * In-memory unlock state. The state is locked when the app goes to the background,
 * except while the photo picker or a permission dialog is open.
 */
object VaultSession {
    @Volatile
    var isUnlocked: Boolean = false
        private set

    @Volatile
    private var externalFlowDepth = 0

    fun unlock() {
        isUnlocked = true
        externalFlowDepth = 0
    }

    fun lock() {
        isUnlocked = false
        externalFlowDepth = 0
    }

    fun enterExternalFlow() {
        externalFlowDepth++
    }

    fun exitExternalFlow() {
        externalFlowDepth = 0
    }

    fun onAllActivitiesStopped() {
        if (externalFlowDepth == 0) isUnlocked = false
    }
}
