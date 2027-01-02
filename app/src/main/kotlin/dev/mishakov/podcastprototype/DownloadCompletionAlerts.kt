// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** Ordinary, dismissible completion notice; independent of the transient download FGS notice. */
internal object DownloadCompletionAlerts {
    const val CHANNEL = "episode-download-completed"
    const val ID = 8312

    fun createChannel(context: Context) {
        // Posting notifications is an optional side effect, never part of the transfer transaction.
        try {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Скачанные выпуски", NotificationManager.IMPORTANCE_DEFAULT)
            )
        } catch (_: RuntimeException) { }
    }

    fun post(context: Context, episode: Podcast.Episode) {
        if (EpisodeAlerts.visible || !EpisodeAlerts.downloadsEnabled(context)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return
            createChannel(context)
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
            val notice = Notification.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Выпуск скачан")
                .setContentText(episode.title)
                .setSubText(episode.show)
                .setStyle(Notification.BigTextStyle().bigText(episode.title + "\nГотов к прослушиванию офлайн."))
                .setContentIntent(EpisodeAlerts.openEpisode(context, episode))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_STATUS)
                .build()
            // Distinct completed episodes can coexist; Android may auto-group them. The
            // same episode's notification replaces only itself, not progress or other episodes.
            manager.notify(episodeKey(episode), ID, notice)
        } catch (_: RuntimeException) {
            // System permission, binder or channel races must not affect a completed download.
        }
    }
}
