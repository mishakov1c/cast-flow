// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build

/** No RSS URLs in PendingIntents; only a hash resolved against the local library. */
internal object EpisodeAlerts {
    const val CHANNEL = "new-episodes"
    const val ID = 8322
    const val ACTION_OPEN = "dev.mishakov.podcastprototype.OPEN_EPISODE_ALERT"
    const val FEED = "feed"
    private const val PREFS = "episode-alerts"
    private const val DOWNLOADS = "downloads"
    private const val NEW = "new"
    private val keyFormat = Regex("[a-f0-9]{64}")
    @Volatile var visible = false

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun downloadsEnabled(context: Context) = prefs(context).getBoolean(DOWNLOADS, true)
    fun newEnabled(context: Context) = prefs(context).getBoolean(NEW, true)
    fun setDownloadsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(DOWNLOADS, enabled).apply()
        if (!enabled) runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.activeNotifications.filter { it.id == DownloadCompletionAlerts.ID }
                .forEach { manager.cancel(it.tag, it.id) }
        }
    }
    fun setNewEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(NEW, enabled).apply()
        if (!enabled) runCatching { context.getSystemService(NotificationManager::class.java).cancel(ID) }
    }

    fun permitted(context: Context): Boolean =
        (Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED) && context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    fun createChannels(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Новые выпуски", NotificationManager.IMPORTANCE_DEFAULT))
        }
        DownloadCompletionAlerts.createChannel(context)
    }

    fun requestOnce(activity: MainActivity, explicit: Boolean = false) {
        createChannels(activity)
        if (Build.VERSION.SDK_INT < 33 || permitted(activity)) return
        if (activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (!explicit && prefs(activity).getBoolean("permission-asked", false)) return
        prefs(activity).edit().putBoolean("permission-asked", true).apply()
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 8323)
    }

    private fun pending(context: Context, token: String): PendingIntent = PendingIntent.getActivity(
        context, 0, Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN
            data = Uri.Builder().scheme("castflow-notice").authority("episode").appendPath(token).build()
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    fun openEpisode(context: Context, episode: Podcast.Episode) = pending(context, episodeKey(episode))
    fun openFeed(context: Context) = pending(context, FEED)
    fun target(intent: Intent?): String? = intent?.takeIf { it.action == ACTION_OPEN }
        ?.data?.takeIf { it.scheme == "castflow-notice" && it.authority == "episode" }
        ?.lastPathSegment?.takeIf { it == FEED || keyFormat.matches(it) }

    fun postNew(context: Context, episodes: List<Podcast.Episode>) {
        val unique = episodes.distinctBy(::episodeKey).sortedByDescending { it.published }
        if (unique.isEmpty()) return
        runCatching {
            if (!newEnabled(context) || !permitted(context)) return
            createChannels(context)
            val manager = context.getSystemService(NotificationManager::class.java)
            if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) return
            val builder = Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_playback_notification)
                .setAutoCancel(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setCategory(Notification.CATEGORY_SOCIAL)
            if (unique.size == 1) {
                val item = unique.single()
                builder.setContentTitle("Новый выпуск")
                    .setContentText(item.title)
                    .setSubText(item.show)
                    .setStyle(Notification.BigTextStyle().bigText(item.title))
                    .setContentIntent(openEpisode(context, item))
            } else {
                val title = "Новые выпуски · ${unique.size}"
                val style = Notification.InboxStyle().setBigContentTitle(title)
                unique.take(5).forEach { style.addLine(it.show + " · " + it.title) }
                if (unique.size > 5) style.setSummaryText("И ещё ${unique.size - 5}")
                builder.setContentTitle(title).setContentText(unique.first().show + " · " + unique.first().title)
                    .setStyle(style).setContentIntent(openFeed(context))
            }
            manager.notify(ID, builder.build())
        }
    }
}
