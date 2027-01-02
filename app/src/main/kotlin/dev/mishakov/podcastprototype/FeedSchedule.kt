// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Toast
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.TimeUnit

internal data class FeedSchedule(val hours: Int = 0, val unmetered: Boolean = true) {
    init { require(hours in intervals) }

    companion object {
        const val ID = 8321
        val intervals = listOf(0, 1, 3, 6, 12, 24)
        fun prefs(context: Context) = context.getSharedPreferences("feed-refresh", Context.MODE_PRIVATE)

        fun read(context: Context): FeedSchedule {
            val prefs = prefs(context)
            return FeedSchedule(prefs.getInt("hours", 0).takeIf { it in intervals } ?: 0,
                prefs.getBoolean("unmetered", true))
        }
    }

    fun description(): String = when (hours) {
        0 -> "Выключено"
        1 -> "Каждый час"
        3 -> "Каждые 3 часа"
        24 -> "Раз в сутки"
        else -> "Каждые $hours часов"
    }

    fun applyTo(context: Context): Boolean {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        return try {
            if (hours == 0) {
                // Invalidate the opt-in first, including work already dispatched by Android.
                prefs(context).edit().putInt("hours", 0).putBoolean("unmetered", unmetered).apply()
                scheduler.cancel(ID)
            } else {
                val job = JobInfo.Builder(ID, ComponentName(context, FeedRefreshService::class.java))
                    .setPeriodic(TimeUnit.HOURS.toMillis(hours.toLong()))
                    .setRequiredNetworkType(if (unmetered) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                    .setRequiresBatteryNotLow(true)
                    .setPersisted(true)
                    .build()
                if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) return false
                prefs(context).edit().putInt("hours", hours).putBoolean("unmetered", unmetered).apply()
            }
            true
        } catch (_: RuntimeException) {
            false
        }
    }
}

internal fun MainActivity.feedScheduleDialog(design: Design, updated: () -> Unit) {
    val current = FeedSchedule.read(this)
    val content = design.box(false)
    design.pad(content, 20, 8)
    design.line(content, design.label("Обновлять подписки в фоне при достаточном заряде. Время запуска выбирает Android. Аудио не скачивается.", 14, design.muted))
    val choices = design.line(content, RadioGroup(this))
    val network = CheckBox(this).apply {
        text = "Только в безлимитной сети"
        isChecked = current.unmetered
        isEnabled = current.hours != 0
        minimumHeight = design.dp(48)
    }
    val options = FeedSchedule.intervals.associateWith { hours ->
        RadioButton(this).apply {
            id = View.generateViewId()
            text = FeedSchedule(hours).description()
            minimumHeight = design.dp(48)
            choices.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }
    choices.check(options.getValue(current.hours).id)
    choices.setOnCheckedChangeListener { _, id -> network.isEnabled = id != options.getValue(0).id }
    design.line(content, network)
    design.line(content, design.label("Если снять ограничение, возможен расход мобильного трафика.", 13, design.muted))
    val prefs = FeedSchedule.prefs(this)
    val last = prefs.getLong("last", 0L)
    if (last > 0L) {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(last))
        val count = prefs.getInt("updated", 0)
        val total = prefs.getInt("total", 0)
        design.gap(content, 10)
        val unchanged = prefs.getInt("unchanged", -1)
        val failed = prefs.getInt("failed", -1)
        val detail = if (unchanged >= 0 && failed >= 0)
            "\nБез изменений: $unchanged · Ошибок: $failed" else ""
        design.line(content, design.label("Последняя проверка · $time\nОбновлено $count из $total$detail", 14, design.muted))
    }
    val dialog = AlertDialog.Builder(this)
        .setTitle("Автообновление RSS")
        .setView(ScrollView(this).apply { addView(content) })
        .setPositiveButton("Сохранить", null).setNegativeButton("Отмена", null).show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val choice = FeedSchedule(options.entries.first { it.value.isChecked }.key, network.isChecked)
        if (choice.applyTo(this)) {
            dialog.dismiss()
            updated()
            if (choice.hours > 0 && EpisodeAlerts.newEnabled(this)) EpisodeAlerts.requestOnce(this)
        } else Toast.makeText(this, "Не удалось изменить расписание. Повторите позже.", Toast.LENGTH_LONG).show()
    }
}
