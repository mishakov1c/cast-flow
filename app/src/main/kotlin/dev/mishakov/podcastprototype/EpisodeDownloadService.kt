// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

/** Runs only after a visible Activity submits an explicit request. No boot receiver or auto retry. */
class EpisodeDownloadService : Service() {
    companion object {
        private const val CHANNEL = "episode-downloads"
        private const val NOTIFICATION = 8311
        private const val CANCEL = "dev.mishakov.podcastprototype.CANCEL_DOWNLOADS"

        internal fun request(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, EpisodeDownloadService::class.java)) != null
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var downloads: EpisodeDownloads
    private var draining = false
    private var destroyed = false
    private var foreground = false
    private var last = 0
    private var normalShutdown = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        downloads = EpisodeDownloads.get(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Загрузка выпусков", NotificationManager.IMPORTANCE_LOW)
        )
        DownloadCompletionAlerts.createChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        last = startId
        normalShutdown = false
        // Even a just-cancelled button request was started as an FGS, so promote before stopping.
        if (intent?.action != CANCEL || foreground || downloads.pending() > 0) {
            try {
                val status = notification()
                if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, status,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                else startForeground(NOTIFICATION, status)
                foreground = true
            } catch (_: RuntimeException) {
                downloads.cancelAll(interrupted = true)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (intent?.action == CANCEL) downloads.cancelAll(interrupted = false)
        if (downloads.pending() == 0) stopTransfer()
        else drain()
        return START_NOT_STICKY
    }

    private fun drain() {
        if (destroyed || draining) return
        draining = true
        worker.execute {
            while (!Thread.currentThread().isInterrupted) {
                val task = downloads.next() ?: break
                main.post(::refresh)
                // The result is an actual committed transfer, not merely a READY snapshot
                // (an alias or a historical copy can also be READY).
                val completed = downloads.runWithResult(task) { main.post(::refresh) }
                if (completed) main.post {
                    if (!destroyed && downloads.offline(task.episode) != null)
                        DownloadCompletionAlerts.post(this, task.episode)
                }
            }
            main.post {
                draining = false
                if (!destroyed) {
                    if (downloads.pending() == 0) stopTransfer() else drain()
                }
            }
        }
    }

    private fun refresh() {
        val permitted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (foreground && !destroyed && permitted && downloads.pending() > 0) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification())
        }
    }

    private fun stopTransfer() {
        if (foreground) stopForeground(STOP_FOREGROUND_REMOVE)
        foreground = false
        normalShutdown = stopSelfResult(last)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        downloads.cancelAll(interrupted = true)
        last = startId
        stopTransfer()
    }

    override fun onDestroy() {
        destroyed = true
        worker.shutdownNow()
        if (!normalShutdown) downloads.cancelAll(interrupted = true)
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun notification(): Notification {
        val cancel = PendingIntent.getService(this, 0,
            Intent(this, EpisodeDownloadService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val status = downloads.notificationView()
        val known = status != null && status.total > 0
        val percent = if (known && status != null) ((status.bytes * 100L) / status.total).coerceIn(0, 100).toInt() else 0
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Скачивание выпусков")
            .setContentText("В очереди: " + downloads.pending())
            .setContentIntent(open)
            .setProgress(100, percent, !known)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Отменить загрузки", cancel).build())
            .build()
    }
}
