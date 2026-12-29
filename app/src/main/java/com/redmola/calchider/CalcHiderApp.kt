package com.redmola.calchider

import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Bundle
import com.redmola.calchider.data.AppPreferences
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.vault.ImportService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CalcHiderApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        createImportChannel()
        VaultSession.autoLockTimeoutMs = getSharedPreferences(AppPreferences.FILE, MODE_PRIVATE)
            .getLong(AppPreferences.KEY_AUTO_LOCK_MS, 0L)
        appScope.launch {
            val repository = VaultRepository.get(this@CalcHiderApp)
            repository.cleanupTemps()
            repository.purgeExpiredTrash(VaultSession.SLOT_MAIN)
            repository.purgeExpiredTrash(VaultSession.SLOT_DECOY)
        }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private var startedActivities = 0

            override fun onActivityStarted(activity: Activity) {
                startedActivities++
                VaultSession.onForeground()
            }

            override fun onActivityStopped(activity: Activity) {
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) VaultSession.onAllActivitiesStopped()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    private fun createImportChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            ImportService.CHANNEL_ID,
            getString(R.string.import_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }
}
