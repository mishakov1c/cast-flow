// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EpisodeIdentityDeviceTest {
    private fun stage(name: String) = android.util.Log.i("CastflowIdentityProbe", name)
    private val probe = InstrumentationRegistry.getInstrumentation()
    private val context get() = probe.targetContext
    private fun nodes(root: View): Sequence<View> = sequence {
        if (root.visibility != View.VISIBLE) return@sequence
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(nodes(root.getChildAt(i)))
    }
    private fun click(app: MainActivity, desc: String) {
        val views = nodes(app.window.decorView).toList()
        val target = views.firstOrNull { it.contentDescription == desc }
            ?: error("Missing $desc: " + views.mapNotNull { it.contentDescription })
        assertTrue(target.performClick())
    }
    private fun waitFor(scenario: ActivityScenario<MainActivity>, why: String, condition: (MainActivity) -> Boolean) {
        stage("Wait: $why")
        val end = SystemClock.elapsedRealtime() + 25000
        while (SystemClock.elapsedRealtime() < end) {
            var okay = false
            scenario.onActivity { okay = condition(it) }
            if (okay) return
            SystemClock.sleep(45)
        }
        fail(why)
    }
    private fun wav(tone: Int): ByteArray = ByteBuffer.allocate(44 + 8000 * 90 * 2)
        .order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(capacity()-8); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(capacity()-44)
            repeat(8000*90) { putShort(((it % 100)*tone).toShort()) }
        }.array()
    @Test fun actualFeedRefreshPreservesDownloadedAliasesAndPlayer() {
        if (InstrumentationRegistry.getArguments().getString("identityFixture") != "true") return
        ParcelFileDescriptor.AutoCloseInputStream(probe.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")).use {
            assertEquals("1", it.bufferedReader().readText().trim())
        }
        stage("Fixture database setup")
        val source = "https://example.invalid/identity.xml"
        val show = "Синтетический подкаст"
        val dateText = "Sat, 28 Nov 2026 10:00:00 +0700"
        val date = Rss.date(dateText)
        fun ep(url: String, title: String, guid: String = "") =
            Podcast.Episode(source,show,title,"https://example.invalid/$url.wav",90,date,"Описание","","",guid)
        val oldA = ep("a-old","Выпуск A")
        val duplicateA = ep("a-new","Выпуск A")
        val oldB = ep("b-old","Выпуск B")
        val duplicateB = ep("b-new","Выпуск B")
        val oldC = ep("c-old","Выпуск C","guid-C")
        val currentC = ep("c-new","Выпуск C","guid-C")
        Library(context).use { db ->
            assertTrue(db.load().shows.isEmpty())
            db.save(Podcast(source,show,listOf(oldA,oldB,oldC)),false)
            // Exact old schema rows without identity sidecars, produced by the prior URL-keyed version.
            for (duplicate in listOf(duplicateA, duplicateB)) db.writableDatabase.execSQL(
                "INSERT INTO episodes(channel,audio,name,seconds,published) VALUES(?,?,?,?,?)",
                arrayOf(source,duplicate.audio,duplicate.title,duplicate.seconds,duplicate.published))
            db.position(oldA,1000)
            assertTrue(db.markListened(duplicateB,true))
            assertTrue(db.rememberAlias(source,"https://example.invalid/redirected.xml"))
        }
        val bytesByUrl = mapOf(oldA.audio to wav(1), oldB.audio to wav(2), duplicateB.audio to wav(3),
            oldC.audio to wav(4), currentC.audio to wav(5))
        val requests = CopyOnWriteArrayList<String>()
        val currentEpisodes = listOf(ep("a-new","Выпуск A","guid-A"),ep("b-new","Выпуск B","guid-B"),currentC)
        val rss = ("<rss version='2.0'><channel><title>$show</title>" + currentEpisodes.joinToString("") {
            "<item><title>${it.title}</title><guid isPermaLink='false'>${it.guid}</guid><pubDate>$dateText</pubDate>" +
                "<duration>90</duration><enclosure url='${it.audio}' type='audio/wav'/></item>"
        } + "</channel></rss>").toByteArray()
        val transport = Transport { url ->
            val path = url.toString()
            requests.add(path)
            val content = if (path == source) rss else bytesByUrl.getValue(path)
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = if (path == source) "application/rss+xml" else "audio/wav"
                override fun getContentLengthLong() = content.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(content)
                override fun usingProxy() = false
                override fun connect() = Unit
                override fun disconnect() = Unit
            }
        }
        val downloads = EpisodeDownloads.get(context)
        fun fetch(e: Podcast.Episode) {
            assertTrue(downloads.enqueue(e,transport))
            downloads.run(requireNotNull(downloads.next())) {}
            assertEquals(TransferMode.READY,downloads.view(e).mode)
        }
        stage("Download initial aliases")
        fetch(oldA); fetch(oldB); fetch(duplicateB)
        assertTrue(downloads.enqueue(oldC,transport)) // Existing task has old URL and old storage key.
        val order = DownloadOrder(context)
        assertTrue(order.changeMode(DownloadOrder.Mode.MANUAL))
        assertTrue(order.replace(listOf(episodeKey(oldB),episodeKey(oldA),episodeKey(duplicateB))))
        fun shot(name: String) {
            stage("Screenshot: $name")
            probe.waitForIdleSync()
            stage("Screenshot idle: $name")
            val image = requireNotNull(probe.uiAutomation.takeScreenshot())
            try {
                File(requireNotNull(context.getExternalFilesDir("ac022-identity")), "$name.png").outputStream().use {
                    assertTrue(image.compress(Bitmap.CompressFormat.PNG,100,it))
                }
            } finally { image.recycle() }
        }
        try {
            stage("Launch activity")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitFor(scenario,"App launch") { it.ready }
                stage("Open downloaded episode and play")
                scenario.onActivity { app ->
                    MainActivity::class.java.getDeclaredField("transport").apply { isAccessible=true;set(app,transport) }
                    assertEquals(5,app.library.feed.size)
                    click(app,"Загрузки")
                    val bin = nodes(app.window.decorView).first { it.contentDescription == "Удалить скачанное: " + oldA.title }
                    assertTrue((bin.parent as View).performClick())
                    click(app,"Воспроизвести: "+oldA.title)
                    app.goBack()
                }
                waitFor(scenario,"Old offline file did not play") { it.player.playing && oldA.same(it.player.episode) }
                scenario.onActivity { app -> click(app,"Лента") }
                shot("before")
                stage("Refresh feed")
                scenario.onActivity { app -> click(app,"Обновить все подписки") }
                waitFor(scenario,"Feed refresh did not consolidate the confirmed legacy identities") {
                    !it.fetching && it.library.feed.size==3 && it.library.feed.all { e -> e.guid.startsWith("guid-") }
                }
                scenario.onActivity { app ->
                    val a=app.library.feed.first { it.guid=="guid-A" }
                    val b=app.library.feed.first { it.guid=="guid-B" }
                    val c=app.library.feed.first { it.guid=="guid-C" }
                    assertTrue(app.player.playing && oldA.same(app.player.episode))
                    assertEquals(a.audio,app.player.episode?.audio)
                    assertEquals(episodeKey(oldA),episodeKey(a))
                    assertEquals(setOf(episodeKey(oldA),episodeKey(duplicateA)),episodeKeys(a).toSet())
                    assertEquals(setOf(episodeKey(oldB),episodeKey(duplicateB)),episodeKeys(b).toSet())
                    assertEquals(TransferMode.READY,downloads.view(a).mode)
                    assertEquals(TransferMode.READY,downloads.view(b).mode)
                    assertEquals(TransferMode.QUEUED,downloads.view(c).mode)
                    assertTrue(app.library.listenedTo(b))
                    assertArrayEquals(bytesByUrl.getValue(oldA.audio),requireNotNull(downloads.offline(a)).readBytes())
                    assertEquals(listOf("guid-B","guid-A"), app.audio.order.ordered(app.audio.readyDownloads(app.library.feed)).map { it.guid })
                    assertEquals(3,nodes(app.window.decorView).count { it.contentDescription?.startsWith("Действия выпуска: ")==true })
                }
                shot("after")
                // Existing queued transfer finishes against the original anchor/file.
                stage("Complete queued old URL")
                downloads.run(requireNotNull(downloads.next())) {}
                assertTrue(requests.contains(oldC.audio))
                // Pruning cannot remove the hidden physical files.
                scenario.onActivity { app -> downloads.prune(app.library.feed) }
                assertArrayEquals(bytesByUrl.getValue(oldB.audio),requireNotNull(downloads.offline(oldB)).readBytes())
                assertArrayEquals(bytesByUrl.getValue(duplicateB.audio),requireNotNull(downloads.offline(duplicateB)).readBytes())
                scenario.onActivity { app ->
                    val c=app.library.feed.first { it.guid=="guid-C" }
                    assertEquals(TransferMode.READY,downloads.view(c).mode)
                    downloads.delete(c) // isolated fixture, to exercise a fresh download of the updated URL
                    val menu=nodes(app.window.decorView).first { it.contentDescription=="Действия выпуска: "+c.title }
                    assertTrue((menu.parent as View).performClick())
                    click(app,"Скачать выпуск")
                }
                waitFor(scenario,"Fresh download did not use the latest enclosure URL") {
                    downloads.view(it.library.feed.first { e -> e.guid=="guid-C" }).mode==TransferMode.READY &&
                        requests.contains(currentC.audio)
                }
                scenario.onActivity { app ->
                    val c=app.library.feed.first { it.guid=="guid-C" }
                    assertArrayEquals(bytesByUrl.getValue(currentC.audio),requireNotNull(downloads.offline(c)).readBytes())
                    assertTrue(app.player.playing && oldA.same(app.player.episode))
                    app.goBack()
                }
                stage("Recreate activity")
                scenario.recreate()
                waitFor(scenario,"Restart lost canonical rows or playback") {
                    it.ready && it.hasWindowFocus() && it.library.feed.size==3 && it.player.playing &&
                        oldA.same(it.player.episode) &&
                        nodes(it.window.decorView).count { node -> node.contentDescription?.startsWith("Действия выпуска: ")==true } == 3
                }
                SystemClock.sleep(350)
                shot("recreated")
                fun dialogButton(label: String) {
                    val deadline = SystemClock.elapsedRealtime() + 5000
                    while (SystemClock.elapsedRealtime() < deadline) {
                        val root = probe.uiAutomation.rootInActiveWindow
                        val button = root?.findAccessibilityNodeInfosByText(label)?.firstOrNull {
                            it.text?.toString()?.equals(label,ignoreCase=true)==true && it.className?.toString() == "android.widget.Button"
                        }
                        if (button != null) {
                            if (label == "Удалить") assertTrue(root.findAccessibilityNodeInfosByText(
                                "Будут удалены все скачанные копии").isNotEmpty())
                            if (button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                        }
                        SystemClock.sleep(70)
                    }
                    fail("Missing actual confirmation button $label")
                }
                scenario.onActivity { app ->
                    click(app,"Загрузки")
                    click(app,"Удалить скачанное: " + oldB.title)
                }
                stage("Cancel alias deletion")
                dialogButton("Отмена")
                waitFor(scenario,"Cancel should keep both downloaded aliases") {
                    it.hasWindowFocus() && downloads.offline(oldB)!=null && downloads.offline(duplicateB)!=null
                }
                scenario.onActivity { app -> click(app,"Удалить скачанное: " + oldB.title) }
                stage("Confirm alias deletion")
                dialogButton("Удалить")
                waitFor(scenario,"Explicit deletion must remove both copies but retain episode state") {
                    it.hasWindowFocus() && downloads.offline(oldB)==null && downloads.offline(duplicateB)==null &&
                        it.library.feed.size==3 && it.library.listenedTo(oldB) &&
                        it.player.playing && oldA.same(it.player.episode) &&
                        context.getSharedPreferences("download-order",android.content.Context.MODE_PRIVATE)
                            .getString("ids","[]").orEmpty().let { ids ->
                                episodeKey(oldB) !in ids && episodeKey(duplicateB) !in ids
                            }
                }
                scenario.onActivity { app -> click(app,"Лента") }
                shot("explicit-delete")
            }
            Library(context).use { db ->
                val state=db.load()
                assertEquals(3,state.feed.size)
                assertEquals(source,state.rssAliases["https://example.invalid/redirected.xml"])
                assertEquals(5,db.readableDatabase.rawQuery("SELECT COUNT(*) FROM episodes",null).use { it.moveToFirst();it.getInt(0) })
            }
        } finally {
            stage("Cleanup")
            downloads.cancelAll(false)
        }
    }
}
