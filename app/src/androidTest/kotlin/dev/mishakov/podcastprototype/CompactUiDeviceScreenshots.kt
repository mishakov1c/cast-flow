// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CompactUiDeviceScreenshots {
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext
    private fun views(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    private fun click(app: Activity, label: String) {
        val node = views(app.window.decorView).first { it.contentDescription == label }
        assertTrue(node.performClick())
    }

    private fun shot(prefix: String, name: String) {
        probe.waitForIdleSync()
        SystemClock.sleep(160)
        val image = requireNotNull(probe.uiAutomation.takeScreenshot())
        try {
            val directory = requireNotNull(context.getExternalFilesDir("castflow-compact-screens"))
            File(directory, "$prefix-$name.png").outputStream().use {
                assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { image.recycle() }
    }

    @Test fun captureProductionViews() {
        val prefix = InstrumentationRegistry.getArguments().getString("compactWidth") ?: return
        require(prefix == "narrow" || prefix == "wide")
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).use {
            assertEquals("1", it.bufferedReader().readText().trim())
        }
        val sources = List(3) { "https://example.invalid/compact-$it.xml" }
        Library(context).use { db ->
            assertTrue("Screenshot lab must start without a user library", db.load().shows.isEmpty())
            sources.forEachIndexed { i, source ->
                val title = "Подкаст $i — длинное название из нескольких слов"
                db.save(Podcast(source, title, List(6) { n ->
                    Podcast.Episode(source, title, "Выпуск $n — проверяем длинные названия на экране",
                        "https://example.invalid/compact-$i-$n.mp3", 2543, 1_768_000_000_000L + 86400000L * n)
                }, "", "Описание подкаста для проверки компактной шапки."), false)
            }
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val deadline = SystemClock.elapsedRealtime() + 15_000
                var ready = false
                while (!ready && SystemClock.elapsedRealtime() < deadline) {
                    scenario.onActivity { ready = it.ready }
                    if (!ready) SystemClock.sleep(50)
                }
                assertTrue(ready)
                shot(prefix, "subscriptions")
                scenario.onActivity { click(it, "Сетка") }
                shot(prefix, "grid")
                scenario.onActivity { click(it, it.library.shows.getValue(sources.last()).title) }
                shot(prefix, "podcast")
                scenario.onActivity { click(it, "Лента") }
                shot(prefix, "feed")
                scenario.onActivity { click(it, "Загрузки") }
                shot(prefix, "downloads")
                scenario.onActivity { click(it, "Настройки") }
                shot(prefix, "settings")
                scenario.onActivity { it.goBack(); click(it, "Подписки"); click(it, "Добавить подкаст") }
                scenario.onActivity { assertTrue(it.adding) }
                shot(prefix, "rss-sheet")
                scenario.onActivity { it.goBack() }
            }
        } finally {
            Library(context).use { db -> sources.forEach(db::remove) }
        }
    }
}
