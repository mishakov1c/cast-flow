// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Same-signature upgrade under a disposable certificate on the isolated CI emulator. */
@RunWith(AndroidJUnit4::class)
class PublishedBetaUpgradeProbe {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val ep = Podcast.Episode("https://example.invalid/published-beta.xml", "CI Beta Subscription",
        "CI previous episode", "https://example.invalid/published-beta.wav", 12, 1, "Synthetic fixture")
    private val completed = Podcast.Episode(ep.source, ep.show, "CI completed episode",
        "https://example.invalid/completed.wav", 12, 2, "Completed fixture")
    private val data: ByteArray get() {
        val sampleCount = 12 * 8000
        val buffer = ByteBuffer.allocate(44 + sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36 + sampleCount * 2).put("WAVEfmt ".toByteArray())
        buffer.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(sampleCount * 2)
        repeat(sampleCount) { buffer.putShort((it % 100).toShort()) }
        return buffer.array()
    }

    private fun enabled() {
        check(InstrumentationRegistry.getArguments().getString("publishedBetaFixture") == "true")
        check(context.packageName == "dev.mishakov.awesomecast")
        // Match the independent shell gate without relying on arbitrary
        // manufacturer/model strings for stock Android emulator images.
        val qemu = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("getprop ro.kernel.qemu")
        ).bufferedReader().use { it.readText().trim() }
        check(qemu == "1") { "The guarded migration probe runs only on the CI emulator" }
    }

    @Suppress("DEPRECATION")
    private fun version() = context.packageManager.getPackageInfo(context.packageName, 0).versionName

    private fun digest(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    @Test fun installNextVerifiedFixture() {
        enabled()
        check(version() == "1.3.0-beta.1")
        InstallerExercise().run()
    }

    // JUnit enumerates every method, including synthetic lambda signatures, on
    // old APKs. Isolate references to classes introduced in beta.8 from the migration tests.
    private inner class InstallerExercise {
        fun run() {
            val automation = instrumentation.uiAutomation
            val bytes = ParcelFileDescriptor.AutoCloseInputStream(
                automation.executeShellCommand("cat /data/local/tmp/castflow-next.apk")
            ).use { it.readBytes() }
            check(bytes.size > 500000)
            val hash = digest(bytes).joinToString("") { "%02x".format(it) }
            val next = "1.3.0"
            val url = "${UpdateCheck.RELEASES}/download/v$next/Castflow-$next.apk"
            val apk = UpdateCheck.Apk(next, "v$next", url, bytes.size.toLong(), hash)
            val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
            val scenario = ActivityScenario.launch(MainActivity::class.java)
            scenario.onActivity { activity ->
                val dialog = UpdateDialog(activity, activity.currentVersion(), pool, {
                    UpdateCheck.Result.Available(next, "${UpdateCheck.RELEASES}/tag/v$next", apk)
                }, { release, progress ->
                    ApkUpdate.download(context, release, progress) {
                        object : HttpURLConnection(it) {
                            override fun getResponseCode() = 200
                            override fun getContentLengthLong() = bytes.size.toLong()
                            override fun getInputStream() = ByteArrayInputStream(bytes)
                            override fun connect() = Unit
                            override fun disconnect() = Unit
                            override fun usingProxy() = false
                        }
                    }
                }, {})
                MainActivity::class.java.getDeclaredField("updateDialog").apply {
                    isAccessible = true
                    set(activity, dialog)
                }
                dialog.show()
            }
            fun find(node: android.view.accessibility.AccessibilityNodeInfo,
                     text: String): android.view.accessibility.AccessibilityNodeInfo? {
                if (node.isVisibleToUser && node.isEnabled &&
                    (if (text == "switch") node.isCheckable && !node.isChecked
                     else node.text?.toString()?.equals(text, ignoreCase = true) == true)) return node
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    find(child, text)?.let { return it }
                }
                return null
            }
            fun click(owner: String, label: String) {
                val end = SystemClock.elapsedRealtime() + 15_000
                while (SystemClock.elapsedRealtime() < end) {
                    SystemClock.sleep(300)
                    val root = automation.rootInActiveWindow ?: continue
                    if (root.packageName?.toString() != owner) continue
                    // Staging also has a Cancel button. Only touch the actual
                    // confirmation once Android has enabled the Update action.
                    if (owner == "com.android.packageinstaller" && find(root, "Update") == null) continue
                    var target = find(root, label) ?: continue
                    while (!target.isClickable && target.parent != null) target = target.parent ?: break
                    if (target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return
                }
                val root = automation.rootInActiveWindow
                error("Missing $label on $owner, active=" + root?.packageName +
                    " update=" + (root != null && find(root, "Update") != null) +
                    " cancel=" + (root != null && find(root, "Cancel") != null) +
                    " ok=" + (root != null && find(root, "OK") != null))
            }
            val pkg = context.packageName
            check(!ApkUpdate.allowed(context))
            click(pkg, "Скачать APK")
            click(pkg, "Настройки")
            fun back() {
                SystemClock.sleep(1500)
                check(automation.rootInActiveWindow?.packageName?.toString() == "com.android.settings")
                check(automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
            }
            back()
            click(pkg, "Настройки")
            click("com.android.settings", "switch")
            back()
            click(pkg, "Установить")
            SystemClock.sleep(2500)
            click("com.android.packageinstaller", "Cancel")
            click(pkg, "Установить")
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream",
                "\nAC010 verified download, permission refusal and grant, installer cancel, retry\n") })
            SystemClock.sleep(2500)
            click("com.android.packageinstaller", "Update")
            // Replacing this package stops this instrumentation. The outer gate checks versionCode.
            SystemClock.sleep(20000)
            fail("The installer did not replace the candidate")
        }
    }

    @Test fun prepareOnActualPreviousBeta() {
        enabled()
        val expected = requireNotNull(InstrumentationRegistry.getArguments().getString("previousBetaVersion"))
        val oldSchema = when (expected) {
            "0.2.0-beta.1" -> 2
            "0.2.0-beta.2" -> 3
            "0.2.0-beta.3", "0.2.0-beta.4", "0.2.0-beta.5" -> 4
            "0.2.0-beta.6", "0.2.0-beta.7", "0.2.0-beta.8", "0.2.0-beta.9", "0.3.0-beta.1", "0.3.0-beta.2", "0.3.0" -> 5
            "0.4.0-beta.1", "0.4.0-beta.2", "0.4.0-beta.3", "0.4.0-beta.4", "1.0.0", "1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3" -> 6
            else -> error("Unexpected historical APK")
        }
        assertEquals(expected, version())
        check(context.getSharedPreferences("episodes", Context.MODE_PRIVATE).edit()
            .putBoolean("new-only", true).commit())
        val oldLabel = if (oldSchema == 2) "AwesomeCast Beta" else "Castflow"
        assertEquals(oldLabel, context.applicationInfo.loadLabel(context.packageManager).toString())
        val downloads = EpisodeDownloads.get(context)
        assertEquals(TransferMode.NONE, downloads.view(ep).mode)
        Library(context).use {
            assertEquals(oldSchema, it.readableDatabase.version)
            assertTrue(it.load().shows.isEmpty())
            val episodes = if (expected in setOf("1.0.0", "1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) listOf(ep, completed) else listOf(ep)
            it.save(Podcast(ep.source, ep.show, episodes), false)
            if (expected in setOf("1.0.0", "1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) assertTrue(it.markListened(completed, true))
            it.position(ep, 4100)
        }
        val data = data
        val fixture = Transport(Transport.Connector { url ->
            check(url.toString() == ep.audio || (expected in setOf("1.0.0", "1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3") && url.toString() == completed.audio))
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = data.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(data)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        assertTrue(downloads.enqueue(ep, fixture))
        downloads.run(requireNotNull(downloads.next())) {}
        assertEquals(TransferMode.READY, downloads.view(ep).mode)
        assertTrue(context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().putInt("speed10", 21).commit())
        if (expected in setOf("1.0.0", "1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) {
            assertTrue(downloads.enqueue(completed, fixture))
            downloads.run(requireNotNull(downloads.next())) {}
            assertEquals(TransferMode.READY, downloads.view(completed).mode)
            val savedRanks = org.json.JSONArray(listOf(episodeKey(completed), episodeKey(ep))).toString()
            assertTrue(context.getSharedPreferences("download-order", Context.MODE_PRIVATE).edit()
                .putString("ids", savedRanks).commit())
            assertTrue(context.getSharedPreferences("update_preferences", Context.MODE_PRIVATE).edit()
                .putBoolean("include_beta", true).commit())
            assertTrue(context.getSharedPreferences("feed-refresh", Context.MODE_PRIVATE).edit()
                .putInt("hours", 0).putBoolean("unmetered", false).commit())
            if (expected in setOf("1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) assertTrue(context.getSharedPreferences("download-order", Context.MODE_PRIVATE).edit()
                .putString("mode", "NEWEST").commit())
            if (expected in setOf("1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) assertTrue(context.getSharedPreferences("catalog-preferences", Context.MODE_PRIVATE).edit().putString("country", "JP").commit())
            assertTrue(context.getSharedPreferences("ci-upgrade-proof", Context.MODE_PRIVATE).edit()
                .putBoolean("has-v1-ac017-fixture", true).putString("baseline", expected).commit())
        }
    }

    // Only invoked in the new candidate; old APKs need not resolve new order modes.
    private inner class CandidateMigrationExercise {
        fun check(app: MainActivity) {
            assertEquals(2, app.library.feed.size)
            assertTrue(app.library.listenedTo(completed))
            assertTrue(digest(data).contentEquals(digest(requireNotNull(app.downloads.offline(completed)).readBytes())))
            assertTrue(app.updatePreferences.includeBeta)
            assertEquals(FeedSchedule(0, false), FeedSchedule.read(context))
            val order = app.audio.order
            val ready = app.audio.readyDownloads(app.library.feed)
            val baseline = context.getSharedPreferences("ci-upgrade-proof", Context.MODE_PRIVATE).getString("baseline", "1.0.0")
            if (baseline in setOf("1.1.0-beta.1", "1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) {
                assertEquals(DownloadOrder.Mode.NEWEST, order.mode)
                assertEquals(listOf(episodeKey(completed), episodeKey(ep)), order.ordered(ready).map(::episodeKey))
            } else {
                assertEquals(DownloadOrder.Mode.OLDEST, order.mode)
                assertEquals(listOf(episodeKey(ep), episodeKey(completed)), order.ordered(ready).map(::episodeKey))
            }
            assertTrue(order.changeMode(DownloadOrder.Mode.MANUAL))
            assertEquals(listOf(episodeKey(completed), episodeKey(ep)), order.ordered(ready).map(::episodeKey))
            assertTrue(order.changeMode(DownloadOrder.Mode.NEWEST))
            assertTrue(order.changeMode(DownloadOrder.Mode.MANUAL))
            assertEquals(listOf(episodeKey(completed), episodeKey(ep)), order.ordered(ready).map(::episodeKey))
            assertEquals(DownloadOrder.Mode.MANUAL, DownloadOrder(context).mode)
            if (baseline in setOf("1.2.0-beta.1", "1.2.0", "1.2.1-beta.1", "1.2.1-beta.2", "1.2.1", "1.2.2-beta.1", "1.2.2", "1.2.3-beta.1", "1.2.3-beta.2", "1.2.3")) {
                assertEquals("JP", context.getSharedPreferences("catalog-preferences", Context.MODE_PRIVATE).getString("country", null))
                instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream", "\nPASS exact $baseline retained catalog country, downloads, rank, listened state and settings\n") })
            }
            instrumentation.sendStatus(2, android.os.Bundle().apply { putString("stream",
                if (baseline == "1.1.0-beta.1") "\nPASS AC-018 exact 1.1.0-beta.1 retained two downloaded files, listened status, rank, selected order and settings\n"
                else "\nPASS AC-017 exact 1.0.0 retained two downloaded files, listened status, old manual ranks, beta-channel and RSS preferences\n") })
        }
    }

    @Test fun updateRetainsOfflineBytesPositionAndSpeedWithoutAutoplay() {
        enabled()
        assertEquals("1.3.0-beta.1", version())
        assertTrue(context.getSharedPreferences("episodes", Context.MODE_PRIVATE).getBoolean("new-only", false))
        assertEquals("Castflow", context.applicationInfo.loadLabel(context.packageManager).toString())
        val downloads = EpisodeDownloads.get(context)
        assertEquals(TransferMode.READY, downloads.view(ep).mode)
        assertEquals(6, Library(context).use { it.readableDatabase.version })
        val savedCopy = downloads.offline(ep)
        assertNotNull(savedCopy)
        assertTrue(digest(data).contentEquals(digest(requireNotNull(savedCopy).readBytes())))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun waitFor(message: String, check: (MainActivity) -> Boolean) {
                val end = SystemClock.elapsedRealtime() + 20_000
                while (SystemClock.elapsedRealtime() < end) {
                    var found = false
                    scenario.onActivity { found = check(it) }
                    if (found) return
                    SystemClock.sleep(65)
                }
                fail(message)
            }
            waitFor("Updated non-debuggable beta did not restore the selected synthetic item") {
                it.ready && ep.same(it.player.episode)
            }
            scenario.onActivity {
                assertFalse("The upgrade cannot infer listened status from a saved position", it.library.listenedTo(ep))
                assertEquals(4100, it.library.position(ep))
                assertEquals(4100, it.player.position)
                assertEquals(21, it.player.speedTenths)
                assertFalse(it.player.playing || it.player.loading)
                assertEquals(ep.show, it.library.shows.getValue(ep.source).title)
                if (context.getSharedPreferences("ci-upgrade-proof", Context.MODE_PRIVATE)
                        .getBoolean("has-v1-ac017-fixture", false)) {
                    CandidateMigrationExercise().check(it)
                }
                it.downloaded()
                it.play(ep)
            }
            waitFor("Updated non-debuggable beta could not play from the retained private file") {
                it.player.playing && it.player.error == null && it.player.position > 4300
            }
            scenario.onActivity { it.play(ep) }
        }
    }
}
