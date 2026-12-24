// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Actual native app views, entirely synthetic catalog/RSS fixture; no Apple media or user data. */
@RunWith(AndroidJUnit4::class)
class CatalogDeviceScreenshots {
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext
    private val entries = listOf("Кино и игры", "Радио насекомых", "Научный разговор", "Читаем вместе")
    private val calls = AtomicInteger()
    private val clock = AtomicLong(System.currentTimeMillis())
    @Volatile private var offline = false
    private fun url(index: Int) = "https://example.invalid/catalog-$index.xml"
    private fun apple(index: Int) = "https://podcasts.apple.com/ru/podcast/id${101+index}"
    private fun views(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }
    private fun has(app: Activity, text: String) = views(app.window.decorView).any { (it as? TextView)?.text?.toString() == text || it.contentDescription == text }
    private fun click(app: Activity, text: String) {
        val node = views(app.window.decorView).first { (it as? TextView)?.text?.toString() == text && it.isClickable || it.contentDescription == text }
        assertTrue(node.performClick())
    }
    private fun waitFor(scenario: ActivityScenario<MainActivity>, description: String, check: (MainActivity) -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < end) {
            var ready = false; scenario.onActivity { ready = check(it) }
            if (ready) return
            SystemClock.sleep(80)
        }
        fail(description)
    }
    private fun shot(prefix: String, suffix: String) {
        probe.waitForIdleSync(); SystemClock.sleep(180)
        val image = requireNotNull(probe.uiAutomation.takeScreenshot())
        try {
            val directory = requireNotNull(context.getExternalFilesDir("castflow-catalog-screens"))
            File(directory,"$prefix-$suffix.png").outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it)) }
        } finally { image.recycle() }
    }
    private fun searchRow(index: Int) = JSONObject().apply {
        put("kind","podcast"); put("wrapperType","track"); put("collectionId",101+index); put("trackId",101+index)
        put("collectionName",entries[index]); put("trackName",entries[index]); put("artistName","Тестовый автор ${index+1}")
        put("feedUrl",url(index)); put("collectionViewUrl",apple(index)); put("trackViewUrl",apple(index))
        put("genreIds",JSONArray(listOf(if (index == 0) "1509" else "1533")))
    }
    private fun response(value: JSONObject, cache: String = "no-store") = CatalogResponse(200,mapOf("Content-Type" to "application/json", "Cache-Control" to cache), value.toString())
    private val http = CatalogHttp { address, _, _ ->
        calls.incrementAndGet()
        val uri = URI(address)
        if (offline) throw java.io.IOException("synthetic offline")
        when {
            uri.path.contains("/api/v2/") -> response(JSONObject().put("feed", JSONObject().apply {
                put("country","ru"); put("title","Топ-подкасты"); put("links",JSONArray().put(JSONObject().put("self",address)))
                put("results",JSONArray(entries.indices.map { i -> JSONObject().put("id",(101+i).toString()).put("name",entries[i])
                    .put("artistName","Тестовый автор ${i+1}").put("kind","podcasts").put("url",apple(i)).put("genres",JSONArray().put(JSONObject().put("genreId",if (i==0) "1509" else "1533"))) }))
            }))
            uri.path.contains("/rss/toppodcasts/") -> response(JSONObject().put("feed",JSONObject().apply {
                put("id",JSONObject().put("label",address)); put("title",JSONObject().put("label","iTunes Store: Топ-подкасты в жанре Video Games"))
                put("entry",JSONArray().put(JSONObject().apply {
                    put("id",JSONObject().put("attributes",JSONObject().put("im:id","101")).put("label",apple(0)))
                    put("im:name",JSONObject().put("label",entries[0])); put("im:artist",JSONObject().put("label","Тестовый автор 1"))
                    put("category",JSONObject().put("attributes",JSONObject().put("im:id","1509")))
                    put("link",JSONObject().put("attributes",JSONObject().put("href",apple(0))))
                    put("im:contentType",JSONObject().put("attributes",JSONObject().put("term","Podcast")))
                }))
            }), "max-age=1, stale-if-error=3600")
            uri.path == "/lookup" -> {
                val ids = uri.rawQuery.substringAfter("id=").substringBefore('&').split(',').mapNotNull { it.toIntOrNull()?.minus(101) }.filter { it in entries.indices }
                response(JSONObject().put("resultCount",ids.size).put("results",JSONArray(ids.map(::searchRow))))
            }
            uri.path == "/search" -> {
                val term = URLDecoder.decode(uri.rawQuery.substringAfter("term=").substringBefore('&'),"UTF-8")
                if (term == "ошибка") CatalogResponse(503,mapOf("Content-Type" to "application/json"),"{}")
                else {
                    val ids = if (term.startsWith("науч",true)) listOf(2) else emptyList()
                    response(JSONObject().put("resultCount",ids.size).put("results",JSONArray(ids.map(::searchRow))))
                }
            }
            else -> error("Unexpected public metadata request")
        }
    }
    private val feeds = Transport(Transport.Connector { address ->
        val index = entries.indices.single { url(it) == address.toString() }
        val name = entries[index]
        val rss = """<rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"><channel><title>$name</title><description>Синтетическое описание подкаста для проверки русского интерфейса.</description><item><title>Первый тестовый выпуск</title><description>Описание эпизода.</description><itunes:duration>1800</itunes:duration><enclosure url="https://example.invalid/episode-$index-a.wav" type="audio/wav" length="100"/></item><item><title>Второй тестовый выпуск</title><enclosure url="https://example.invalid/episode-$index-b.wav" type="audio/wav" length="100"/></item></channel></rss>"""
        object : HttpURLConnection(address) {
            override fun getResponseCode() = 200
            override fun getContentType() = "application/rss+xml"
            override fun getInputStream() = ByteArrayInputStream(rss.toByteArray())
            override fun connect() = Unit
            override fun disconnect() = Unit
            override fun usingProxy() = false
        }
    })
    @Test fun captureCatalog() {
        val variant = InstrumentationRegistry.getArguments().getString("compactVariant") ?: return
        require(variant in setOf("narrow-dark-320dp","wide-light-430dp"))
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).use { assertEquals("1",it.bufferedReader().readText().trim()) }
        Library(context).use { db ->
            assertTrue(db.load().shows.isEmpty()); db.save(feeds.feed(url(1)),false)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(scenario,"App did not load") { it.ready }
            scenario.onActivity { app ->
                app.catalog.close()
                app.catalog = CatalogPanel(app,Design(app),CatalogClient(File(context.cacheDir,"catalog-synthetic-test"),http,clock::get),feeds)
                click(app,"Каталог")
            }
            waitFor(scenario,"Actual catalog did not display popular fixture") { has(it,entries[0]) && has(it,"Подписка есть: ${entries[1]}") }
            shot(variant,"popular-subscription")
            scenario.onActivity { click(it,"Страна каталога: Россия") }
            shot(variant,"countries")
            val dismiss = requireNotNull(probe.uiAutomation.rootInActiveWindow).findAccessibilityNodeInfosByText("Отмена").firstOrNull()
                ?: error("Country selector cancel button missing")
            assertTrue(dismiss.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            probe.waitForIdleSync()
            scenario.onActivity { click(it,"Категория: Видеоигры") }
            waitFor(scenario,"Category rank not displayed") { has(it,entries[0]) && !has(it,entries[1]) && has(it,"Популярное") }
            shot(variant,"category")
            scenario.onActivity { click(it,"Категория: Все"); views(it.window.decorView).filterIsInstance<EditText>().first().setText("научный") }
            waitFor(scenario,"Search result not displayed") { has(it,entries[2]) && has(it,"Результаты поиска") }
            shot(variant,"search")
            scenario.onActivity { click(it,"Открыть: ${entries[2]}") }
            waitFor(scenario,"RSS detail not displayed") { has(it,"Первый тестовый выпуск") && has(it,"+ Подписаться") }
            shot(variant,"detail")
            scenario.onActivity { assertFalse(it.library.shows.containsKey(url(2))); click(it,"+ Подписаться") }
            waitFor(scenario,"Explicit subscribe did not commit") { it.library.shows.containsKey(url(2)) && has(it,"Открыть подписку") }
            shot(variant,"subscribed-detail")
            scenario.onActivity { it.goBack() }
            waitFor(scenario,"Confirmed subscribed marker missing") { has(it,"Подписка есть: ${entries[2]}") }
            shot(variant,"subscribed-search")
            scenario.onActivity { views(it.window.decorView).filterIsInstance<EditText>().first().setText("нет результатов") }
            waitFor(scenario,"Empty search not shown") { has(it,"Ничего не найдено") }
            shot(variant,"empty")
            scenario.onActivity { views(it.window.decorView).filterIsInstance<EditText>().first().setText("ошибка") }
            waitFor(scenario,"Network error not shown") { has(it,"Поиск недоступен") }
            shot(variant,"error")
            clock.addAndGet(5_000); offline = true
            scenario.onActivity { views(it.window.decorView).filterIsInstance<EditText>().first().setText(""); click(it,"Категория: Видеоигры") }
            waitFor(scenario,"Permitted stale legacy cache must be labeled") { app -> views(app.window.decorView).filterIsInstance<TextView>().any { it.text.toString().startsWith("Сохранённые данные от") } && has(app,entries[0]) }
            shot(variant,"cache-stale")
            scenario.onActivity { assertEquals(2,it.library.shows.size); assertFalse(it.player.playing); click(it,"Подписки") }
            waitFor(scenario,"Original subscriptions inaccessible") { has(it,entries[1]) && has(it,entries[2]) }
            assertTrue("No per-row lookup/metadata request: ${calls.get()}",calls.get() <= 12)
        }
    }
}