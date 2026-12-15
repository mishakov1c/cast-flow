// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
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
        // Serialize position writes, close and reopen across Activity recreation.
        val disk = Executors.newSingleThreadExecutor()
        const val RELEASES = "https://github.com/mishakov1c/cast-flow/releases"
    }

    private val requests = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())
    private val operation = AtomicInteger()
    private var feedRequest: Future<*>? = null
    private lateinit var store: Library
    private lateinit var transport: Transport
    private lateinit var engine: AndroidEngine
    private lateinit var screen: Screen
    internal lateinit var downloads: EpisodeDownloads
        private set
    private val transferChanged: (String, Boolean) -> Unit = { id, structural ->
        if (!disposed && visible && ready) screen.bindDownload(id, structural)
    }
    private var disposed = false
    private var visible = false
    private var saving = false
    private var progressWarning = false
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) player.pause()
        }
    }

    @JvmField var library = Library.State()
    lateinit var player: Playback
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

        store = Library(this)
        transport = createTransport()
        val playerSettings = getSharedPreferences("playback", MODE_PRIVATE)
        downloads = EpisodeDownloads.get(this)
        engine = AndroidEngine(transport, localCopy = { address ->
            player.episode?.takeIf { it.audio == address }?.let(downloads::offline)
        }, localUnavailable = { address ->
            player.episode?.takeIf { it.audio == address }?.let(downloads::unusable)
        })
        player = Playback(engine, AndroidEngine.focus(this) { player.pause() }, this,
            initialSpeed = playerSettings.getInt("speed10", 10),
            saveSpeed = { playerSettings.edit().putInt("speed10", it).apply() })
        screen = Screen(this, shell, design)
        screen.loading()
        disk.execute {
            try {
                val current = store.load()
                downloads.prune(current.feed)
                post {
                    ready = true
                    library = current
                    // Restore selection, never playback or a network request.
                    current.last?.let { player.select(it, current.position(it)) }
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
        downloads.addListener(transferChanged)
        if (ready) screen.bindDownload("", true)
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(unplugged, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(unplugged, filter)
    }

    override fun onStop() {
        visible = false
        downloads.removeListener(transferChanged)
        unregisterReceiver(unplugged)
        player.stop()
        changed(true)
        super.onStop()
    }

    override fun onDestroy() {
        disposed = true
        cancel()
        engine.shutdown()
        requests.shutdownNow()
        disk.execute { store.close() }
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
        disk.execute {
            try {
                store.save(next, refresh, downloads::retain)
                val updated = store.load()
                post {
                    saving = false
                    fetching = false
                    library = updated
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
                if (player.episode?.source == show.source) player.select(null, 0)
                disk.execute {
                    try {
                        store.remove(show.source)
                        for (episode in show.episodes) runCatching { downloads.delete(episode) }
                        val next = store.load()
                        post {
                            library = next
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

    fun play(episode: Podcast.Episode) {
        if (!visible || saving) return
        if (!episode.same(player.episode)) player.select(episode, library.position(episode))
        player.toggle()
    }

    internal fun episodeActions(episode: Podcast.Episode) {
        if (!visible || saving) return
        val view = downloads.view(episode)
        val operation = when (view.mode) {
            TransferMode.NONE -> "Скачать"
            TransferMode.QUEUED, TransferMode.DOWNLOADING -> "Отменить загрузку"
            TransferMode.READY -> "Удалить скачанное"
            TransferMode.FAILED -> "Повторить загрузку"
        }
        val choices = if (view.mode == TransferMode.FAILED)
            arrayOf("Описание выпуска", operation, "Очистить загрузку") else
            arrayOf("Описание выпуска", operation)
        AlertDialog.Builder(this).setTitle(episode.title).setItems(choices) { _, which ->
            when (which) {
                0 -> describe(episode)
                1 -> when (view.mode) {
                    TransferMode.QUEUED, TransferMode.DOWNLOADING -> downloads.cancel(episode)
                    TransferMode.READY -> removeDownload(episode)
                    else -> requestDownload(episode)
                }
                2 -> removeDownload(episode)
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
                try { downloads.delete(episode) } catch (e: Exception) {
                    toast(Problem.message(e, "Файл не удалось удалить."))
                }
            }.show()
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
        scroll.addView(copy)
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
            .setNegativeButton("Закрыть", null).show()
    }

    override fun changed(structural: Boolean) {
        if (!disposed) screen.bindPlayer(structural)
    }

    override fun save(episode: Podcast.Episode, positionMs: Int) {
        library.positions.entries.removeIf { it.key.same(episode) }
        if (positionMs > 0) library.positions[episode] = positionMs
        disk.execute {
            try {
                store.position(episode, positionMs)
            } catch (_: RuntimeException) {
                post {
                    if (!progressWarning) toast("Не удалось сохранить позицию.")
                    progressWarning = true
                }
            }
        }
    }

    private fun toast(message: String) {
        if (visible) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
