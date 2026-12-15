// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** Network work starts only in response to explicit user actions. */
open class MainActivity : Activity(), Playback.Listener {
    private companion object {
        const val RELEASES = "https://github.com/mishakov1c/cast-flow/releases"
    }

    private val requests = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())
    private val operation = AtomicInteger()
    private var feedRequest: Future<*>? = null
    private val store get() = audio.store
    private val disk get() = audio.disk
    private lateinit var transport: Transport
    private lateinit var artwork: ArtworkLoader
    internal lateinit var audio: PlaybackRuntime
        private set
    private lateinit var screen: Screen
    private lateinit var opml: OpmlUi
    internal var newOnly = false
        private set
    internal lateinit var downloads: EpisodeDownloads
        private set
    private val transferChanged: (String, Boolean) -> Unit = { id, structural ->
        if (!disposed && visible && ready) screen.bindDownload(id, structural)
    }
    private var disposed = false
    private var visible = false
    private var saving = false
    private var progressWarning = false
    @JvmField var library = Library.State()
    val player: Playback get() = audio.player
    internal val playbackPending: Boolean get() = audio.pending
    @JvmField var channel: String? = null
    @JvmField var ready = false
    var timeline = false
        private set
    var offlineShelf = false
        private set
    var adding = false
        private set
    var expanded = false
        private set
    var fetching = false
        private set

    protected open fun createTransport() = Transport()

    /** Injectable only by local tests; regular UI always requests Android's actual service. */
    protected open fun requestPlaybackService(intent: Intent): Boolean = startForegroundService(intent) != null

    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        volumeControlStream = AudioManager.STREAM_MUSIC
        val design = Design(this)
        val surface = FrameLayout(this)
        surface.setBackgroundColor(design.bg)
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            surface.setOnApplyWindowInsetsListener { view, insets ->
                val edges = insets.getInsets(WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                view.setPadding(edges.left, edges.top, edges.right, edges.bottom)
                insets
            }
        }
        val shell = design.box(false)
        surface.addView(shell, FrameLayout.LayoutParams(Design.ALL, Design.ALL, Gravity.CENTER_HORIZONTAL))
        shell.addOnLayoutChangeListener { view, left, _, right, _, _, _, _, _ ->
            val side = maxOf(0, (right - left - design.dp(680)) / 2)
            if (view.paddingLeft != side) view.setPadding(side, 0, side, 0)
        }
        setContentView(surface)
        if (!design.dark && Build.VERSION.SDK_INT >= 30) {
            val flags = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            window.insetsController?.setSystemBarsAppearance(flags, flags)
        } else if (!design.dark && Build.VERSION.SDK_INT >= 27) {
            val decor = window.decorView
            decor.systemUiVisibility = decor.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        } else if (Build.VERSION.SDK_INT == 26) {
            window.navigationBarColor = Color.BLACK
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::goBack)
        }

        audio = PlaybackRuntime.get(this)
        transport = createTransport()
        artwork = ArtworkLoader(this, transport)
        downloads = EpisodeDownloads.get(this)
        screen = Screen(this, shell, design)
        opml = OpmlUi(this, store, disk) { updated ->
            replaceLibrary(updated)
            if (ready) screen.refreshEpisodes()
        }
        newOnly = getSharedPreferences("episodes", MODE_PRIVATE).getBoolean("new-only", false)
        screen.loading()
        audio.watch(this, ::positionWriteFailed, ::listenedChanged)
        disk.execute {
            try {
                val current = store.load()
                downloads.prune(current.feed)
                post {
                    ready = true
                    replaceLibrary(current)
                    // Restore selection, never playback or a network request.
                    audio.restore(current)
                    screen.show(0)
                }
            } catch (_: RuntimeException) {
                post { screen.storageError(::recreate) }
            }
        }
    }

    private fun post(action: () -> Unit) {
        ui.post { if (!disposed) action() }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        artwork.visible = true
        downloads.addListener(transferChanged)
        if (ready) {
            screen.bindDownload("", true)
            screen.bindPlayer(true)
        }
    }

    override fun onStop() {
        visible = false
        artwork.visible = false
        downloads.removeListener(transferChanged)
        super.onStop()
    }

    override fun onDestroy() {
        disposed = true
        artwork.close()
        cancel()
        audio.unwatch(this)
        requests.shutdownNow()
        super.onDestroy()
    }

    // API 26–32 still dispatch the legacy method. API 33+ uses the callback above.
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (Build.VERSION.SDK_INT < 33) goBack() else super.onBackPressed()
    }

    fun goBack() {
        when {
            saving -> return
            fetching -> {
                cancel()
                screen.busy(false)
            }
            expanded -> {
                expanded = false
                screen.restore()
            }
            adding -> {
                adding = false
                dismissKeyboard()
                screen.restore()
            }
            channel != null -> {
                channel = null
                screen.restore()
            }
            timeline || offlineShelf -> section(false)
            else -> finish()
        }
    }

    private fun dismissKeyboard() {
        val view = currentFocus ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun section(feed: Boolean) = openShelf(feed, false)

    fun downloaded() = openShelf(false, true)

    private fun openShelf(feed: Boolean, offline: Boolean) {
        if (!ready || fetching || saving) return
        dismissKeyboard()
        timeline = feed
        offlineShelf = offline
        expanded = false
        adding = false
        channel = null
        screen.reset()
    }

    fun details(show: Podcast) {
        if (fetching || saving) return
        screen.remember()
        channel = show.source
        screen.show(0)
    }

    fun addScreen() {
        if (fetching || saving) return
        screen.remember()
        adding = true
        screen.show(0)
    }

    fun fullPlayer() {
        if (player.episode == null || fetching || saving) return
        dismissKeyboard()
        screen.remember()
        expanded = true
        screen.show(0)
    }

    fun request(value: String, refresh: Boolean) {
        if (saving) return
        if (fetching) {
            cancel()
            screen.busy(false)
            return
        }
        val address = try {
            Link.https(value)
        } catch (_: Problem) {
            screen.warning(Problem.LINK)
            return
        }
        if (!refresh && library.shows.containsKey(address)) {
            screen.warning(Problem.DUPLICATE)
            return
        }
        dismissKeyboard()
        val id = operation.incrementAndGet()
        fetching = true
        screen.busy(true)
        feedRequest = requests.submit {
            try {
                val next = transport.feed(address)
                post { if (operation.get() == id) commitFeed(id, next, refresh) }
            } catch (e: Exception) {
                failure(id, Problem.message(e, Problem.OFFLINE))
            }
        }
    }

    private fun commitFeed(id: Int, next: Podcast, refresh: Boolean) {
        saving = true
        val playingEpisode = player.episode
        disk.execute {
            try {
                store.save(next, refresh) { downloads.retain(it) || it.same(playingEpisode) }
                val updated = store.load()
                post {
                    saving = false
                    fetching = false
                    replaceLibrary(updated)
                    adding = false
                    channel = next.source
                    screen.reset()
                    if (refresh) toast("Выпуски обновлены")
                }
            } catch (e: Exception) {
                failure(id, Problem.message(e, Problem.DB))
            }
        }
    }

    private fun failure(id: Int, message: String) = post {
        if (operation.get() == id) {
            saving = false
            fetching = false
            screen.busy(false)
            screen.warning(message)
        }
    }

    private fun cancel() {
        operation.incrementAndGet()
        feedRequest?.cancel(true)
        fetching = false
    }

    fun unsubscribe(show: Podcast) {
        if (fetching || saving) return
        AlertDialog.Builder(this).setTitle("Удалить подписку?")
            .setMessage("«" + show.title + "», скачанные выпуски и позиции исчезнут с этого устройства.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                saving = true
                if (player.episode?.source == show.source) audio.select(null, 0)
                disk.execute {
                    try {
                        store.remove(show.source)
                        for (episode in show.episodes) runCatching {
                            downloads.delete(episode)
                            audio.order.forget(episode)
                        }
                        val next = store.load()
                        post {
                            replaceLibrary(next)
                            saving = false
                            section(false)
                        }
                    } catch (_: RuntimeException) {
                        post {
                            saving = false
                            screen.warning("Не удалось удалить подписку.")
                        }
                    }
                }
            }.show()
    }

    @JvmOverloads
    fun play(episode: Podcast.Episode, fromDownloads: Boolean = false) {
        if (!visible || saving) return
        val following = fromDownloads && downloads.offline(episode) != null
        if (!episode.same(player.episode)) audio.select(episode, library.position(episode), downloaded = following)
        else if (!audio.playingOrLoading && !playbackPending) audio.setOrigin(following)
        togglePlayback()
    }

    private fun replaceLibrary(state: Library.State) {
        library = state
        audio.updateLibrary(state)
    }

    internal fun chooseNewOnly(value: Boolean) {
        if (newOnly == value || !ready) return
        newOnly = value
        getSharedPreferences("episodes", MODE_PRIVATE).edit().putBoolean("new-only", value).apply()
        screen.refreshEpisodes()
    }

    internal fun showOpml() {
        if (visible && ready && !saving && !fetching) opml.show()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        opml.onActivityResult(requestCode, resultCode, data)
    }

    private fun listenedChanged(episode: Podcast.Episode, listened: Boolean) {
        val key = episodeKey(episode)
        if (listened) library.listened.add(key) else library.listened.remove(key)
        if (!disposed && visible && ready && !fetching && !saving && !adding) screen.refreshEpisodes()
    }

    internal fun orderedDownloads(items: List<Podcast.Episode>): List<Podcast.Episode> {
        val ready = audio.readyDownloads(items)
        val present = ready.mapTo(hashSetOf(), ::episodeKey)
        return audio.order.ordered(ready) + items.filter { episodeKey(it) !in present }
    }

    internal fun reorderDownloads(from: String, to: String) {
        if (!visible || !ready || saving || !offlineShelf) return
        val next = audio.order.move(audio.readyDownloads(library.feed), from, to) ?: return
        saving = true
        disk.execute {
            val stored = runCatching { audio.order.replace(next) }.getOrDefault(false)
            post {
                saving = false
                if (stored) screen.refreshEpisodes()
                else toast("Не удалось сохранить порядок загрузок.")
            }
        }
    }

    internal fun chooseDownloadPosition(episode: Podcast.Episode) {
        if (!visible || saving || !offlineShelf) return
        val ordered = audio.order.ordered(audio.readyDownloads(library.feed))
        val position = ordered.indexOfFirst { it.same(episode) }
        if (position < 0 || ordered.size < 2) return
        val moves = listOf("Выше" to ordered.getOrNull(position - 1), "Ниже" to ordered.getOrNull(position + 1))
            .filter { it.second != null }
        AlertDialog.Builder(this).setTitle("Порядок: " + episode.title)
            .setItems(moves.map { it.first }.toTypedArray()) { _, i ->
                moves[i].second?.let { reorderDownloads(episodeKey(episode), episodeKey(it)) }
            }.setNegativeButton("Отмена", null).show()
    }


    internal fun togglePlayback() {
        if (visible && ready && !saving) audio.toggle(transport, ::requestPlaybackService)
    }

    internal fun seekPlayback(positionMs: Long) { audio.seek(positionMs) }

    internal fun episodeActions(episode: Podcast.Episode) {
        if (!visible || saving) return
        val view = downloads.view(episode)
        val operation = when (view.mode) {
            TransferMode.NONE -> "Скачать"
            TransferMode.QUEUED, TransferMode.DOWNLOADING -> "Отменить загрузку"
            TransferMode.READY -> "Удалить скачанное"
            TransferMode.FAILED -> "Повторить загрузку"
        }
        val wasListened = library.listenedTo(episode)
        val choices = buildList {
            add("Описание выпуска")
            add(operation)
            if (view.mode == TransferMode.FAILED) add("Очистить загрузку")
            add(if (wasListened) "Отметить новым" else "Отметить прослушанным")
        }
        AlertDialog.Builder(this).setTitle(episode.title).setItems(choices.toTypedArray()) { _, which ->
            when (which) {
                0 -> describe(episode)
                1 -> when (view.mode) {
                    TransferMode.QUEUED, TransferMode.DOWNLOADING -> downloads.cancel(episode)
                    TransferMode.READY -> removeDownload(episode)
                    else -> requestDownload(episode)
                }
                choices.lastIndex -> audio.markListened(episode, !wasListened)
                else -> removeDownload(episode)
            }
        }.setNegativeButton("Закрыть", null).show()
    }

    internal fun requestDownload(episode: Podcast.Episode, via: Transport = transport) {
        if (!visible || saving) return
        try {
            if (downloads.enqueue(episode, via) && !EpisodeDownloadService.request(this)) {
                downloads.startFailed(episode)
                toast("Не удалось начать загрузку.")
            }
        } catch (e: Exception) {
            toast(Problem.message(e, DOWNLOAD_SPACE))
        }
    }

    private fun removeDownload(episode: Podcast.Episode) {
        AlertDialog.Builder(this).setTitle("Удалить скачанное?")
            .setMessage("Подписка и позиция останутся. Для следующего воспроизведения понадобится интернет.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                try {
                    downloads.delete(episode)
                    disk.execute { runCatching { audio.order.forget(episode) } }
                } catch (e: Exception) {
                    toast(Problem.message(e, "Файл не удалось удалить."))
                }
            }.show()
    }

    internal fun showArtwork(show: Podcast): Design.Artwork =
        Design.Artwork(this, show.title, false).also {
            artwork.bind(it, "", show.artwork, download = !offlineShelf)
        }

    internal fun episodeArtwork(episode: Podcast.Episode, shown: Boolean): Design.Artwork {
        val show = library.shows[episode.source]
        val current = show?.episodes?.firstOrNull { it.same(episode) } ?: episode
        val mayDownload = shown && !offlineShelf && downloads.view(episode).mode != TransferMode.READY
        return Design.Artwork(this, episode.show, false).also {
            artwork.bind(it, current.artwork, show?.artwork.orEmpty(), download = mayDownload)
        }
    }

    internal fun describe(episode: Podcast.Episode) {
        val d = Design(this)
        val scroll = ScrollView(this)
        val copy = TextView(this).apply {
            text = episode.description.ifBlank { "Автор не добавил описание к выпуску." }
            this.textSize = 16f
            setTextColor(d.text)
            autoLinkMask = 0
            linksClickable = false
            setTextIsSelectable(true)
            setPadding(d.dp(24), d.dp(8), d.dp(24), d.dp(16))
        }
        val show = library.shows[episode.source]
        val current = show?.episodes?.firstOrNull { it.same(episode) } ?: episode
        if (current.artwork.isNotEmpty() || !show?.artwork.isNullOrEmpty()) {
            val content = d.box(false)
            d.gap(content, 8)
            val art = d.add(content, episodeArtwork(episode, shown = true), 108, 108)
            (art.layoutParams as android.widget.LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
            d.gap(content, 6)
            d.line(content, copy)
            scroll.addView(content)
        } else scroll.addView(copy)
        AlertDialog.Builder(this).setTitle(episode.title).setView(scroll)
            .setPositiveButton("Закрыть", null).show()
    }

    internal fun about() {
        if (!visible || fetching || saving) return
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        AlertDialog.Builder(this).setTitle("О приложении")
            .setMessage(getString(R.string.app_name) + " " + version + "\n\n" +
                "Релизы в приватном репозитории. Браузер откроет список версий; " +
                "может понадобиться вход в GitHub. Сравните версию здесь с последней на странице.")
            .setPositiveButton("Проверить в GitHub") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES)).addCategory(Intent.CATEGORY_BROWSABLE))
                } catch (_: RuntimeException) {
                    toast("Не удалось открыть GitHub в браузере.")
                }
            }
            .setNeutralButton("Лицензии") { _, _ -> showLicenses() }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun showLicenses() {
        val content = runCatching {
            listOf("THIRD_PARTY_NOTICES.txt", "LICENSE-GPL-3.0.txt").joinToString("\n\n") { path ->
                assets.open(path).bufferedReader().use { it.readText() }
            }
        }.getOrElse {
            toast("Не удалось открыть тексты лицензий.")
            return
        }
        val d = Design(this)
        val scroll = ScrollView(this)
        val text = TextView(this).apply {
            this.text = content
            textSize = 14f
            setTextColor(d.text)
            setTextIsSelectable(true)
            setPadding(d.dp(24), d.dp(12), d.dp(24), d.dp(16))
        }
        scroll.addView(text)
        AlertDialog.Builder(this).setTitle("Лицензии").setView(scroll)
            .setPositiveButton("Закрыть", null).show()
    }

    override fun changed(structural: Boolean) {
        if (!disposed && visible && ready) screen.bindPlayer(structural)
    }

    override fun save(episode: Podcast.Episode, positionMs: Int) {
        library.positions.entries.removeIf { it.key.same(episode) }
        if (positionMs > 0) library.positions[episode] = positionMs
    }

    private fun positionWriteFailed() {
        if (!progressWarning) toast("Не удалось сохранить позицию.")
        progressWarning = true
    }

    private fun toast(message: String) {
        if (visible) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
