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
    }

    private val requests = Executors.newFixedThreadPool(2)
    private val ui = Handler(Looper.getMainLooper())
    private val operation = AtomicInteger()
    private var download: Future<*>? = null
    private lateinit var store: Library
    private lateinit var transport: Transport
    private lateinit var engine: AndroidEngine
    private lateinit var screen: Screen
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
        engine = AndroidEngine(transport)
        player = Playback(engine, AndroidEngine.focus(this) { player.pause() }, this)
        screen = Screen(this, shell, design)
        screen.loading()
        disk.execute {
            try {
                val current = store.load()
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
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(unplugged, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(unplugged, filter)
    }

    override fun onStop() {
        visible = false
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
            timeline -> section(false)
            else -> finish()
        }
    }

    private fun dismissKeyboard() {
        val view = currentFocus ?: return
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    fun section(feed: Boolean) {
        if (!ready || fetching || saving) return
        dismissKeyboard()
        timeline = feed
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
        download = requests.submit {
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
                store.save(next, refresh)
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
        download?.cancel(true)
        fetching = false
    }

    fun unsubscribe(show: Podcast) {
        if (fetching || saving) return
        AlertDialog.Builder(this).setTitle("Удалить подписку?")
            .setMessage("«" + show.title + "» и позиции прослушивания исчезнут с этого устройства.")
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Удалить") { _, _ ->
                saving = true
                if (player.episode?.source == show.source) player.select(null, 0)
                disk.execute {
                    try {
                        store.remove(show.source)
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
