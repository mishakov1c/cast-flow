// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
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

/** Manual requests stay independent of the optional scheduled RSS refresh. */
open class MainActivity : Activity(), Playback.Listener {
    private val requests = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())
    private val operation = AtomicInteger()
    private var feedRequest: Future<*>? = null
    private var manualCancellation: RefreshCancellation? = null
    internal var manualProgress: RefreshProgress? = null
        private set
    private val store get() = audio.store
    private val disk get() = audio.disk
    private lateinit var transport: Transport
    private lateinit var artwork: ArtworkLoader
    internal lateinit var audio: PlaybackRuntime
        private set
    private lateinit var screen: Screen
    internal lateinit var catalog: CatalogPanel
    internal var catalogOpen = false
        private set
    private lateinit var opml: OpmlUi
    internal lateinit var downloads: EpisodeDownloads
        private set
    private val transferChanged: (String, Boolean) -> Unit = { id, structural ->
        if (!disposed && visible && ready) screen.bindDownload(id, structural)
    }
    private var seenFeedRevision = 0L
    private var disposed = false
    private var visible = false
    private var pendingAlert: String? = null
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
    internal var preview: Podcast.Episode? = null
        private set
    var expanded = false
        private set
    var settingsOpen = false
        private set
    var fetching = false
        private set

    protected open fun createTransport() = Transport()

    /** Injectable only by local tests; regular UI always requests Android's actual service. */
    protected open fun requestPlaybackService(intent: Intent): Boolean = startForegroundService(intent) != null

    @Suppress("DEPRECATION")
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        pendingAlert = state?.getString("castflow-pending-alert") ?: EpisodeAlerts.target(intent)
        EpisodeAlerts.createChannels(this)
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
        catalog = CatalogPanel(this, design, CatalogClient(java.io.File(cacheDir, "catalog-v1")), transport)
        screen = Screen(this, shell, design)
        screen.readUiState(state)
        catalogOpen = state?.getBoolean("castflow-catalog") == true
        timeline = state?.getBoolean("castflow-timeline") == true
        offlineShelf = state?.getBoolean("castflow-offline") == true
        settingsOpen = state?.getBoolean("castflow-settings") == true
        channel = state?.getString("castflow-channel")
        opml = OpmlUi(this, store, disk) { updated ->
            replaceLibrary(updated)
            if (ready) screen.refreshEpisodes()
        }
        screen.loading()
        audio.feedGeneration++
        audio.watch(this, ::positionWriteFailed, ::listenedChanged) { !ready || visible || fetching || saving }
        disk.execute {
            try {
                val current = store.load()
                val revision = audio.feedRevision
                downloads.prune(current.feed)
                post {
                    seenFeedRevision = revision
                    ready = true
                    replaceLibrary(current)
                    // Restore selection without refreshing a feed or starting playback.
                    audio.restore(current)
                    if (channel?.let { !current.shows.containsKey(it) } == true) channel = null
                    expanded = state?.getBoolean("castflow-player") == true && player.episode != null
                    state?.getString("castflow-preview-source")?.let { source ->
                        val audioUrl = state.getString("castflow-preview-audio")
                        preview = current.shows[source]?.episodes?.firstOrNull { audioUrl in it.anchors() }
                    }
                    if (expanded || preview != null) screen.restoreDetails() else screen.restoreShelf()
                    if (catalogOpen && channel == null) catalog.enter()
                    openPendingAlert()
                }
            } catch (_: RuntimeException) {
                post { screen.storageError(::recreate) }
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("castflow-pending-alert", pendingAlert)
        out.putBoolean("castflow-catalog", catalogOpen)
        out.putBoolean("castflow-timeline", timeline)
        out.putBoolean("castflow-offline", offlineShelf)
        out.putBoolean("castflow-player", expanded)
        out.putBoolean("castflow-settings", settingsOpen)
        out.putString("castflow-channel", channel)
        preview?.let {
            out.putString("castflow-preview-source", it.source)
            out.putString("castflow-preview-audio", it.storageAudio)
        }
        if (::screen.isInitialized && ready) screen.saveUiState(out)
    }

    private fun post(action: () -> Unit) {
        ui.post { if (!disposed) action() }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        EpisodeAlerts.visible = true
        audio.feedGeneration++
        if (ready) reloadBackgroundChanges()
        artwork.visible = true
        screen.rowArtworkVisible(true)
        downloads.addListener(transferChanged)
        if (ready) {
            screen.bindDownload("", true)
            screen.bindPlayer(true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val token = EpisodeAlerts.target(intent) ?: return
        pendingAlert = token
        if (!ready) return
        disk.execute {
            val state = runCatching { store.load() }.getOrNull()
            post {
                if (state != null && !fetching && !saving) replaceLibrary(state)
                openPendingAlert()
            }
        }
    }

    private fun openPendingAlert() {
        val token = pendingAlert ?: return
        if (!ready || disposed) return
        if (saving || fetching) {
            ui.postDelayed({ if (visible && !disposed) openPendingAlert() }, 200L)
            return
        }
        pendingAlert = null
        // Consume the intent, so recreation does not reopen the notification target.
        intent = Intent(this, MainActivity::class.java)
        openShelf(true, false)
        if (token == EpisodeAlerts.FEED) return
        val item = library.feed.firstOrNull { token in episodeKeys(it) }
        if (item != null) openEpisode(item)
        else toast("Выпуск больше не доступен. Открыта лента.")
    }

    private fun reloadBackgroundChanges() {
        val seen = seenFeedRevision
        disk.execute {
            val revision = audio.feedRevision
            if (revision == seen) return@execute
            val current = try { store.load() } catch (_: RuntimeException) { return@execute }
            post {
                if (visible && !saving && !fetching && !adding && seenFeedRevision < revision) {
                    seenFeedRevision = revision
                    replaceLibrary(current)
                    screen.refreshEpisodes()
                }
            }
        }
    }

    override fun onStop() {
        visible = false
        EpisodeAlerts.visible = false
        artwork.visible = false
        screen.rowArtworkVisible(false)
        downloads.removeListener(transferChanged)
        updateDialog?.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        disposed = true
        updateDialog?.close()
        playerSheet?.dismiss()
        artwork.close()
        catalog.close()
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
            preview != null -> {
                preview = null
                screen.restore()
            }
            adding -> screen.closeRssSheet()
            settingsOpen -> {
                settingsOpen = false
                screen.restore()
            }
            catalogOpen && channel == null && catalog.hasDetail -> {
                catalog.closeDetail()
                screen.restoreShelf()
            }
            screen.closeSearch() -> return
            channel != null -> {
                channel = null
                screen.restore()
            }
            timeline || offlineShelf || catalogOpen -> section(false)
            else -> finish()
        }
    }

    private fun dismissKeyboard() {
        val view = currentFocus ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun section(feed: Boolean) = openShelf(feed, false)

    fun downloaded() = openShelf(false, true)

    internal fun openCatalog() {
        if (!ready || fetching || saving) return
        dismissKeyboard()
        screen.rememberShelf()
        if (!catalogOpen) catalog.enter() else if (catalog.hasDetail) catalog.closeDetail()
        catalogOpen = true
        timeline = false; offlineShelf = false; expanded = false; preview = null
        adding = false; settingsOpen = false; channel = null
        screen.restoreShelf()
    }

    internal fun rememberCatalogPosition() { screen.rememberShelf() }

    internal fun catalogDetailChanged() {
        if (catalogOpen && channel == null && !expanded && !settingsOpen) screen.show(0)
    }

    internal fun openCatalogExisting(source: String) {
        if (!catalogOpen) return
        library.shows[source]?.let(::details)
    }

    /** Serial database transaction, using the same canonical library as ordinary RSS subscriptions. */
    internal fun saveCatalog(show: Podcast, existing: String?, confirmedAliases: Set<String>,
                             complete: (String?, String?) -> Unit) {
        if (saving || fetching) { complete(null, Problem.BUSY); return }
        saving = true
        disk.execute {
            try {
                val current = store.load()
                val direct = current.sourceFor(show.source) ?: show.confirmedRssAlias?.let(current::sourceFor)
                val found = direct ?: existing?.takeIf { current.shows.containsKey(it) }
                val source = if (found != null) {
                    for (alias in confirmedAliases) if (!store.rememberAlias(found, alias)) throw Problem(Problem.DUPLICATE)
                    found
                } else {
                    if (existing != null) throw Problem("Подписка изменилась. Повторите проверку.")
                    store.save(show, false)
                    show.source
                }
                val updated = store.load()
                audio.feedRevision++
                post {
                    saving = false
                    replaceLibrary(updated)
                    complete(source, null)
                }
            } catch (e: Exception) {
                post { saving = false; complete(null, Problem.message(e, Problem.DB)) }
            }
        }
    }

    private fun openShelf(feed: Boolean, offline: Boolean) {
        if (!ready || fetching || saving) return
        dismissKeyboard()
        screen.rememberShelf()
        if (catalogOpen) catalog.leave()
        catalogOpen = false
        timeline = feed
        offlineShelf = offline
        expanded = false
        preview = null
        adding = false
        settingsOpen = false
        channel = null
        screen.restoreShelf()
    }

    fun details(show: Podcast) {
        if (fetching || saving) return
        dismissKeyboard()
        screen.remember()
        channel = show.source
        screen.show(0)
    }

    internal fun openEpisode(episode: Podcast.Episode) {
        if (fetching || saving || preview != null || expanded) return
        dismissKeyboard()
        screen.remember()
        preview = episode
        screen.show(0)
    }

    fun addScreen() {
        if (fetching || saving) return
        adding = true
        screen.showRssSheet()
    }

    internal fun rssSheetDismissed() {
        if (adding && fetching && !saving) cancel()
        adding = false
    }

    fun settingsScreen() {
        if (!ready || fetching || saving) return
        dismissKeyboard()
        screen.remember()
        settingsOpen = true
        screen.show(0)
    }

    internal fun importOpml() = opml.importDocument()
    internal fun exportOpml() = opml.exportDocument()
    internal fun openRepository() {
        val uri = android.net.Uri.parse("https://github.com/mishakov1c/cast-flow")
        try { startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)) }
        catch (_: android.content.ActivityNotFoundException) { toast("Браузер недоступен.") }
    }

    internal fun refreshAll() {
        if (!timeline || saving) return
        if (fetching) { cancel(); screen.busy(false); return }
        val feeds = library.shows.keys.toList()
        if (feeds.isEmpty()) { screen.warning("Нет подписок для обновления."); return }
        val id = operation.incrementAndGet()
        audio.feedGeneration++
        val playing = player.episode
        val active = { operation.get() == id }
        val cancellation = RefreshCancellation(audio.refreshDisconnects)
        manualCancellation = cancellation
        fetching = true
        manualProgress = RefreshProgress(feeds.size)
        screen.busy(true)
        screen.refreshProgress(requireNotNull(manualProgress))
        feedRequest = requests.submit worker@ {
            try {
                var lastRendered = 0
                var lastRenderAt = 0L
                val result = FeedRefreshRunner(audio, downloads, transport,
                    { it.same(playing) || it.same(player.episode) }, active,
                    cancellation = cancellation).run(feeds) { progress ->
                    val updated = if (progress.updated > lastRendered && (progress.done == progress.total ||
                            android.os.SystemClock.elapsedRealtime() - lastRenderAt >= 350)) {
                        lastRendered = progress.updated
                        lastRenderAt = android.os.SystemClock.elapsedRealtime()
                        disk.submit<Library.State> { store.load() }.get()
                    } else null
                    post {
                        if (active()) {
                            manualProgress = progress
                            if (updated != null) { replaceLibrary(updated); screen.refreshEpisodes() }
                            screen.refreshProgress(progress)
                        }
                    }
                } ?: return@worker
                val updated = disk.submit<Library.State> { store.load() }.get()
                post {
                    if (active()) {
                        fetching = false
                        manualProgress = null
                        manualCancellation = null
                        replaceLibrary(updated)
                        screen.refreshEpisodes()
                        screen.busy(false)
                        screen.refreshResult(result)
                        openPendingAlert()
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) { failure(id, Problem.DB) }
        }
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
        if (!refresh && library.sourceFor(address) != null) {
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
                    screen.closeRssSheet()
                    channel = next.source
                    if (refresh) screen.refreshEpisodes() else {
                        screen.remember()
                        screen.show(0)
                    }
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
            manualProgress = null
            manualCancellation?.cancel()
            manualCancellation = null
            screen.busy(false)
            screen.warning(message)
        }
    }

    private fun cancel() {
        val wasManual = manualProgress != null
        val id = operation.incrementAndGet()
        feedRequest?.cancel(true)
        manualCancellation?.cancel()
        manualCancellation = null
        fetching = false
        manualProgress = null
        if (wasManual && !disposed) {
            // Already committed feeds remain visible after cancellation.
            disk.execute {
                val current = try { store.load() } catch (_: RuntimeException) { return@execute }
                post {
                    if (operation.get() == id && !fetching && !saving) {
                        replaceLibrary(current)
                        screen.refreshEpisodes()
                        screen.refreshCanceled()
                    }
                }
            }
        }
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
        val current = library.canonical(episode) ?: episode
        val following = fromDownloads && downloads.offline(current) != null
        if (!current.same(player.episode)) audio.select(current, library.position(current), downloaded = following)
        else if (!audio.playingOrLoading && !playbackPending) audio.setOrigin(following)
        togglePlayback()
    }

    internal fun setEpisodeNotice(download: Boolean, enabled: Boolean) {
        if (download) EpisodeAlerts.setDownloadsEnabled(this, enabled)
        else EpisodeAlerts.setNewEnabled(this, enabled)
        if (enabled) EpisodeAlerts.requestOnce(this, explicit = true)
    }

    internal fun openNotificationSettings() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)) }
    }

    private fun replaceLibrary(state: Library.State) {
        library = state
        preview = preview?.let { state.canonical(it) ?: it }
        audio.updateLibrary(state)
    }

    internal fun showOpml() {
        if (visible && ready && !saving && !fetching) opml.show()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == ApkUpdate.SETTINGS || requestCode == ApkUpdate.INSTALL)
            updateDialog?.returned(requestCode, resultCode)
        else opml.onActivityResult(requestCode, resultCode, data)
    }

    private fun listenedChanged(episode: Podcast.Episode, listened: Boolean) {
        val key = library.canonicalKey(episode)
        if (listened) library.listened.add(key) else library.listened.remove(key)
        if (!disposed && visible && ready && !fetching && !saving && !adding) screen.refreshEpisodes()
    }

    internal fun orderedDownloads(items: List<Podcast.Episode>): List<Podcast.Episode> {
        val ready = audio.readyDownloads(items)
        val present = ready.mapTo(hashSetOf(), ::episodeKey)
        return audio.order.ordered(ready) + items.filter { episodeKey(it) !in present }
    }

    internal fun chooseDownloadOrder(changed: () -> Unit) {
        if (!visible || !ready || saving || !offlineShelf) return
        val modes = DownloadOrder.Mode.entries
        AlertDialog.Builder(this).setTitle("Сортировка загрузок")
            .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(audio.order.mode)) { dialog, index ->
                dialog.dismiss()
                val mode = modes[index]
                if (mode == audio.order.mode) return@setSingleChoiceItems
                saving = true
                disk.execute {
                    val stored = runCatching { audio.order.changeMode(mode) }.getOrDefault(false)
                    post {
                        saving = false
                        if (stored) changed()
                        else toast("Не удалось сохранить сортировку загрузок.")
                    }
                }
            }.setNegativeButton("Отмена", null).show()
    }

    internal fun reorderDownloads(from: String, to: String) {
        if (!visible || !ready || saving || !offlineShelf || audio.order.mode != DownloadOrder.Mode.MANUAL) return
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
        if (!visible || saving || !offlineShelf || audio.order.mode != DownloadOrder.Mode.MANUAL) return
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
        if (visible && ready && !saving) {
            // A restored or paused downloaded item can be resumed directly from the mini-player on this shelf.
            if (offlineShelf && !audio.pending && !audio.playingOrLoading &&
                player.episode?.let { downloads.offline(it) != null } == true) audio.setOrigin(true)
            audio.toggle(transport, ::requestPlaybackService)
        }
    }

    internal fun seekPlayback(positionMs: Long) { audio.seek(positionMs) }

    internal fun shareEpisode(episode: Podcast.Episode) {
        val current = library.feed.firstOrNull { it.same(episode) } ?: episode
        try {
            startActivity(Intent.createChooser(EpisodeShare.intent(current), EpisodeShare.LABEL))
        } catch (_: android.content.ActivityNotFoundException) {
            toast("Не найдено приложение для отправки выпуска.")
        }
    }

    internal fun episodeActions(episode: Podcast.Episode) {
        if (!visible || saving) return
        val d = Design(this)
        val dialog = Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setTitle(episode.title)
        val card = d.box(false)
        d.pad(card, 12, 10)
        val header = d.line(card, d.box(true))
        val title = d.add(header, d.title(episode.title, 17, d.text, 2), 0, Design.AUTO, 1f)
        d.pad(title, 10, 6)
        if (Build.VERSION.SDK_INT >= 28) title.isAccessibilityHeading = true
        d.add(header, d.action("close", "Закрыть", d.muted, Color.TRANSPARENT, dialog::dismiss), 48, 48)
        d.gap(card, 4)
        d.add(card, View(this), Design.ALL, 1).setBackgroundColor(d.outline)
        d.gap(card, 4)

        fun action(icon: String, text: String, run: () -> Unit) {
            val row = d.line(card, d.box(true))
            d.pad(row, 10, 9)
            d.add(row, d.symbol(icon, d.accent), 24, 24).importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            d.gap(row, 14)
            d.add(row, d.label(text, 16, d.text), 0, Design.AUTO, 1f)
                .importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            d.tap(row, Color.TRANSPARENT, 12, text) {
                dialog.dismiss()
                run()
            }
        }

        when (downloads.view(episode).mode) {
            TransferMode.NONE -> action("download", "Скачать") { requestDownload(episode) }
            TransferMode.QUEUED, TransferMode.DOWNLOADING ->
                action("stop", "Отменить загрузку") { cancelDownload(episode) }
            TransferMode.FAILED -> action("refresh", "Повторить загрузку") { requestDownload(episode) }
            TransferMode.READY -> Unit // Removal belongs to the Downloads screen.
        }
        action("share", EpisodeShare.LABEL) { shareEpisode(episode) }
        val listened = library.listenedTo(episode)
        action(if (listened) "refresh" else "downloaded",
            if (listened) "Отметить непрослушанным" else "Отметить прослушанным") {
            audio.markListened(episode, !listened)
        }
        dialog.setContentView(ScrollView(this).apply {
            background = d.rounded(d.card, 22).apply { setStroke(d.dp(1), d.outline) }
            clipToOutline = true
            addView(card)
        })
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawableResource(android.R.color.transparent)
            attributes = attributes.apply { y = d.dp(12) }
        }
        dialog.setCanceledOnTouchOutside(true)
        showPlayerSheet(dialog)
        val width = (resources.configuration.screenWidthDp - 24).coerceIn(1, 440)
        dialog.window?.setLayout(d.dp(width), Design.AUTO)
    }

    internal fun cancelDownload(episode: Podcast.Episode) {
        downloads.cancel(library.canonical(episode) ?: episode)
    }

    internal fun requestDownload(episode: Podcast.Episode, via: Transport = transport) {
        if (!visible || saving) return
        try {
            val current = library.canonical(episode) ?: episode
            if (downloads.enqueue(current, via)) {
                if (!EpisodeDownloadService.request(this)) {
                    downloads.startFailed(current)
                    toast("Не удалось начать загрузку.")
                } else if (EpisodeAlerts.downloadsEnabled(this)) EpisodeAlerts.requestOnce(this)
            }
        } catch (e: Exception) {
            toast(Problem.message(e, DOWNLOAD_SPACE))
        }
    }

    internal fun removeDownload(episode: Podcast.Episode) {
        if (!visible || saving) return
        val current = library.canonical(episode) ?: return
        val mode = downloads.view(current).mode
        if (mode != TransferMode.READY && mode != TransferMode.FAILED) return
        AlertDialog.Builder(this).setTitle(if (mode == TransferMode.READY) "Удалить скачанное?" else "Очистить загрузку?")
            .setMessage("«${current.title}»\n\n" +
                (if (current.alternateAudio.isNotEmpty()) "Будут удалены все скачанные копии этого выпуска.\n" else "") +
                "Подписка, позиция и отметка о прослушивании сохранятся.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                try {
                    val latest = library.canonical(current) ?: return@setPositiveButton
                    if (downloads.view(latest).mode != mode || latest.anchors() != current.anchors()) return@setPositiveButton
                    downloads.delete(latest)
                    disk.execute { runCatching { audio.order.forget(latest) } }
                } catch (e: Exception) {
                    toast(Problem.message(e, "Файл не удалось удалить."))
                }
            }.show()
    }

    internal fun bindRowArtwork(view: Design.Artwork, episode: String, show: String,
                                download: Boolean, permit: ArtworkPermit): Boolean =
        artwork.bind(view, episode, show, download = download && visible && !offlineShelf, permit = permit)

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

    private var playerSheet: Dialog? = null

    internal fun showPlayerSheet(dialog: Dialog) {
        playerSheet?.dismiss()
        playerSheet = dialog
        dialog.setOnDismissListener { if (playerSheet === dialog) playerSheet = null }
        dialog.show()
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
        val details = d.box(false)
        if (expanded) {
            d.pad(d.line(details, d.label(episode.title, 20, d.text, true)), 24, 4)
            d.pad(d.line(details, d.label(episode.show, 15, d.muted)), 24, 4)
        }
        if (current.artwork.isNotEmpty() || !show?.artwork.isNullOrEmpty()) {
            d.gap(details, 8)
            val art = d.add(details, episodeArtwork(episode, shown = true), 108, 108)
            (art.layoutParams as android.widget.LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
            d.gap(details, 6)
        }
        d.line(details, copy)
        scroll.addView(details)
        if (expanded) {
            val content = d.box(false)
            content.background = d.rounded(d.card, 20)
            val header = d.line(content, d.box(true))
            d.pad(header, 16, 8)
            val dialog = AlertDialog.Builder(this).setView(content).create()
            d.add(header, d.label("Описание выпуска", 18, d.text, true), 0, Design.AUTO, 1f)
            d.add(header, d.action("down", "Закрыть", d.muted, Color.TRANSPARENT, dialog::dismiss), 48, 48)
            d.add(content, scroll, Design.ALL, Design.AUTO, 1f)
            dialog.window?.apply {
                setGravity(Gravity.BOTTOM)
                setBackgroundDrawableResource(android.R.color.transparent)
            }
            showPlayerSheet(dialog)
            dialog.window?.setLayout(Design.ALL, Design.AUTO)
        } else {
            AlertDialog.Builder(this).setTitle(episode.title).setView(scroll)
                .setPositiveButton("Закрыть", null).show()
        }
    }

    private var updateDialog: UpdateDialog? = null

    internal fun currentVersion(): String = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()

    internal val updatePreferences by lazy { UpdatePreferences(this) }

    internal fun changeUpdateChannel(includeBeta: Boolean) {
        if (updatePreferences.includeBeta == includeBeta) return
        updatePreferences.includeBeta = includeBeta
        // A new selection invalidates retries, in-flight work and verified files from the old dialog.
        updateDialog?.close()
        updateDialog = null
        updates()
    }

    internal open fun checkForUpdates(version: String) = UpdateCheck.check(version, updatePreferences.includeBeta)

    internal open fun downloadUpdate(apk: UpdateCheck.Apk, progress: (Int) -> Unit) =
        ApkUpdate.download(applicationContext, apk, progress)

    internal fun updates() {
        if (!visible || fetching || saving || updateDialog != null) return
        @Suppress("DEPRECATION")
        val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        UpdateDialog(this, version, requests, ::checkForUpdates, ::downloadUpdate) { closed ->
            if (updateDialog === closed) updateDialog = null
        }.also {
            updateDialog = it
            it.show()
        }
    }

    internal fun showLicenses() {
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
