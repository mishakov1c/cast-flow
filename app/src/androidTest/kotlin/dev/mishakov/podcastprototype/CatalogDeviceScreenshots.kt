// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.drawable.InsetDrawable
import android.view.MotionEvent
import android.view.InputDevice
import android.view.accessibility.AccessibilityNodeInfo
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
    private val entries = listOf("Кино и игры", "Радио насекомых", "Научный разговор", "Читаем вместе",
        "О технологиях", "Истории на ночь", "Городские разговоры и длинные интервью")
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
            if (ready) { probe.waitForIdleSync(); SystemClock.sleep(100); return }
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
                val genre = address.substringAfter("genre=").substringBefore('/').toInt()
                val category = CatalogCategories.items.single { it.id == genre }
                put("id",JSONObject().put("label",address)); put("title",JSONObject().put("label","iTunes Store: Топ-подкасты в жанре ${category.appleName}"))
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
        require(variant in setOf("narrow-dark-320dp","wide-light-430dp","narrow-light-320dp","wide-dark-430dp"))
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
            scenario.onActivity { assertGeometry(it, variant, false) }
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
            scenario.onActivity { assertCta(it, variant, false, "+ Подписаться") }
            shot(variant,"detail")
            scenario.onActivity { assertFalse(it.library.shows.containsKey(url(2))); click(it,"+ Подписаться") }
            waitFor(scenario,"Explicit subscribe did not commit") { it.library.shows.containsKey(url(2)) && has(it,"Открыть подписку") }
            scenario.onActivity { assertCta(it, variant, false, "Открыть подписку") }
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

    private fun byTag(app: Activity, tag: String): View = views(app.window.decorView).first { it.tag == tag }
    private fun byDesc(app: Activity, description: String): View = views(app.window.decorView).first { it.contentDescription == description }
    private fun rect(view: View): Rect = IntArray(2).also(view::getLocationOnScreen).let {
        Rect(it[0], it[1], it[0] + view.width, it[1] + view.height)
    }
    private fun record(variant: String, text: String) {
        val directory = requireNotNull(context.getExternalFilesDir("castflow-catalog-screens"))
        File(directory,"$variant-geometry.txt").appendText(text + "\n")
    }
    private fun target(view: View, d: Design) {
        assertTrue("Touch target ${view.contentDescription} ${rect(view)}", view.width >= d.dp(48) && view.height >= d.dp(48))
        assertTrue(view.isClickable && view.isFocusable)
    }
    private fun visualHeight(view: View): Int {
        assertTrue("Expected inset visual background for ${view.tag}", view.background is InsetDrawable)
        val pad = Rect(); view.background.getPadding(pad)
        return view.height - pad.top - pad.bottom
    }
    private fun assertGeometry(app: MainActivity, variant: String, large: Boolean) {
        val d = Design(app)
        val search = byTag(app,"catalog-search")
        val searchField = views(search).filterIsInstance<EditText>().first()
        assertTrue(searchField.height >= d.dp(48)); target(byDesc(app,"Очистить поиск"),d)
        val country = byTag(app,"catalog-country"); target(country,d)
        val flow = byTag(app,"catalog-categories") as ViewGroup
        val chips = (0 until flow.childCount).map { flow.getChildAt(it) as TextView }
        assertEquals(5,chips.size)
        for (i in chips.indices) {
            val chip = chips[i]; target(chip,d)
            val layout = requireNotNull(chip.layout)
            assertTrue("Chip label clipped: ${chip.text}", (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 } && layout.getLineEnd(layout.lineCount - 1) == chip.text.length)
            assertTrue("Chip outside flow: ${chip.text}", chip.left >= 0 && chip.right <= flow.width && chip.top >= 0 && chip.bottom <= flow.height)
            for (other in chips.drop(i+1)) assertFalse("Overlapping chips ${chip.text} / ${other.text}", Rect.intersects(rect(chip),rect(other)))
        }
        assertFalse(Rect.intersects(rect(search),rect(country)))
        assertFalse(Rect.intersects(rect(country),rect(flow)))
        if (!large && chips.last().text.toString() == "Ещё") {
            assertTrue("Default categories should fit one row", chips.map { it.top }.distinct().size == 1)
            assertTrue("Search visual height ${visualHeight(search)}", visualHeight(search) in d.dp(40)..d.dp(44))
            assertTrue("Country visual height ${visualHeight(country)}", visualHeight(country) in d.dp(28)..d.dp(32))
            for (chip in chips) assertTrue("Chip visual height ${visualHeight(chip)}", visualHeight(chip) in d.dp(26)..d.dp(30))
        }
        val row = views(app.window.decorView).firstOrNull { it.tag == "catalog-row" }
        if (row != null) {
            val art = views(row).first { it.tag == "catalog-cover" }; assertEquals(d.dp(46),art.width); assertEquals(d.dp(46),art.height)
            val open = views(row).first { it.contentDescription?.toString()?.startsWith("Открыть:") == true }
            val mark = views(row).firstOrNull { it.tag == "catalog-row-action" }
            target(open,d)
            if (mark != null) { target(mark,d); assertFalse("Row action overlaps subscribe mark", Rect.intersects(rect(open),rect(mark))) }
            if (!large) assertTrue("Normal row height ${row.height}", row.height in d.dp(60)..d.dp(64))
            record(variant,"row=${rect(row)} cover=${rect(art)} open=${rect(open)} mark=${mark?.let(::rect)}")
        }
        record(variant,"scale=${app.resources.configuration.fontScale} search=${rect(search)} visual=${visualHeight(search)} country=${rect(country)} visual=${visualHeight(country)} flow=${rect(flow)} chips=${chips.joinToString { "${it.text}:${rect(it)} visual=${visualHeight(it)}" }}")
    }
    private fun assertCta(app: MainActivity, variant: String, large: Boolean, expected: String) {
        val btn = byTag(app,"catalog-cta") as TextView; assertEquals(expected,btn.text.toString()); target(btn,Design(app))
        val layout = requireNotNull(btn.layout)
        assertTrue((0 until layout.lineCount).all { layout.getEllipsisCount(it)==0 } && layout.getLineEnd(layout.lineCount-1)==btn.text.length)
        if (!large) assertTrue("CTA visual height ${visualHeight(btn)}", visualHeight(btn) in Design(app).dp(32)..Design(app).dp(36))
        record(variant,"$expected: touch=${rect(btn)} visual=${visualHeight(btn)}")
    }
    private fun tapAt(x: Int, y: Int) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now,SystemClock.uptimeMillis(),action,x.toFloat(),y.toFloat(),0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            try { assertTrue(probe.uiAutomation.injectInputEvent(event,true)) } finally { event.recycle() }
        }
        probe.waitForIdleSync()
    }
    private fun tapEdge(scenario: ActivityScenario<MainActivity>, description: String, right: Boolean, variant: String) {
        var bounds = Rect()
        scenario.onActivity { app ->
            val target = byDesc(app,description); target.requestRectangleOnScreen(Rect(0,0,target.width,target.height),true)
        }
        probe.waitForIdleSync(); SystemClock.sleep(120)
        scenario.onActivity { app ->
            val node = byDesc(app,description); target(node,Design(app)); bounds=rect(node)
            val visible=Rect(); assertTrue("Target not visible: $description",node.getGlobalVisibleRect(visible))
            // getGlobalVisibleRect uses window coordinates; the target must be sufficiently onscreen.
            assertTrue("Target clipped too much: $description",visible.height()>=Design(app).dp(40))
        }
        val x = if (right) bounds.right-2 else bounds.left+2
        record(variant,"edge tap $description x=$x y=${bounds.centerY()} bounds=$bounds")
        tapAt(x,bounds.centerY())
    }
    private fun selectLongGenre() {
        val label="Исполнительские искусства"
        probe.waitForIdleSync()
        // Dialog.show() posts a new Android window. Wait for that specific accessibility
        // window, never mistake the underlying catalog for the dialog's ListView.
        val end=SystemClock.elapsedRealtime()+12_000
        var scrolls=0
        while(SystemClock.elapsedRealtime()<end) {
            val root=probe.uiAutomation.rootInActiveWindow
            if(root==null || root.findAccessibilityNodeInfosByText("Категории Apple Podcasts").none { it.isVisibleToUser }) {
                SystemClock.sleep(160); continue
            }
            val node=root.findAccessibilityNodeInfosByText(label).firstOrNull { it.isVisibleToUser }
            if(node!=null) {
                val b=Rect();node.getBoundsInScreen(b)
                if(!b.isEmpty) { tapAt(b.centerX(),b.centerY());return }
            }
            fun findList(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
                if(n.className?.toString()?.contains("ListView")==true && n.isVisibleToUser) return n
                for(i in 0 until n.childCount) n.getChild(i)?.let(::findList)?.let { return it }
                return null
            }
            val list=findList(root)
            if(list!=null && scrolls<8) {
                if(list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) scrolls++
                else {
                    // Some Android builds expose only touch scrolling in a single-choice dialog.
                    val b=Rect();list.getBoundsInScreen(b)
                    if(b.height()>100) {
                        val x=b.centerX().toFloat();val from=(b.bottom-26).toFloat();val to=(b.top+26).toFloat();val down=SystemClock.uptimeMillis()
                        for(step in 0..8) {
                            val action=if(step==0) MotionEvent.ACTION_DOWN else if(step==8) MotionEvent.ACTION_UP else MotionEvent.ACTION_MOVE
                            val ev=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,from+(to-from)*step/8f,0)
                            ev.source=InputDevice.SOURCE_TOUCHSCREEN
                            try { assertTrue(probe.uiAutomation.injectInputEvent(ev,true)) } finally { ev.recycle() }
                            SystemClock.sleep(24)
                        }
                        scrolls++
                    }
                }
            }
            probe.waitForIdleSync(); SystemClock.sleep(240)
        }
        fail("Long category not visible in the actual Apple category dialog after bounded scrolling")
    }
    @Test fun compactGeometryAndTouch() {
        val variant=InstrumentationRegistry.getArguments().getString("compactVariant") ?: return
        val large=variant.contains("large")
        require(variant in setOf("narrow-dark-320dp","wide-light-430dp","narrow-light-320dp","wide-dark-430dp","narrow-dark-large-320dp","wide-light-large-430dp"))
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).use { assertEquals("1",it.bufferedReader().readText().trim()) }
        Library(context).use { db -> assertTrue(db.load().shows.isEmpty()); db.save(feeds.feed(url(1)),false) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitFor(scenario,"App did not load") { it.ready }
            scenario.onActivity { app ->
                if (large) assertTrue(app.resources.configuration.fontScale >= 1.6f)
                app.catalog.close(); app.catalog=CatalogPanel(app,Design(app),CatalogClient(File(context.cacheDir,"catalog-geometry-test"),http,clock::get),feeds)
                click(app,"Каталог")
            }
            waitFor(scenario,"Catalog did not load") { has(it,entries[0]) }
            scenario.onActivity { assertGeometry(it,variant,large) }
            shot(variant,"popular-subscription")
            // Two opposite edges of genuinely adjacent chips: the correct filter must win.
            tapEdge(scenario,"Категория: Кино",false,variant)
            waitFor(scenario,"Left edge selected wrong category") { byDesc(it,"Категория: Кино").isSelected && has(it,entries[0]) && !has(it,entries[1]) }
            clock.addAndGet(61_000)
            tapEdge(scenario,"Категория: Все",true,variant)
            waitFor(scenario,"Right edge selected wrong category") { byDesc(it,"Категория: Все").isSelected && has(it,entries[1]) }
            scenario.onActivity { click(it,"Категория: Ещё") }
            selectLongGenre()
            waitFor(scenario,"Selected long category missing") { has(it,"Категория: Исполнительские искусства") && byDesc(it,"Категория: Исполнительские искусства").isSelected && has(it,entries[0]) }
            scenario.onActivity { assertGeometry(it,variant,large) }
            shot(variant,"long-category")
            clock.addAndGet(61_000)
            tapEdge(scenario,"Категория: Все",true,variant)
            waitFor(scenario,"All category did not recover") { has(it,entries[1]) }
            // Row open and subscription action have non-intersecting 48dp regions; tap the row's right-hand edge.
            tapEdge(scenario,"Открыть: ${entries[0]}",true,variant)
            waitFor(scenario,"Row edge triggered subscribe instead of detail") { has(it,"Первый тестовый выпуск") && has(it,"+ Подписаться") && !it.library.shows.containsKey(url(0)) }
            scenario.onActivity { assertCta(it,variant,large,"+ Подписаться") }
            if (large) shot(variant,"detail")
            scenario.onActivity { click(it,"+ Подписаться") }
            waitFor(scenario,"Explicit subscribe was not committed") { it.library.shows.containsKey(url(0)) && has(it,"Открыть подписку") }
            scenario.onActivity { assertCta(it,variant,large,"Открыть подписку") }
            if (large) shot(variant,"subscribed-detail")
            scenario.onActivity { it.goBack() }
            waitFor(scenario,"Confirmed subscribed marker missing") { has(it,"Подписка есть: ${entries[0]}") }
            // Press the first edge of a neighbouring + region; must subscribe rather than open its detail.
            tapEdge(scenario,"Подписаться: ${entries[2]}",false,variant)
            waitFor(scenario,"Plus edge did not subscribe directly") { it.library.shows.containsKey(url(2)) && has(it,"Результаты поиска").not() && has(it,"Популярное") && has(it,"Подписка есть: ${entries[2]}") }
            scenario.onActivity { assertFalse(it.player.playing); assertEquals(3,it.library.shows.size) }
            record(variant,"PASS actual edge taps, long category, both CTAs, direct + and distinct row navigation")
        }
    }
}
