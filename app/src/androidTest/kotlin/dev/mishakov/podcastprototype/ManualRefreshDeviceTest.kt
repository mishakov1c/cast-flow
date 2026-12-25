// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Shared with the exact historical APK via CI's same-signer disposable fixture. */
internal class ManualRefreshHarness {
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext
    private val sources = listOf("https://a.example.invalid/fast1", "https://a.example.invalid/fast2",
        "https://a.example.invalid/fast3", "https://b.example.invalid/large",
        "https://c.example.invalid/fast4", "https://d.example.invalid/fail", "https://b.example.invalid/slow")
    private val titles = listOf("Новости технологий", "Городские истории", "Разговоры о кино",
        "Большой архив", "Музыкальный обзор", "Недоступная лента", "Медленный канал")
    private fun track(i: Int, episode: Int) = "https://audio.example.invalid/$i-$episode.mp3"
    private fun episode(i: Int) = Podcast.Episode(sources[i], titles[i], "Старый выпуск", track(i,0), 60, 1)
    private fun xml(i: Int): ByteArray {
        val rows = (0 until if (i == 3) 200 else 2).joinToString("") { j ->
            "<item><title>Выпуск ${j+1}</title><description>" + "Текст описания. ".repeat(if (i == 3) 60 else 3) +
                "</description><enclosure url='${track(i,j)}' type='audio/mpeg'/></item>"
        }
        return "<rss version='2.0'><channel><title>${titles[i]}</title>$rows</channel></rss>".toByteArray()
    }
    private val calls = AtomicInteger()
    private val notModified = AtomicInteger()
    private val bytes = AtomicLong()
    private val simultaneous = AtomicInteger()
    private val peak = AtomicInteger()
    private val hosts = ConcurrentHashMap<String,AtomicInteger>()
    private val peakHost = AtomicInteger()
    @Volatile private var longWait = false
    private val transport = Transport { url ->
        val i = sources.indexOf(url.toString())
        check(i >= 0) { "Unexpected fixture address" }
        object : HttpURLConnection(url) {
            private val entered = java.util.concurrent.atomic.AtomicBoolean()
            private var status = 0
            private val content = xml(i)
            override fun getResponseCode(): Int {
                if (entered.compareAndSet(false, true)) {
                    calls.incrementAndGet()
                    peak.accumulateAndGet(simultaneous.incrementAndGet(), { a, b -> maxOf(a,b) })
                    peakHost.accumulateAndGet(hosts.computeIfAbsent(url.host) { AtomicInteger() }.incrementAndGet(), { a, b -> maxOf(a,b) })
                    val conditional = if (i == 4) getRequestProperty("If-Modified-Since") == "Fri, 25 Dec 2026 00:00:00 GMT"
                        else getRequestProperty("If-None-Match") == "\"rss-$i\""
                    status = if (i == 5) 503 else if (conditional) 304 else 200
                    if (status == 304) notModified.incrementAndGet()
                    Thread.sleep(if (longWait) 3000 else if (i == 6) 3000 else if (i == 3) 700 else 420)
                }
                return status
            }
            override fun getHeaderField(name: String?) = when (name) {
                "ETag" -> if (i == 4) null else "\"rss-$i\""
                "Last-Modified" -> "Fri, 25 Dec 2026 00:00:00 GMT"
                else -> null
            }
            override fun getContentType() = "application/rss+xml"
            override fun getContentLengthLong() = if (status == 304) 0L else content.size.toLong()
            override fun getInputStream(): ByteArrayInputStream {
                check(status == 200)
                bytes.addAndGet(content.size.toLong())
                return ByteArrayInputStream(content)
            }
            override fun connect() = Unit
            override fun usingProxy() = false
            override fun disconnect() {
                if (entered.compareAndSet(true, false)) {
                    simultaneous.decrementAndGet()
                    hosts.getValue(url.host).decrementAndGet()
                }
            }
        }
    }
    private fun views(v: View): Sequence<View> = sequence {
        if (v.visibility != View.VISIBLE) return@sequence
        yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i)))
    }
    private fun click(app: MainActivity, label: String) {
        val all = views(app.window.decorView).toList()
        val control = all.firstOrNull { it.contentDescription == label }
            ?: error("Missing visible action $label; controls=" + all.mapNotNull { it.contentDescription })
        assertTrue(control.performClick())
    }
    private fun clickRefresh(app: MainActivity) {
        assertTrue(app.timeline)
        val all = views(app.window.decorView).toList()
        val control = all.firstOrNull { it.contentDescription == "Обновить все подписки" }
            // Exact stable relabels the same refresh control after the first run.
            ?: all.firstOrNull { it.contentDescription == "Обновить выпуски" }
            ?: error("Missing visible refresh control: " + all.mapNotNull { it.contentDescription })
        assertTrue(control.performClick())
    }
    private fun has(app: MainActivity, text: String) = views(app.window.decorView).filterIsInstance<TextView>()
        .any { it.text.toString().contains(text) }
    private fun waitFor(scenario: ActivityScenario<MainActivity>, message: String, predicate: (MainActivity) -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < deadline) {
            var ready = false
            scenario.onActivity { ready = predicate(it) }
            if (ready) return
            SystemClock.sleep(30)
        }
        fail(message)
    }
    private fun output() = requireNotNull(context.getExternalFilesDir("ac020-refresh"))
    private fun shot(name: String) {
        probe.waitForIdleSync()
        val bitmap = requireNotNull(probe.uiAutomation.takeScreenshot())
        try { File(output(), "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) } }
        finally { bitmap.recycle() }
    }
    private fun resetMetrics() {
        check(simultaneous.get() == 0)
        calls.set(0); bytes.set(0); peak.set(0); peakHost.set(0); notModified.set(0)
    }
    fun run(candidate: Boolean) {
        lateinit var runtime: PlaybackRuntime
        probe.runOnMainSync { runtime = PlaybackRuntime.get(context) }
        assertTrue(runtime.store.opmlSubscriptions().isEmpty())
        runtime.disk.submit {
            for (i in sources.indices) runtime.store.save(Podcast(sources[i], titles[i], listOf(episode(i))), false)
            runtime.store.position(episode(0), 12345)
            runtime.store.markListened(episode(0), true)
            runtime.store.rememberAlias(sources[0], "https://alias.example.invalid/feed")
        }.get()
        val report = StringBuilder("run,elapsed_ms,requests,rss_body_bytes,not_modified,peak_global,peak_host\n")
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitFor(scenario, "not ready") { it.ready }
                scenario.onActivity {
                    MainActivity::class.java.getDeclaredField("transport").apply {
                        isAccessible = true; set(it, transport)
                    }
                    click(it, "Лента")
                }
                var cold = 0L
                var coldBytes = 0L
                repeat(2) { run ->
                    resetMetrics()
                    val start = SystemClock.elapsedRealtime()
                    scenario.onActivity { clickRefresh(it) }
                    if (candidate && run == 0) {
                        waitFor(scenario, "fast feed did not arrive before slow feed") {
                            it.fetching && it.library.shows.getValue(sources[4]).episodes.size == 2 &&
                                it.library.shows.getValue(sources[6]).episodes.size == 1 && has(it, "Обновление:")
                        }
                        shot("progress-dark")
                    }
                    waitFor(scenario, "manual refresh did not finish") { !it.fetching }
                    val elapsed = SystemClock.elapsedRealtime() - start
                    report.append("${if (run == 0) "cold" else "warm"},$elapsed,${calls.get()},${bytes.get()},${notModified.get()},${peak.get()},${peakHost.get()}\n")
                    assertEquals(7, calls.get())
                    assertTrue(peak.get() <= if (candidate) 4 else 1)
                    assertTrue(peakHost.get() <= if (candidate) 2 else 1)
                    if (candidate) {
                        assertTrue(peak.get() >= 3)
                        assertEquals(if (run == 0) 0 else 6, notModified.get())
                        if (run == 0) { cold = elapsed; coldBytes = bytes.get() }
                        else { assertTrue("warm RSS bytes", bytes.get() < coldBytes); assertTrue(cold > 0) }
                        scenario.onActivity { assertTrue(has(it, "Ошибки: 1")) }
                        shot(if (run == 0) "partial-dark" else "unchanged-dark")
                    } else assertEquals(0, notModified.get())
                    scenario.onActivity {
                        assertEquals(12345, it.library.position(episode(0)))
                        assertTrue(it.library.listenedTo(episode(0)))
                        assertEquals(sources[0], it.library.sourceFor("https://alias.example.invalid/feed"))
                        assertEquals(200, it.library.shows.getValue(sources[3]).episodes.size)
                        assertEquals("Старый выпуск", it.library.shows.getValue(sources[5]).episodes.single().title)
                    }
                }
                if (candidate) {
                    resetMetrics(); longWait = true
                    scenario.onActivity { clickRefresh(it) }
                    waitFor(scenario, "cancel state not shown") { it.fetching && calls.get() > 0 }
                    scenario.onActivity { click(it, "Отменить обновление") }
                    waitFor(scenario, "cancel not shown") { !it.fetching && has(it, "Обновление отменено") }
                    shot("canceled-dark")
                    longWait = false
                    waitFor(scenario, "canceled transports not released") { simultaneous.get() == 0 }
                    resetMetrics()
                    scenario.onActivity { clickRefresh(it) }
                    waitFor(scenario, "retry after cancel failed") { !it.fetching && has(it, "Ошибки: 1") }
                    assertEquals(7, calls.get())
                    assertEquals(6, notModified.get())
                }
            }
        } finally {
            File(output(), "metrics.csv").writeText(report.toString())
            runtime.disk.submit { sources.forEach(runtime.store::remove) }.get()
        }
    }
}

@RunWith(AndroidJUnit4::class)
class ManualRefreshDeviceTest {
    @Test fun actualFeedRefreshParallelConditionalCancelAndRetry() = ManualRefreshHarness().run(true)
}

/** This test executes against the untouched historical 1.2.0 bytecode. */
@RunWith(AndroidJUnit4::class)
class ManualRefreshBaselineProbe {
    @Test fun actualStableRefreshSequential() = ManualRefreshHarness().run(false)
}
