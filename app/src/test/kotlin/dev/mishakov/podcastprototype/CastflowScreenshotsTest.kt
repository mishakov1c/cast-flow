// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Dialog
import android.view.Gravity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

/** Takes new-brand screenshots without a real feed or revealing an account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w392dp-h864dp-night-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CastflowScreenshotsTest {
    @Test fun adaptiveWaveFitsRoundAndRoundedSquareLaunchers() {
        checkWave(false)
    }

    @Test
    @Config(qualifiers = "w392dp-h864dp-night-xxhdpi")
    fun launcherPreviewUsesNativeResolution() {
        checkWave(true)
    }

    private fun checkWave(previewAtNativeDensity: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val icon = requireNotNull(context.getDrawable(R.mipmap.ic_launcher)) as android.graphics.drawable.AdaptiveIconDrawable
        assertNotNull(icon.monochrome)
        val foreground = requireNotNull(icon.foreground)
        val backdrop = requireNotNull(icon.background)
        // 108 dp canvas, 72 dp mask and a 66 dp safe zone, sampled at 3 pixels per dp.
        val layer = Bitmap.createBitmap(324, 324, Bitmap.Config.ARGB_8888)
        try {
            foreground.setBounds(0, 0, 324, 324)
            foreground.draw(Canvas(layer))
            val peak = layer.getPixel(162, 162)
            assertTrue(android.graphics.Color.alpha(peak) > 240)
            assertTrue(android.graphics.Color.blue(peak) > android.graphics.Color.red(peak))
            val ink = android.graphics.Rect()
            for (y in 0 until 324) for (x in 0 until 324) {
                val alpha = android.graphics.Color.alpha(layer.getPixel(x, y))
                if ((x - 162) * (x - 162) + (y - 162) * (y - 162) > 99 * 99)
                    assertTrue("Foreground clipped at $x,$y", alpha < 128)
                if (alpha >= 128) ink.union(x, y, x + 1, y + 1)
            }
            // Measure visible pixels, not the transparent margins of the square source.
            // The mdpi resource is resampled to the same 324 px canvas.
            val tolerance = if (previewAtNativeDensity) 1f else 2f
            assertEquals("Wave horizontal centre: $ink", 162f, ink.exactCenterX(), tolerance)
            assertEquals("Wave vertical centre: $ink", 162f, ink.exactCenterY(), tolerance)
            assertTrue("Unexpected wave size: $ink", ink.width() in 154..163 && ink.height() in 122..131)
            if (!previewAtNativeDensity) return
            // The preview is 3 px/dp. An mdpi resource stretched to this size hides edge detail.
            assertEquals(480, context.resources.displayMetrics.densityDpi)
            val image = (foreground as android.graphics.drawable.InsetDrawable).drawable
                as android.graphics.drawable.BitmapDrawable
            val decoded = requireNotNull(image.bitmap)
            assertTrue("Wave was enlarged from " + decoded.width + " px", decoded.width >= image.bounds.width())
            assertTrue(decoded.height >= image.bounds.height())
            val preview = object : View(context) {
                override fun onDraw(canvas: Canvas) {
                    backgroundLayer(canvas, 12f, 108f)
                    backgroundLayer(canvas, 252f, 50f)
                }
                private fun backgroundLayer(canvas: Canvas, left: Float, radius: Float) {
                    canvas.save()
                    canvas.translate(left, 12f)
                    canvas.clipPath(android.graphics.Path().apply {
                        addRoundRect(0f, 0f, 216f, 216f, radius, radius, android.graphics.Path.Direction.CW)
                    })
                    canvas.translate(-54f, -54f)
                    backdrop.setBounds(0, 0, 324, 324)
                    backdrop.draw(canvas)
                    canvas.drawBitmap(layer, 0f, 0f, null)
                    canvas.restore()
                }
            }
            preview.layout(0, 0, 480, 240)
            saveImage(preview, "launcher-masks.png")
        } finally {
            layer.recycle()
        }
    }

    private fun descendants(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    private fun ready(app: MainActivity) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (app.ready) return
            Thread.sleep(6)
        }
        fail("The Castflow module did not open on a fresh profile")
    }

    private fun snapshot(root: View, filename: String) {
        if (System.getProperty("podcast.test.snapshots") == null) return
        shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
        assertTrue(root.width >= 380 && root.height >= 800)
        saveImage(root, filename)
    }

    private fun saveImage(root: View, filename: String) {
        val directory = System.getProperty("podcast.test.snapshots") ?: return
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        try {
            root.draw(Canvas(bitmap))
            File(directory, filename).outputStream().use {
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun label(root: View, text: String): TextView? = descendants(root).filterIsInstance<TextView>()
        .firstOrNull { it.text.toString() == text }

    class UpdateActivity : MainActivity() {
        val checks = AtomicInteger()
        val downloadsStarted = AtomicInteger()
        override fun downloadUpdate(apk: UpdateCheck.Apk, progress: (Int) -> Unit): File {
            downloadsStarted.incrementAndGet()
            progress(47)
            throw java.io.IOException("Synthetic failure")
        }
        @Volatile internal var response: (URL) -> ReleaseConnection = { error("Unexpected network request") }

        internal override fun checkForUpdates(version: String): UpdateCheck.Result {
            checks.incrementAndGet()
            return UpdateCheck.check(version, updatePreferences.includeBeta, response)
        }
    }

    private fun aboutFromToolbar(app: MainActivity): Dialog {
        val root = requireNotNull(app.findViewById<View>(android.R.id.content))
        if (descendants(root).none { it.contentDescription == "Проверить обновления" }) {
            assertTrue(descendants(root).first { it.contentDescription == "Настройки" }.performClick())
        }
        assertTrue(descendants(root).first { it.contentDescription == "Проверить обновления" }.performClick())
        return requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
    }

    private fun message(dialog: Dialog) =
        dialog.findViewById<TextView>(android.R.id.message)?.text.toString()

    private fun awaitStatus(test: () -> Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (test()) return
            Thread.sleep(6)
        }
        fail("The expected About status did not appear")
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun channelSwitchPersistsWithoutStartupChecksAndReplacesTheOldOffer() {
        val beta = "1.3.0-beta.2"
        fun settings(app: UpdateActivity): Switch {
            ready(app)
            val root = requireNotNull(app.findViewById<View>(android.R.id.content))
            assertTrue(descendants(root).first { it.contentDescription == "Настройки" }.performClick())
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(0, app.checks.get())
            return label(root, "Получать бета-версии") as Switch
        }
        fun latest() = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
        val releases = releaseList(releaseJson("0.3.0"), releaseJson(beta))
        val feed = """{"schemaVersion":1,"repository":"mishakov1c/cast-flow","releases":$releases}"""
        Robolectric.buildActivity(UpdateActivity::class.java).setup().use { c ->
            val app = c.get()
            app.response = { ReleaseConnection(it, feed) }
            val toggle = settings(app)
            assertFalse(toggle.isChecked)
            assertTrue(toggle.height >= Design(app).dp(48))
            val layout = requireNotNull(toggle.layout)
            assertTrue(layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) == 0)
            toggle.performClick()
            val dialog = latest()
            awaitStatus { message(dialog).contains("Доступно обновление $beta") }
            assertNotNull(label(requireNotNull(dialog.window).decorView, "Castflow 1.3.0-beta.1 · Бета-канал"))
            assertEquals(1, app.checks.get())
            assertEquals(0, app.downloadsStarted.get())
            dialog.dismiss()
        }
        Robolectric.buildActivity(UpdateActivity::class.java).setup().use { c ->
            val app = c.get()
            app.response = { ReleaseConnection(it, feed) }
            val toggle = settings(app)
            assertTrue(toggle.isChecked)
            val old = aboutFromToolbar(app)
            awaitStatus { message(old).contains("Доступно обновление $beta") }
            val staleButton = old.requireViewById<TextView>(android.R.id.button1)
            toggle.performClick()
            val fresh = latest()
            assertFalse(old.isShowing)
            assertFalse(UpdatePreferences(app).includeBeta)
            awaitStatus { message(fresh).contains("новее опубликованной") }
            assertEquals(View.GONE, fresh.requireViewById<View>(android.R.id.button1).visibility)
            staleButton.performClick()
            assertEquals(2, app.checks.get())
            assertEquals(0, app.downloadsStarted.get())
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    @Test fun oneTapChecksAndOnlyConfirmationStartsTheDownload() {
        val version = "1.3.0"
        Robolectric.buildActivity(UpdateActivity::class.java).setup().use { c ->
            val app = c.get()
            app.response = { url ->
                assertEquals(UpdateCheck.STATIC, url.toString())
                val releases = releaseList(releaseJson("0.2.0-beta.5"), releaseJson(version))
                ReleaseConnection(url, """{"schemaVersion":1,"repository":"mishakov1c/cast-flow","releases":$releases}""")
            }
            ready(app)
            assertEquals("Castflow", app.applicationInfo.loadLabel(app.packageManager).toString())
            val dialog = aboutFromToolbar(app)
            assertNotNull(label(requireNotNull(dialog.window).decorView, "Castflow 1.3.0-beta.1 · Стабильный канал"))
            val check = dialog.requireViewById<TextView>(android.R.id.button1)
            assertEquals(0, app.downloadsStarted.get())
            awaitStatus { check.text.toString() == "Скачать APK" }
            assertTrue(message(dialog).contains("Доступно обновление $version"))
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            val close = dialog.requireViewById<TextView>(android.R.id.button2)
            val root = requireNotNull(dialog.window).decorView
            val dp = Design(app)
            assertTrue(check.height >= dp.dp(48) && close.height >= dp.dp(48))
            assertEquals(close.top, check.top)
            assertTrue(check.left - close.right >= dp.dp(12))
            assertTrue(check.width < root.width / 2)
            saveImage(root, "update-available.png")
            assertEquals(1, app.checks.get())
            assertNull(shadowOf(app).nextStartedActivity)
            assertTrue(check.performClick())
            awaitStatus { check.text.toString() == "Повторить" }
            assertEquals(1, app.downloadsStarted.get())
            assertTrue(check.performClick())
            awaitStatus { app.downloadsStarted.get() == 2 }
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun quotaIsVisibleAndMissingApkKeepsTheInstallerBlocked() {
        val version = "1.3.0"
        Robolectric.buildActivity(UpdateActivity::class.java).setup().use { c ->
            val app = c.get()
            app.response = { ReleaseConnection(it, "", 429) }
            ready(app)
            val dialog = aboutFromToolbar(app)
            val button = dialog.requireViewById<TextView>(android.R.id.button1)
            awaitStatus { message(dialog).contains("ограничил число запросов") }
            assertEquals("Повторить", button.text.toString())
            assertNull(shadowOf(app).nextStartedActivity)
            app.response = { ReleaseConnection(it, releaseList(releaseJson(version, name = "source.zip"))) }
            assertTrue(button.performClick())
            awaitStatus { message(dialog).contains("нет проверяемого APK") }
            assertEquals("Повторить", button.text.toString())
            assertEquals(0, app.downloadsStarted.get())
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-night-mdpi")
    fun largeUpdateLabelsStackWithoutColliding() {
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            Robolectric.buildActivity(UpdateActivity::class.java).setup().use { c ->
                val app = c.get()
                app.response = { ReleaseConnection(it, releaseList(releaseJson("1.3.0"))) }
                ready(app)
                val dialog = aboutFromToolbar(app)
                val download = dialog.requireViewById<TextView>(android.R.id.button1)
                val close = dialog.requireViewById<TextView>(android.R.id.button2)
                awaitStatus { download.text.toString() == "Скачать APK" }
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                assertTrue(download.top - close.bottom >= Design(app).dp(12))
                assertTrue(download.width <= (download.parent as View).width)
                assertEquals(0, app.downloadsStarted.get())
                saveImage(requireNotNull(dialog.window).decorView, "update-large-font.png")
                assertTrue(close.performClick())
                assertEquals(0, app.downloadsStarted.get())
            }
        } finally {
            RuntimeEnvironment.setFontScale(1f)
        }
    }

    @Test fun closingAboutDropsAnInFlightResultAndDoesNotStartAnotherCheck() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        Robolectric.buildActivity(UpdateActivity::class.java).setup().use { c ->
            val app = c.get()
            app.response = {
                entered.countDown()
                try {
                    CountDownLatch(1).await(7, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                }
                ReleaseConnection(it, releaseList(releaseJson("1.3.0")))
            }
            ready(app)
            val dialog = aboutFromToolbar(app)
            val check = dialog.requireViewById<TextView>(android.R.id.button1)
            assertTrue(entered.await(4, TimeUnit.SECONDS))
            assertFalse(check.isEnabled)
            assertTrue(dialog.requireViewById<TextView>(android.R.id.button2).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(interrupted.await(4, TimeUnit.SECONDS))
            awaitStatus { !dialog.isShowing }
            app.updatePreferences.includeBeta = true
            app.response = { ReleaseConnection(it, releaseList(releaseJson("1.2.3"), releaseJson("1.3.0-beta.1"))) }
            val reopened = aboutFromToolbar(app)
            awaitStatus { message(reopened) == "Установлена последняя версия" }
            val window = requireNotNull(reopened.window)
            assertEquals(Gravity.CENTER, window.attributes.gravity and (Gravity.HORIZONTAL_GRAVITY_MASK or Gravity.VERTICAL_GRAVITY_MASK))
            assertEquals(View.GONE, reopened.requireViewById<View>(android.R.id.button1).visibility)
            assertNotNull(label(window.decorView, "Закрыть"))
            shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            assertTrue(window.decorView.width > 0 && window.decorView.height > 0)
            saveImage(window.decorView, "update-current.png")
            assertEquals(2, app.checks.get())
            assertNull(shadowOf(app).nextStartedActivity)
        }
    }

    private fun checkMiniPlayerTransitions(app: MainActivity, root: View) {
        val button = descendants(root).single { it.contentDescription == "Воспроизвести" }
        val mini = requireNotNull(button.parent).parent as View
        fun bounds(view: View) = Rect().also { assertTrue(view.getGlobalVisibleRect(it)) }
        fun layout() {
            app.changed(true)
            shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
        }
        layout()
        val ep = requireNotNull(app.player.episode)
        val title = requireNotNull(label(mini, ep.title))
        val captionText = app.getString(R.string.progress_line, PlayerPanel.clock(app.player.position), ep.show)
        val caption = requireNotNull(label(mini, captionText))
        val progress = descendants(mini).filterIsInstance<android.widget.ProgressBar>().single()
        val initial = listOf(mini, button, title, caption, progress).map(::bounds)
        fun check(action: String, waiting: Boolean = false) {
            layout()
            assertEquals(action, button.contentDescription)
            assertEquals(initial, listOf(mini, button, title, caption, progress).map(::bounds))
            assertEquals(ep.title, title.text.toString())
            assertEquals(captionText, caption.text.toString())
            assertEquals(waiting, progress.isIndeterminate)
            assertNull(label(mini, "Загрузка аудио…"))
        }
        app.player.loading = true
        check("Отменить запуск воспроизведения", waiting = true)
        assertEquals("pause", PlayerPanel.glyph(app.player))
        snapshot(root, "mini-loading.png")
        app.player.loading = false
        app.player.playing = true
        check("Пауза")
        assertEquals("pause", PlayerPanel.glyph(app.player))
        app.player.playing = false
        check("Воспроизвести")
        app.player.playing = true
        check("Пауза")
        app.player.playing = false
        val failure = "Не удалось воспроизвести выпуск. Проверьте подключение к сети."
        app.player.error = failure
        layout()
        assertNotNull(label(mini, failure))
        app.player.error = null
        check("Воспроизвести")
    }

    /** Hold the service acknowledgement so the first tap visibly stays pending. */
    class PendingPlaybackActivity : MainActivity() {
        var requested: android.content.Intent? = null
        override fun requestPlaybackService(intent: android.content.Intent): Boolean {
            requested = intent
            return true
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h720dp-night-mdpi")
    fun pendingPlaybackKeepsCaptionAndSecondTapCancelsStart() {
        val source = "https://example.invalid/pending.xml"
        val ep = Podcast.Episode(source, "Подкаст с длинным названием", "Длинное название выпуска, которое сокращается в мини-плеере",
            "https://example.invalid/pending.mp3", 7200, 1797235200000, "")
        Library(RuntimeEnvironment.getApplication()).use { store ->
            store.save(Podcast(source, ep.show, listOf(ep)), false)
            store.position(ep, 5_339_000)
        }
        Robolectric.buildActivity(PendingPlaybackActivity::class.java).setup().use { controller ->
            val app = controller.get()
            ready(app)
            app.section(true)
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            val root = requireNotNull(app.findViewById<View>(android.R.id.content))
            val button = descendants(root).single { it.contentDescription == "Воспроизвести" }
            val mini = requireNotNull(button.parent).parent as View
            val captionText = app.getString(R.string.progress_line, PlayerPanel.clock(app.player.position), ep.show)
            val caption = requireNotNull(label(mini, captionText))
            val title = requireNotNull(label(mini, ep.title))
            fun bounds(v: View) = Rect().also { assertTrue(v.getGlobalVisibleRect(it)) }
            val initial = listOf(mini, button, title, caption).map(::bounds)
            val position = app.player.position
            assertTrue(button.performClick())
            shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            assertTrue(app.playbackPending)
            assertEquals("pause", PlayerPanel.glyph(app.player, app.playbackPending))
            assertEquals("Отменить запуск воспроизведения", button.contentDescription)
            assertEquals(initial, listOf(mini, button, title, caption).map(::bounds))
            assertEquals(captionText, caption.text.toString())
            val ticket = requireNotNull(requireNotNull(app.requested).getStringExtra(EpisodePlaybackService.TICKET))
            assertTrue(button.performClick())
            shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            assertFalse(app.playbackPending)
            assertFalse(app.player.loading || app.player.playing)
            assertEquals(position, app.player.position)
            assertEquals("Воспроизвести", button.contentDescription)
            assertEquals("play", PlayerPanel.glyph(app.player, app.playbackPending))
            assertEquals(initial, listOf(mini, button, title, caption).map(::bounds))
            // The slow foreground service cannot revive the canceled request.
            assertNull(app.audio.take(ticket))
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h720dp-night-mdpi")
    fun episodeListArtworkTogglesPlaybackSeparatelyFromRowAndMenu() {
        val context = RuntimeEnvironment.getApplication()
        val source = "https://example.invalid/list-play.xml"
        val show = "Тестовый подкаст"
        val ep = Podcast.Episode(source, show, "Выпуск для прослушивания",
            "https://example.invalid/list-play.wav", 120, 1797235200000, "")
        val queued = Podcast.Episode(source, show, "Ещё загружается",
            "https://example.invalid/list-queued.wav", 90, 1796630400000, "")
        Library(context).use { store ->
            store.save(Podcast(source, show, listOf(ep, queued)), false)
            store.position(ep, 20_000)
        }
        val waveform = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()).putInt(38).put("WAVEfmt ".toByteArray()).putInt(16)
            putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            put("data".toByteArray()).putInt(2).putShort(0)
        }.array()
        val transport = Transport(Transport.Connector { url ->
            assertEquals(ep.audio, url.toString())
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = waveform.size.toLong()
                override fun getInputStream() = ByteArrayInputStream(waveform)
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        val downloads = EpisodeDownloads.get(context)
        assertTrue(downloads.enqueue(ep, transport))
        downloads.run(requireNotNull(downloads.next())) {}
        assertEquals(TransferMode.READY, downloads.view(ep).mode)
        assertTrue(downloads.enqueue(queued, transport))
        try {
            Robolectric.buildActivity(PendingPlaybackActivity::class.java).setup().use { controller ->
                val app = controller.get()
                ready(app)
                val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                for (shelf in listOf("feed", "subscription", "downloads")) {
                    when (shelf) {
                        "feed" -> app.section(true)
                        "subscription" -> { app.section(false); app.details(app.library.shows.getValue(source)) }
                        else -> app.downloaded()
                    }
                    shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                    val play = descendants(root).single { it.contentDescription == "Воспроизвести выпуск: " + ep.title }
                    val row = play.parent as ViewGroup
                    assertTrue(play.isClickable && play.width >= 48 && play.height >= 48)
                    val separate = descendants(row).single { it.contentDescription ==
                        (if (shelf == "downloads") "Удалить скачанное: " else "Действия выпуска: ") + ep.title }
                    assertEquals(listOf(play, separate), descendants(row).filter { it !== row && it.isClickable }.toList())
                    // Clicking the art/placeholder toggles the actual Activity's playback
                    // request, not its details route. The foreground service is held by the test.
                    assertTrue(play.performClick())
                    assertTrue(ep.same(app.player.episode) && app.playbackPending && app.preview == null)
                    assertEquals("Отменить запуск выпуска: " + ep.title, play.contentDescription)
                    val origin = context.getSharedPreferences("playback", android.content.Context.MODE_PRIVATE)
                        .getString("downloads-origin", "").orEmpty()
                    assertEquals(shelf == "downloads", origin in episodeKeys(ep))
                    val ticket = requireNotNull(requireNotNull(app.requested).getStringExtra(EpisodePlaybackService.TICKET))
                    assertNotNull(app.audio.take(ticket))
                    app.player.playing = true
                    app.changed(true)
                    assertEquals("Пауза выпуска: " + ep.title, play.contentDescription)
                    assertTrue(play.performClick())
                    assertFalse(app.player.playing || app.playbackPending)
                    assertEquals("Воспроизвести выпуск: " + ep.title, play.contentDescription)
                    assertTrue(row.performClick())
                    assertTrue(ep.same(app.preview) && !app.player.playing && !app.playbackPending)
                    app.goBack()
                    if (shelf == "downloads") {
                        val notReady = descendants(root).single { it.contentDescription == "Выпуск ещё не скачан: " + queued.title }
                        assertTrue(notReady.performClick())
                        assertTrue(ep.same(app.player.episode) && !app.playbackPending)
                    }
                }
            }
        } finally {
            downloads.cancel(queued)
            downloads.delete(ep)
        }
    }

    @Test fun downloadsAndTheFullPlayerFitOnATallPhone() {
        val context = RuntimeEnvironment.getApplication()
        val source = "https://example.invalid/city.xml"
        val show = "Город в наушниках"
        val first = Podcast.Episode(source, show, "Первый трамвай", "https://example.invalid/one.wav",
            1437, 1797235200000, "Небольшая прогулка по городу.")
        val second = Podcast.Episode(source, show, "Зачем городу тишина", "https://example.invalid/two.wav",
            1980, 1796630400000, "Где искать тишину в большом городе.")
        val frame = ByteBuffer.allocate(46).order(ByteOrder.LITTLE_ENDIAN)
        frame.put("RIFF".toByteArray()).putInt(38).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1)
        frame.putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16).put("data".toByteArray())
        frame.putInt(2).putShort(0)
        val fixture = Transport(Transport.Connector { url ->
            check(url.toString() == first.audio || url.toString() == second.audio)
            object : HttpURLConnection(url) {
                override fun getResponseCode() = 200
                override fun getContentType() = "audio/wav"
                override fun getContentLengthLong() = frame.array().size.toLong()
                override fun getInputStream() = ByteArrayInputStream(frame.array())
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
            }
        })
        Library(context).use { store ->
            store.save(Podcast(source, show, listOf(first, second)), false)
            store.position(first, 94_000)
        }
        val downloads = EpisodeDownloads.get(context)
        for (item in listOf(first, second)) {
            assertTrue(downloads.enqueue(item, fixture))
            downloads.run(requireNotNull(downloads.next())) {}
            assertEquals(TransferMode.READY, downloads.view(item).mode)
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val app = controller.get()
            ready(app)
            val root = requireNotNull(app.findViewById<View>(android.R.id.content))
            app.downloaded()
            assertNotNull(label(root, "Загрузки"))
            assertNotNull(label(root, "Скачанные выпуски · 2"))
            assertFalse(descendants(root).any { it.contentDescription?.startsWith("Действия выпуска: ") == true })
            assertFalse(descendants(root).any { it.contentDescription?.startsWith("Порядок загрузки: ") == true })
            val bins = descendants(root).filter { it.contentDescription?.startsWith("Удалить скачанное: ") == true }.toList()
            assertEquals(2, bins.size)
            val bin = bins.first { it.contentDescription == "Удалить скачанное: " + second.title }
            val row = bin.parent as ViewGroup
            assertTrue(row.isClickable && !row.isLongClickable)
            val playTarget = descendants(row).single { it.contentDescription == "Воспроизвести выпуск: " + second.title }
            assertEquals(listOf(playTarget, bin), descendants(row).filter { it !== row && it.isClickable }.toList())
            assertTrue(descendants(row).single { it is Design.Artwork }.parent === playTarget)
            assertTrue(descendants(root).none { it.contentDescription?.startsWith("Воспроизвести: ") == true })
            assertTrue(bin.performClick())
            val confirm = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(confirm.isShowing)
            assertNotNull(downloads.offline(second))
            assertTrue(confirm.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(downloads.offline(second))
            assertEquals(0, descendants(root).filterIsInstance<TextView>().count { it.text == "Скачано" })
            snapshot(root, "07-downloads-tall.png")
            val active = app.player.episode
            val position = app.player.position
            assertTrue(row.performClick())
            assertTrue(second.same(app.preview))
            assertTrue(app.player.episode === active && app.player.position == position && !app.player.playing)
            assertNotNull(label(root, second.description))
            assertTrue(descendants(root).none { it.contentDescription?.startsWith("Удалить скачанное") == true })
            assertTrue(descendants(root).single { it.contentDescription == "Назад" }.performClick())
            assertTrue(app.offlineShelf && app.preview == null && app.player.episode === active)
            checkMiniPlayerTransitions(app, root)

            assertTrue(first.same(app.player.episode))
            app.player.setSpeed(14)
            app.fullPlayer()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertNotNull(label(root, "1,4×"))
            val actions = listOf("Загрузка выпуска. Скачано", "Скорость воспроизведения: 1,4×", "Описание выпуска")
            for (action in actions) {
                val target = descendants(root).first { it.contentDescription == action }
                val bounds = Rect()
                assertTrue("$action should be visible and tappable", target.isClickable && target.height >= 48 &&
                    target.getGlobalVisibleRect(bounds) && bounds.height() == target.height)
            }
            snapshot(root, "08-player-tall.png")
            app.downloaded()
            assertTrue(descendants(root).first { it.contentDescription == "Удалить скачанное: " + second.title }.performClick())
            val removal = ShadowAlertDialog.getLatestAlertDialog()
            assertTrue(removal.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(downloads.offline(second))
            assertNotNull(downloads.offline(first))
            assertTrue(app.library.feed.any { it.same(second) })
            app.section(true)
            assertEquals(1, descendants(root).count { it.contentDescription == "Скачано" })
            assertEquals(1, descendants(root).count { it.contentDescription == "Доступно для скачивания" })
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            assertEpisodeMarker(root, first.title, "23:57", "Скачано")
            assertEpisodeMarker(root, second.title, "33:00", "Доступно для скачивания")
            saveImage(root, "feed-status-both.png")
            assertTrue(descendants(root).single { it.contentDescription == "Действия выпуска: " + first.title }.performClick())
            val menu = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
            val actionsMenu = descendants(requireNotNull(menu.window).decorView)
            assertTrue(actionsMenu.none { it.contentDescription?.toString().orEmpty() in setOf("Описание выпуска", "Скачать",
                "Удалить скачанное", "Очистить загрузку") })
            assertTrue(actionsMenu.single { it.contentDescription == EpisodeShare.LABEL }.isClickable)
            assertTrue(actionsMenu.single { it.contentDescription == "Отметить прослушанным" }.isClickable)
            menu.dismiss()
            app.section(false)
            app.details(app.library.shows.getValue(source))
            shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
            assertEpisodeMarker(root, first.title, "23:57", "Скачано")
            assertEpisodeMarker(root, second.title, "33:00", "Доступно для скачивания")
            saveImage(root, "podcast-status-both.png")
        }
    }

    private fun assertEpisodeMarker(root: View, title: String, text: String, status: String) {
        val menu = descendants(root).single { it.contentDescription == "Действия выпуска: $title" }
        val row = menu.parent as ViewGroup
        val play = descendants(row).single { it.contentDescription == "Воспроизвести выпуск: $title" }
        assertEquals(listOf(play, menu), descendants(row).filter { it !== row && it.isClickable }.toList())
        val marker = descendants(row).single { it.contentDescription == status }
        val duration = requireNotNull(label(row, text))
        val d = Design(root.context)
        fun bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
            row.offsetDescendantRectToMyCoords(view, this)
        }
        val time = bounds(duration)
        val icon = bounds(marker)
        assertTrue(row.isClickable && row.isFocusable && menu.isClickable && !marker.isClickable)
        assertTrue(row.height >= d.dp(48) && menu.width >= d.dp(48) && menu.height >= d.dp(48))
        assertTrue(play.width >= d.dp(48) && play.height >= d.dp(48) && play.right <= menu.left)
        assertEquals(1, duration.lineCount)
        assertEquals(0, requireNotNull(duration.layout).getEllipsisCount(0))
        assertEquals(d.dp(6), icon.left - time.right)
        assertTrue(kotlin.math.abs(icon.centerY() - time.centerY()) <= 1)
        assertTrue(icon.width() == d.dp(18) && icon.height() == d.dp(18))
        assertTrue(icon.right <= menu.left && icon.bottom <= row.height - d.dp(10))
    }

    @Test
    @Config(qualifiers = "w320dp-h720dp-night-mdpi")
    fun largeFeedTextWrapsTheDurationTogetherWithItsStatus() {
        RuntimeEnvironment.setFontScale(1.8f)
        try {
            val source = "https://example.invalid/stories.xml"
            val show = "Город в наушниках"
            val date = java.time.LocalDate.of(2024, 9, 28)
            val published = date.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val longEpisode = Podcast.Episode(source, show, "Длинный выпуск", "$source/1.mp3", 9498, published)
            val noDate = Podcast.Episode(source, show, "Без даты", "$source/2.mp3", 604, 0)
            val noLength = Podcast.Episode(source, show, "Без длительности", "$source/3.mp3", 0, published)
            Library(RuntimeEnvironment.getApplication()).use {
                it.save(Podcast(source, show, listOf(longEpisode, noDate, noLength)), false)
            }
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val app = controller.get()
                ready(app)
                app.section(true)
                shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
                val root = requireNotNull(app.findViewById<View>(android.R.id.content))
                val status = "Доступно для скачивания"
                assertEpisodeMarker(root, longEpisode.title, "2:38:18", status)
                assertEpisodeMarker(root, noDate.title, "10:04", status)
                val day = java.time.format.DateTimeFormatter.ofPattern("d MMM", java.util.Locale.forLanguageTag("ru")).format(date)
                assertEpisodeMarker(root, noLength.title, day, status)
                val duration = requireNotNull(label(root, "2:38:18"))
                val row = descendants(root).single { it.contentDescription == "Действия выпуска: " + longEpisode.title }.parent as View
                val stamp = requireNotNull(label(row, day))
                fun top(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[1]
                assertTrue(top(stamp) + stamp.height <= top(duration))
                fun checkTabs(selected: String) {
                    for (name in listOf("Подписки", "Лента", "Загрузки", "Каталог")) {
                        val tab = descendants(root).single { it.contentDescription == name }
                        assertTrue(tab.isClickable && tab.isFocusable)
                        assertEquals(name == selected, tab.isSelected)
                        assertTrue(tab.width >= Design(app).dp(48) && tab.height >= Design(app).dp(48))
                        val caption = requireNotNull(label(tab, name))
                        assertTrue("Four tabs must keep full text at large font", caption.lineCount in 1..2)
                        val tabLayout = requireNotNull(caption.layout)
                        assertTrue((0 until tabLayout.lineCount).all { tabLayout.getEllipsisCount(it) == 0 })
                        assertEquals(caption.text.length, tabLayout.getLineEnd(tabLayout.lineCount - 1))
                        assertTrue(caption.left >= 0 && caption.right <= tab.width)
                        assertEquals(Design(app).label(name, 13, Design(app).text).textSize, caption.textSize, 0.01f)
                    }
                }
                checkTabs("Лента")
                fun checkLargeSearch(shot: String) {
                    val lens = descendants(root).single { it.contentDescription == "Поиск по выпускам" }
                    assertTrue(lens.isFocusable && lens.isClickable && lens.performClick())
                    shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
                    val field = descendants(root).filterIsInstance<android.widget.EditText>().single()
                    assertTrue(field.hasFocus() && field.height >= Design(app).dp(48))
                    assertTrue(field.paint.measureText(field.hint.toString()) <= field.width)
                    saveImage(root, shot)
                    app.goBack()
                    shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
                    assertTrue(descendants(root).none { it is android.widget.EditText })
                }
                saveImage(root, "feed-status-large.png")
                checkLargeSearch("feed-search-large.png")
                assertTrue(app.timeline)

                val other = app.library.feed.first { !it.same(app.player.episode) }
                val previous = app.player.episode
                assertTrue(descendants(root).single {
                    it.contentDescription == "Действия выпуска: " + other.title
                }.performClick())
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                val menu = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
                val surface = requireNotNull(menu.window).decorView
                val actions = descendants(surface).filter { it.isClickable && it.contentDescription != null }.toList()
                assertTrue(actions.none { it.contentDescription == "Описание выпуска" })
                for (name in listOf("Скачать", EpisodeShare.LABEL, "Отметить прослушанным")) {
                    val action = actions.single { it.contentDescription == name }
                    assertTrue(action.height >= Design(app).dp(48))
                    assertTrue(requireNotNull(label(action, name)).layout.let { layout ->
                        layout != null && (0 until layout.lineCount).all { layout.getEllipsisCount(it) == 0 }
                    })
                }
                saveImage(surface, "feed-menu-large.png")
                assertTrue(actions.single { it.contentDescription == "Закрыть" }.performClick())
                assertTrue(row.performClick())
                shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
                assertTrue(longEpisode.same(app.preview))
                assertNotNull(label(root, "Автор не добавил описание к выпуску."))
                assertTrue(descendants(root).filterIsInstance<TextView>().any {
                    it.text.contains("28 сентября 2024") && it.text.contains("2:38:18")
                })
                for (name in listOf("Воспроизвести: " + longEpisode.title, EpisodeShare.LABEL)) {
                    val control = descendants(root).single { it.contentDescription == name }
                    assertTrue(control.isClickable && control.height >= Design(app).dp(48))
                }
                saveImage(root, "episode-details-large.png")
                app.goBack()
                assertTrue(app.timeline && app.preview == null)
                assertTrue(app.player.episode === previous && !app.player.playing && !app.player.loading)
                app.section(false)
                app.details(app.library.shows.getValue(source))
                shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
                checkTabs("Подписки")
                assertEpisodeMarker(root, longEpisode.title, "2:38:18", status)
                assertEpisodeMarker(root, noDate.title, "10:04", status)
                assertEpisodeMarker(root, noLength.title, day, status)
                saveImage(root, "podcast-status-large.png")
                checkLargeSearch("podcast-search-large.png")
                assertEquals(source, app.channel)
                app.downloaded()
                shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
                checkTabs("Загрузки")
            }
        } finally { RuntimeEnvironment.setFontScale(1f) }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun compactCoverReservesBothTouchTargetsAndUsesThePlaybackSpeed() {
        val context = RuntimeEnvironment.getApplication()
        val ep = Podcast.Episode(Samples.FEED, "Город в наушниках", "Первый трамвай. Как просыпается город",
            Samples.TRACK, 1437, 4, "Утро в депо.")
        Library(context).use {
            it.save(Podcast(Samples.FEED, ep.show, listOf(ep)), false)
            it.position(ep, 12_000)
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val app = c.get()
            ready(app)
            app.player.setSpeed(14)
            app.fullPlayer()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            val root = app.requireViewById<View>(android.R.id.content)
            val cover = descendants(root).filterIsInstance<Design.Artwork>().single()
            assertEquals(cover.width, cover.height)
            assertTrue(cover.width in 84..300)
            val speed = descendants(root).first { it.contentDescription == "Скорость воспроизведения: 1,4×" }
            val about = descendants(root).first { it.contentDescription == "Описание выпуска" }
            val bounds = Rect()
            for (action in listOf(speed, about)) {
                assertTrue(action.getGlobalVisibleRect(bounds))
                assertEquals(48, bounds.height())
                assertEquals(34, (action as ViewGroup).getChildAt(0).height)
                assertTrue(action.width < 150)
            }
            assertTrue(speed.performClick())
            val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog()
            val controls = requireNotNull(sheet.window).decorView
            assertEquals(android.view.Gravity.BOTTOM, requireNotNull(sheet.window).attributes.gravity and
                android.view.Gravity.VERTICAL_GRAVITY_MASK)
            fun change(label: String) = descendants(controls).first { it.contentDescription == label }.performClick()
            assertTrue(change("Быстрее"))
            assertEquals(15, app.player.speedTenths)
            assertTrue(requireNotNull(label(controls, "2,5×")).performClick())
            assertEquals(25, app.player.speedTenths)
            assertFalse(descendants(controls).first { it.contentDescription == "Быстрее" }.isEnabled)
            assertTrue(change("Медленнее"))
            assertEquals(24, app.player.speedTenths)
            assertTrue(requireNotNull(label(controls, "Готово")).performClick())
            assertNotNull(label(root, "2,4×"))
            assertTrue(about.performClick())
            val description = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(label(requireNotNull(description.window).decorView, ep.description))
            description.dismiss()
            app.goBack()
            assertFalse(app.expanded)
            assertTrue(ep.same(app.player.episode))
            assertEquals(24, app.player.speedTenths)
        }
    }

    @Test
    @Config(qualifiers = "w640dp-h360dp-land-mdpi")
    fun landscapeCoverUsesTheSpaceBesideLongTitles() {
        val ep = Podcast.Episode(Samples.FEED, "Город в наушниках", "Длинный заголовок выпуска ".repeat(8),
            Samples.TRACK, 1437, 4, "Описание")
        Library(RuntimeEnvironment.getApplication()).use {
            it.save(Podcast(Samples.FEED, ep.show, listOf(ep)), false)
            it.position(ep, 12_000)
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val app = c.get()
            ready(app)
            app.fullPlayer()
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
            val root = app.requireViewById<View>(android.R.id.content)
            val cover = descendants(root).filterIsInstance<Design.Artwork>().single()
            val title = requireNotNull(label(root, ep.title))
            val artRect = Rect()
            val textRect = Rect()
            assertTrue(cover.getGlobalVisibleRect(artRect))
            assertTrue(title.getGlobalVisibleRect(textRect))
            assertTrue(artRect.right <= textRect.left)
            assertEquals(cover.width, cover.height)
            val about = descendants(root).first { it.contentDescription == "Описание выпуска" }
            val bounds = Rect()
            assertTrue(about.getGlobalVisibleRect(bounds))
            assertEquals(about.height, bounds.height())
            assertTrue(about.performClick())
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            assertNotNull(label(requireNotNull(dialog.window).decorView, ep.title))
            dialog.dismiss()
        }
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun narrowSubscriptionHeaderFitsBesideAllThreeActions() {
        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val app = controller.get()
            ready(app)
            shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
            val root = requireNotNull(app.findViewById<View>(android.R.id.content))
            val title = requireNotNull(label(root, "Мои подписки"))
            assertTrue(title.lineCount > 0)
            for (i in 0 until title.lineCount) assertEquals(0, requireNotNull(title.layout).getEllipsisCount(i))
            val controls = listOf("Поиск в подписках", "Добавить подкаст", "Настройки").map { action ->
                descendants(root).single { it.contentDescription == action }
            }
            fun bounds(view: View) = Rect().also { assertTrue(view.getGlobalVisibleRect(it)) }
            val areas = (listOf(title) + controls).map(::bounds)
            assertTrue(areas.zipWithNext().all { (left, right) -> left.right <= right.left })
            assertNotNull(label(root, "Подписки"))
            saveImage(root, "subscriptions-narrow.png")
        }
    }

    @Test fun compactRoutesUseLiveUiWithLocalSearchAndPersistedGrid() {
        val context = RuntimeEnvironment.getApplication()
        Library(context).use { store ->
            listOf("Альфа", "Январь", "Горящий автобус и длинное название подкаста").forEachIndexed { i, title ->
                val source = "https://example.invalid/feed$i.xml"
                store.save(Podcast(source, title, listOf(
                    Podcast.Episode(source, title, "Длинное название выпуска номер ${i + 1}", "https://example.invalid/a$i.mp3", 210,
                        1_768_000_000_000L + i * 86_400_000),
                )), false)
            }
        }
        Robolectric.buildActivity(MainActivity::class.java).setup().use { c ->
            val app = c.get()
            ready(app)
            val root = requireNotNull(app.findViewById<View>(android.R.id.content))
            fun click(name: String) = assertTrue(descendants(root).first { it.contentDescription == name }.performClick())
            snapshot(root, "compact-subscriptions.png")
            click("Сетка")
            snapshot(root, "compact-grid.png")
            val covers = descendants(root).filterIsInstance<Design.Artwork>().toList()
            assertEquals(3, covers.size)
            assertEquals(1, covers.map { IntArray(2).also(it::getLocationOnScreen)[1] }.distinct().size)
            assertEquals(1, requireNotNull(label(root, "Январь")).lineCount)
            assertEquals(2, requireNotNull(label(root, "Горящий автобус и длинное название подкаста")).lineCount)
            fun editors() = descendants(root).filterIsInstance<android.widget.EditText>()
            fun settle() = shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)
            fun rowY() = IntArray(2).also { requireNotNull(label(root, "Январь")).getLocationOnScreen(it) }[1]
            settle()
            val initialY = rowY()
            assertFalse(editors().any())
            val lens = descendants(root).single { it.contentDescription == "Поиск в подписках" }
            assertTrue(lens.width >= Design(app).dp(48) && lens.height >= Design(app).dp(48))
            assertTrue(lens.performClick())
            settle()
            assertEquals(initialY, rowY())
            val field = editors().single()
            assertTrue(field.hasFocus())
            snapshot(root, "compact-search.png")
            field.setText("Январь")
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(label(root, "Январь"))
            assertNull(label(root, "Альфа"))
            click("Январь")
            assertNotNull(label(root, "Выпуски"))
            fun checkEpisodeSearch() {
                settle()
                val d = Design(app)
                assertNull(label(root, "Все"))
                assertNull(label(root, "Новые"))
                assertFalse(descendants(root).any { it.contentDescription == "Все" || it.contentDescription == "Новые" })
                assertTrue(descendants(root).any { it.contentDescription == "Доступно для скачивания" })
                assertFalse(editors().any())
                val search = descendants(root).single { it.contentDescription == "Поиск по выпускам" }
                assertTrue(search.isFocusable && search.width >= d.dp(48) && search.height >= d.dp(48))
                assertTrue(search.performClick())
                settle()
                val query = editors().single()
                assertTrue(query.hasFocus())
                assertEquals("Поиск по выпускам", query.hint.toString())
                assertTrue(query.height >= d.dp(48))
                val bar = query.parent as View
                bar.background.setBounds(0, 0, bar.width, bar.height)
                assertEquals(d.dp(34), (bar.background as android.graphics.drawable.InsetDrawable).drawable!!.bounds.height())
                query.setText("нет совпадений")
                assertNotNull(label(root, "Выпуски не найдены."))
                if (!app.timeline) {
                    val sort = descendants(root).first { it.contentDescription == "Сортировка выпусков по дате. Сначала новые" }
                    assertTrue(sort.width >= d.dp(48) && sort.height >= d.dp(48))
                    assertTrue(sort.performClick())
                    settle()
                    click("Сортировка выпусков по дате. Сначала старые")
                    settle()
                }
                assertEquals("нет совпадений", editors().single().text.toString())
                click("Очистить поиск")
                settle()
                assertTrue(editors().single().text.isEmpty())
                assertNull(label(root, "Выпуски не найдены."))
                editors().single().setText("номер 2")
                val entry = descendants(root).single { it.contentDescription?.startsWith("Действия выпуска: ") == true }
                val current = app.player.episode
                assertTrue((entry.parent as View).performClick())
                assertTrue(app.preview?.title?.endsWith("номер 2") == true && app.player.episode === current)
                app.goBack()
                settle()
                assertEquals("номер 2", editors().single().text.toString())
                app.goBack()
                settle()
                assertFalse(editors().any())
                assertTrue(descendants(root).any { it.contentDescription == "Поиск по выпускам" })
            }
            assertEquals(1, descendants(root).filterIsInstance<TextView>().count { it.text.toString() == "Январь" })
            checkEpisodeSearch()
            assertTrue(descendants(root).any { it.contentDescription == "Сортировка выпусков по дате. Сначала новые" })
            settle()
            val scale = Design(app)
            val channel = requireNotNull(label(root, "Январь"))
            val description = requireNotNull(label(root, "Описание подкаста"))
            val heading = requireNotNull(label(root, "Выпуски"))
            fun top(view: View) = IntArray(2).also { view.getLocationOnScreen(it) }[1]
            val back = descendants(root).first { it.contentDescription == "Назад" }
            assertTrue(top(channel) in top(back)..(top(back) + back.height))
            assertTrue(top(heading) in top(description)..(top(description) + description.height))
            assertTrue(descendants(root).none { it.contentDescription?.startsWith("Воспроизвести: ") == true })
            val menu = descendants(root).first { it.contentDescription?.startsWith("Действия выпуска: ") == true }
            val episodeRow = menu.parent as View
            assertEquals(scale.dp(12), episodeRow.paddingTop)
            assertEquals(scale.dp(12), episodeRow.paddingBottom)
            assertTrue(description.height >= scale.dp(48))
            snapshot(root, "compact-podcast.png")
            click("Лента")
            checkEpisodeSearch()
            assertEquals(21f, requireNotNull(label(root, "Лента")).textSize, 0.1f)
            snapshot(root, "compact-feed.png")
            assertNotNull(label(root, "Длинное название выпуска номер 1"))
            click("Загрузки")
            assertNotNull(label(root, "Пока нет загрузок"))
            snapshot(root, "compact-downloads.png")
            click("Настройки")
            assertNotNull(label(root, "Экспорт OPML"))
            snapshot(root, "compact-settings.png")
            app.goBack()
            click("Подписки")
            assertEquals("Январь", editors().single().text.toString())
            click("Список")
            assertEquals("Январь", editors().single().text.toString())
            assertNull(label(root, "Альфа"))
            click("Закрыть поиск")
            settle()
            assertFalse(editors().any())
            assertNotNull(label(root, "Альфа"))
            click("Поиск в подписках")
            settle()
            assertTrue(editors().single().text.isEmpty())
            editors().single().setText("Нет такого подкаста")
            assertNotNull(label(root, "Подписки не найдены."))
            app.goBack()
            settle()
            assertFalse(app.isFinishing)
            assertFalse(editors().any())
            assertNotNull(label(root, "Январь"))
            val add = descendants(root).first { it.contentDescription == "Добавить подкаст" }
            assertEquals(Design(app).dp(48), add.layoutParams.width)
            assertEquals(Design(app).dp(48), add.layoutParams.height)
            click("Добавить подкаст")
            val dialog = requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog())
            val sheet = requireNotNull(dialog.window).decorView
            assertNotNull(label(sheet, "Ссылка на RSS"))
            assertNotNull(label(sheet, "Импорт OPML"))
            dialog.dismiss()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(app.adding)
        }
    }
}
