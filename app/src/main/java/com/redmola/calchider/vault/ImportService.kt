package com.redmola.calchider.vault

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RecoverableSecurityException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.redmola.calchider.R
import com.redmola.calchider.data.ImportCoordinator
import com.redmola.calchider.data.VaultRepository
import com.redmola.calchider.security.VaultSession
import com.redmola.calchider.util.ImportErrorFormatter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Foreground service that imports picked files into the vault, so the import keeps going
 * with a progress notification when the user leaves the vault screen.
 */
class ImportService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            stopSelf()
            return START_NOT_STICKY
        }
        val uris = IntentCompat.getParcelableArrayListExtra(intent, EXTRA_URIS, Uri::class.java).orEmpty()
        val folderId = intent.getStringExtra(EXTRA_FOLDER_ID)
        val slot = intent.getStringExtra(EXTRA_SLOT) ?: VaultSession.SLOT_MAIN
        val skipped = intent.getIntExtra(EXTRA_SKIPPED, 0)
        val deleteOriginals = intent.getBooleanExtra(EXTRA_DELETE_ORIGINALS, true)
        if (uris.isEmpty()) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForeground(NOTIFICATION_ID, buildProgressNotification(1, uris.size, 0, 0))
        } catch (e: Exception) {
            // If the system refuses the foreground start, still finish the import below.
        }
        scope.launch {
            try {
                runImport(uris, folderId, slot, skipped, deleteOriginals)
            } catch (t: Throwable) {
                val failure = ImportCoordinator.Completion(
                    imported = 0,
                    failed = uris.size,
                    failedDetails = listOf(getString(R.string.import_error_unknown)),
                    deletedOriginals = 0,
                    pendingDeleteUris = emptyList(),
                    skipped = skipped
                )
                ImportCoordinator.finish(failure)
                notifyFinished(failure)
            } finally {
                // Keep the finished notification visible after the service stops.
                ServiceCompat.stopForeground(this@ImportService, ServiceCompat.STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun runImport(uris: List<Uri>, folderId: String?, slot: String, skipped: Int, deleteOriginals: Boolean) {
        val repository = VaultRepository.get(this)
        val total = uris.size
        var success = 0
        var failed = 0
        val failedDetails = ArrayList<String>()
        val importedUris = ArrayList<Uri>()
        var lastNotify = 0L
        ImportCoordinator.publishProgress(ImportCoordinator.Progress(1, total, 0, 0))
        for ((index, uri) in uris.withIndex()) {
            val position = index + 1
            val result = repository.importUri(uri, folderId, slot) { copied, totalBytes ->
                ImportCoordinator.publishProgress(ImportCoordinator.Progress(position, total, copied, totalBytes))
                val now = SystemClock.elapsedRealtime()
                if (now - lastNotify >= NOTIFY_INTERVAL_MS || (totalBytes > 0 && copied >= totalBytes)) {
                    lastNotify = now
                    notifyProgress(position, total, copied, totalBytes)
                }
            }
            if (result.isSuccess) {
                success++
                importedUris.add(uri)
            } else {
                failed++
                failedDetails.add(ImportErrorFormatter.describe(this, contentResolver, uri, result.exceptionOrNull()))
            }
        }

        // Delete originals: SAF documents and pre-Android 11 MediaStore items can be deleted
        // directly. Android 11+ MediaStore deletes need the system confirmation dialog, so
        // those URIs are handed back to the vault screen (or the notification tap).
        var deleted = 0
        val pending = ArrayList<Uri>()
        if (deleteOriginals) {
            val safUris = importedUris.filter { runCatching { DocumentsContract.isDocumentUri(this, it) }.getOrDefault(false) }
            for (uri in safUris) {
                val ok = runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }.getOrDefault(false)
                if (ok) deleted++
            }
            val mediaUris = importedUris.filterNot { it in safUris }
            if (mediaUris.isNotEmpty()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    pending.addAll(mediaUris)
                } else {
                    for (uri in mediaUris) {
                        try {
                            val rows = contentResolver.delete(uri, null, null)
                            if (rows > 0) deleted++
                        } catch (e: RecoverableSecurityException) {
                            pending.add(uri)
                        } catch (e: Exception) {
                            // Not allowed to delete this file: the original stays in the gallery.
                        }
                    }
                }
            }
        }
        val completion = ImportCoordinator.Completion(success, failed, failedDetails, deleted, pending, skipped)
        ImportCoordinator.finish(completion)
        notifyFinished(completion)
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.import_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun contentIntent(): PendingIntent {
        val intent = Intent(this, VaultActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildProgressNotification(position: Int, total: Int, copied: Long, totalBytes: Long): Notification {
        val percent = if (totalBytes > 0) {
            ((copied * 100) / totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val value = if (totalBytes > 0) "$percent%" else Formatter.formatShortFileSize(this, copied)
        val text = getString(R.string.import_notification_progress, position, total, value)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.import_notification_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setProgress(100, percent, totalBytes <= 0)
            .build()
    }

    private fun notifyProgress(position: Int, total: Int, copied: Long, totalBytes: Long) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(NOTIFICATION_ID, buildProgressNotification(position, total, copied, totalBytes)) }
    }

    private fun notifyFinished(completion: ImportCoordinator.Completion) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val needsDelete = completion.pendingDeleteUris.isNotEmpty()
        val title = when {
            needsDelete -> getString(R.string.import_notification_delete_title)
            completion.imported > 0 -> resources.getQuantityString(
                R.plurals.import_notification_done,
                completion.imported,
                completion.imported
            )
            else -> getString(R.string.import_notification_failed_title)
        }
        val text = when {
            needsDelete -> getString(R.string.import_notification_delete_text)
            completion.failed > 0 -> getString(
                R.string.import_notification_done_failed,
                completion.imported,
                completion.failed
            )
            else -> null
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text ?: title))
            .setAutoCancel(true)
            .setOnlyAlertOnce(false)
            .setContentIntent(contentIntent())
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    companion object {
        private const val ACTION_START = "com.redmola.calchider.action.START_IMPORT"
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_FOLDER_ID = "folder_id"
        private const val EXTRA_SLOT = "slot"
        private const val EXTRA_SKIPPED = "skipped"
        private const val EXTRA_DELETE_ORIGINALS = "delete_originals"
        const val CHANNEL_ID = "import_progress"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFY_INTERVAL_MS = 300L

        fun start(
            context: Context,
            uris: ArrayList<Uri>,
            folderId: String?,
            slot: String,
            skipped: Int,
            deleteOriginals: Boolean = true
        ) {
            val intent = Intent(context, ImportService::class.java)
                .setAction(ACTION_START)
                .putParcelableArrayListExtra(EXTRA_URIS, uris)
                .putExtra(EXTRA_FOLDER_ID, folderId)
                .putExtra(EXTRA_SLOT, slot)
                .putExtra(EXTRA_SKIPPED, skipped)
                .putExtra(EXTRA_DELETE_ORIGINALS, deleteOriginals)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
