// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipboardManager
import android.view.WindowManager
import android.content.ClipData
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.Editable
import android.text.TextWatcher
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import dev.mishakov.podcastprototype.Design.Companion.ALL
import dev.mishakov.podcastprototype.Design.Companion.AUTO
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale

/** Subscriptions, per-show episodes, combined timeline and shared player. */
class Screen(private val app: MainActivity, private val shell: LinearLayout, private val d: Design) {
    private companion object {
        const val PAGE = 25
        val date = DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("ru"))

        fun count(n: Int): String {
            val suffix = when {
                n % 100 in 11..14 -> "ов"
                n % 10 == 1 -> ""
                n % 10 in 2..4 -> "а"
                else -> "ов"
            }
            return "$n выпуск$suffix"
        }
    }

    private val display = app.getSharedPreferences("compact-ui", android.content.Context.MODE_PRIVATE)
    private var grid = display.getBoolean("subscription-grid", false)
    private var byName = display.getBoolean("subscription-name-order", false)
    private val queries = mutableMapOf<String, String>()
    private var arrangingDownloads = false
    private val episodeAscending = mutableSetOf<String>()
    private data class Anchor(val y: Int, val limit: Int, val row: String?, val offset: Int)
    private val shelfPositions = mutableMapOf<String, Anchor>()
    private val anchors = linkedMapOf<String, View>()
    private fun rowY(target: View): Int {
        var current: View? = target
        var y = 0
        while (current != null && current !== scroll) { y += current.top; current = current.parent as? View }
        return y
    }
    private fun anchor(): Anchor {
        val y = scroll?.scrollY ?: 0
        val hit = anchors.entries.firstOrNull { rowY(it.value) + it.value.height > y }
        return Anchor(y, limit, hit?.key, if (hit == null) 0 else y - rowY(hit.value))
    }
    private var deferredAnchor: Anchor? = null
    private var savedPreviewY = 0
    fun saveUiState(out: Bundle) {
        if (app.preview != null) {
            // A full player can sit above a different episode's preview.
            history.elementAtOrNull(if (app.expanded) 1 else 0)?.let { shelfPositions[routeKey()] = it }
            out.putInt("compact-preview-y", (if (app.expanded) history.peekFirst()?.y else scroll?.scrollY) ?: 0)
        } else if (app.expanded) {
            history.peekFirst()?.let { shelfPositions[routeKey()] = it }
        } else if (!app.adding && !app.settingsOpen) shelfPositions[routeKey()] = anchor()
        out.putBundle("compact-positions", Bundle().apply {
            shelfPositions.entries.toList().takeLast(50).forEach { (k, a) ->
                putBundle(k, Bundle().apply {
                    putInt("y", a.y); putInt("limit", a.limit); putString("row", a.row); putInt("offset", a.offset)
                })
            }
        })
        out.putBundle("compact-query", Bundle().apply { queries.entries.toList().takeLast(50).forEach { (k,v) -> putString(k,v.take(500)) } })
        out.putStringArrayList("compact-episode-sort", ArrayList(episodeAscending.take(50)))
    }
    fun readUiState(from: Bundle?) {
        savedPreviewY = from?.getInt("compact-preview-y") ?: 0
        from?.getBundle("compact-positions")?.let { saved ->
            saved.keySet().forEach { k -> saved.getBundle(k)?.let {
                shelfPositions[k] = Anchor(it.getInt("y"), it.getInt("limit", PAGE), it.getString("row"), it.getInt("offset"))
            } }
        }
        from?.getBundle("compact-query")?.let { b -> b.keySet().forEach { queries[it] = b.getString(it).orEmpty() } }
        from?.getStringArrayList("compact-episode-sort")?.let(episodeAscending::addAll)
    }
    private fun routeKey() = app.channel ?: when {
        app.catalogOpen -> "catalog"
        app.offlineShelf -> "downloads"
        app.timeline -> "feed"
        else -> "subscriptions"
    }

    fun rememberShelf() {
        if (app.channel == null && !app.expanded && !app.adding) shelfPositions[routeKey()] = anchor()
    }

    fun restoreDetails() {
        history.push(shelfPositions[routeKey()] ?: Anchor(0, PAGE, null, 0))
        if (app.expanded && app.preview != null) history.push(Anchor(savedPreviewY, PAGE, null, 0))
        show(if (app.expanded) 0 else savedPreviewY)
    }

    fun restoreShelf() {
        val a = shelfPositions[routeKey()] ?: Anchor(0, PAGE, null, 0)
        limit = a.limit
        deferredAnchor = a
        show(a.y)
    }

    private var previewPlay: Pair<Podcast.Episode, Button>? = null
    private var previewDownload: Pair<Podcast.Episode, EpisodeDownloadAction>? = null
    private val transfers = mutableMapOf<String, Pair<Podcast.Episode, TextView>>()
    private data class RowPlayback(val episode: Podcast.Episode, val downloaded: Boolean,
                                   val button: FrameLayout, val glyph: Design.Symbol, val hasCover: Boolean)
    private val rowPlayback = mutableListOf<RowPlayback>()
    private val history = ArrayDeque<Anchor>()
    private var rssSheet: Dialog? = null
    private var search: SubscriptionSearch? = null
    private var filterRows: ((String) -> Unit)? = null

    fun closeSearch() = search?.collapse() == true
    private lateinit var body: LinearLayout
    private var scroll: ScrollView? = null
    private class RowCover(val view: Design.Artwork, val episode: String, val show: String, val download: Boolean) {
        val permit = ArtworkPermit()
        var bound = false
    }
    private val rowCovers = mutableListOf<RowCover>()
    private var coverScan: Runnable? = null
    private var coversForeground = false
    private var coversReady = false
    private var playerDownload: Design.Symbol? = null
    private var panel: PlayerPanel? = null
    private var shownEpisode: Podcast.Episode? = null
    private data class Drag(val key: String)
    private var limit = PAGE
    private var address: EditText? = null
    private var message: TextView? = null
    private var submit: Button? = null
    private var refresh: Design.Symbol? = null

    fun loading() {
        val box = d.add(shell, d.box(false), ALL, 0, 1f)
        box.gravity = Gravity.CENTER
        d.add(box, ProgressBar(app), 36, 36)
    }

    fun storageError(retry: () -> Unit) {
        shell.removeAllViews()
        val box = d.add(shell, d.box(false), ALL, 0, 1f)
        box.gravity = Gravity.CENTER
        d.pad(box, 24, 16)
        d.line(box, d.label("Не удалось открыть подписки. Записи остались на устройстве.", 17, d.text))
        d.gap(box, 16)
        d.line(box, d.cta("Повторить", retry))
    }

    fun remember() {
        history.push(anchor())
        limit = PAGE
    }

    fun restore() {
        val a = history.pollFirst() ?: Anchor(0, PAGE, null, 0)
        limit = a.limit
        deferredAnchor = a
        show(a.y)
    }

    fun reset() {
        limit = PAGE
        history.clear()
        show(0)
    }

    fun refreshEpisodes() {
        val a = anchor()
        deferredAnchor = a
        show(a.y)
    }

    fun rowArtworkVisible(visible: Boolean) {
        coversForeground = visible
        if (visible) queueCovers()
        else clearVisibleCovers()
    }

    private fun clearVisibleCovers() {
        coverScan?.let { scroll?.removeCallbacks(it) }
        coverScan = null
        for (cover in rowCovers) {
            cover.permit.visible = false
            cover.bound = false
            cover.view.display(null)
        }
    }

    private fun queueCovers(delay: Long = 0) {
        val viewport = scroll ?: return
        if (!coversReady || !coversForeground || rowCovers.isEmpty()) return
        if (delay > 0 && coverScan != null) return
        coverScan?.let { viewport.removeCallbacks(it) }
        val pass = Runnable {
            if (scroll !== viewport) return@Runnable
            coverScan = null
            val area = Rect()
            val visibleViewport = Rect()
            val screenVisible = coversForeground && viewport.getGlobalVisibleRect(visibleViewport)
            var retry = false
            for (cover in rowCovers) {
                val view = cover.view
                val shown = screenVisible && view.isShown && view.getGlobalVisibleRect(area) &&
                    area.intersect(visibleViewport) && area.height() >= maxOf(1, view.height / 3) && area.width() > 0
                cover.permit.visible = shown
                if (!shown) {
                    cover.bound = false
                    view.display(null)
                } else if (!cover.bound) {
                    cover.bound = app.bindRowArtwork(view, cover.episode, cover.show, cover.download, cover.permit)
                    retry = retry || !cover.bound
                }
            }
            if (retry) queueCovers(250)
        }
        coverScan = pass
        if (delay == 0L) viewport.postOnAnimation(pass)
        else viewport.postOnAnimationDelayed(pass, delay)
    }

    private fun rowCover(art: Design.Artwork, episode: String, show: String, download: Boolean): Design.Artwork {
        if (episode.isNotEmpty() || show.isNotEmpty()) rowCovers.add(RowCover(art, episode, show, download))
        return art
    }

    fun show(y: Int) {
        app.catalog.detach()
        if (!app.offlineShelf || app.expanded || app.settingsOpen) arrangingDownloads = false
        search = null
        filterRows = null
        val restore = deferredAnchor
        deferredAnchor = null
        anchors.clear()
        clearVisibleCovers()
        rowCovers.clear()
        coversReady = false
        shell.removeAllViews()
        previewPlay = null
        previewDownload = null
        transfers.clear()
        rowPlayback.clear()
        submit = null
        address = null
        message = null
        refresh = null
        val controls = PlayerPanel(app, d)
        panel = controls
        val current = app.channel?.let { app.library.shows[it] }
        val preview = app.preview
        shownEpisode = app.player.episode
        val expanded = app.expanded && shownEpisode != null
        playerDownload = null
        shell.background = if (expanded) android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(d.tint, d.bg, d.bg)
        ) else null
        when {
            expanded -> {
                val episode = requireNotNull(shownEpisode)
                val bar = d.line(shell, d.box(true))
                d.pad(bar, 8, 3)
                d.add(bar, d.action("down", "Назад", d.text, Color.TRANSPARENT, app::goBack), 48, 48)
                val heading = d.add(bar, d.title("Сейчас играет", 16, d.text, 2), 0, AUTO, 1f)
                heading.gravity = Gravity.CENTER
                if (Build.VERSION.SDK_INT >= 28) heading.isAccessibilityHeading = true
                d.add(bar, d.action("share", EpisodeShare.LABEL, d.accent, Color.TRANSPARENT) {
                    app.shareEpisode(episode)
                }, 48, 48)
                playerDownload = d.add(bar, d.action("download", "Загрузка выпуска", d.accent, Color.TRANSPARENT) {
                    app.episodeActions(episode)
                }, 48, 48)
            }
            preview != null -> header("Выпуск", "back")
            app.settingsOpen -> header("Настройки", "back")
            current != null -> header(null, "back", current)
            app.catalogOpen -> app.catalog.toolbar(shell)
            else -> header(when {
                app.offlineShelf -> "Загрузки"
                app.timeline -> "Лента"
                else -> "Мои подписки"
            })
        }
        if (app.timeline && !expanded && preview == null && !app.settingsOpen && current == null) {
            message = d.line(shell, d.label("", 13, d.muted)).apply {
                setPadding(d.dp(12), d.dp(3), d.dp(12), d.dp(5))
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                visibility = View.GONE
            }
        }
        val target = d.add(shell, ScrollView(app), ALL, 0, 1f)
        scroll = target
        target.setOnScrollChangeListener { _, _, _, _, _ -> if (scroll === target) queueCovers() }
        target.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (scroll === target) queueCovers() }
        target.isVerticalScrollBarEnabled = false
        if (expanded) {
            val episode = requireNotNull(shownEpisode)
            target.isFillViewport = true
            val layout = PlayerLayout(app, d, app.episodeArtwork(episode, shown = true))
            target.addView(layout, FrameLayout.LayoutParams(ALL, AUTO))
            body = layout.controls
            controls.large(body)
            val status = d.line(body, d.label("", 13, d.muted))
            status.gravity = Gravity.CENTER
            transfers[episodeKey(episode)] = episode to status
            renderTransfer(episode, status)
        } else {
            body = d.box(false)
            body.setPadding(d.dp(12), d.dp(5), d.dp(12), d.dp(12))
            target.addView(body, FrameLayout.LayoutParams(ALL, AUTO))
            when {
                preview != null -> episodeDetails(preview)
                app.settingsOpen -> settings()
                current != null -> {
                    details(current)
                    searchEpisodes(current.episodes, false)
                }
                app.catalogOpen -> app.catalog.attach(body, { clearVisibleCovers(); rowCovers.clear() },
                    { art, url -> rowCover(art, "", url, true) }, { queueCovers() })
                app.offlineShelf -> {
                    val stored = app.library.feed.filter { app.downloads.view(it).mode != TransferMode.NONE }
                    val count = stored.count { app.downloads.view(it).mode == TransferMode.READY }
                    val mode = app.audio.order.mode
                    if (count < 2 || mode != DownloadOrder.Mode.MANUAL) arrangingDownloads = false
                    val summary = d.line(body, d.box(true))
                    d.add(summary, d.label("Скачанные выпуски · $count", 14, d.muted, true), 0, AUTO, 1f)
                    val sort = d.add(summary, d.box(true), AUTO, 48)
                    val glyph = when (mode) {
                        DownloadOrder.Mode.OLDEST -> "ascending"
                        DownloadOrder.Mode.NEWEST -> "descending"
                        DownloadOrder.Mode.MANUAL -> "reorder"
                    }
                    d.add(sort, d.symbol(glyph, d.accent), 24, 24)
                        .importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    if (app.resources.configuration.fontScale <= 1.2f &&
                        (mode != DownloadOrder.Mode.MANUAL || app.resources.configuration.screenWidthDp >= 360)) {
                        d.gap(sort, 4)
                        d.add(sort, d.label(mode.label, 13, d.accent, true), AUTO, AUTO)
                            .importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                    d.pad(sort, 6, 0)
                    d.tap(sort, Color.TRANSPARENT, 8, "Сортировка загрузок. ${mode.label}") {
                        app.chooseDownloadOrder {
                            arrangingDownloads = false
                            show(0)
                        }
                    }
                    if (count >= 2 && mode == DownloadOrder.Mode.MANUAL) {
                        val icon = if (arrangingDownloads) "downloaded" else "reorder"
                        val description = if (arrangingDownloads) "Завершить перестановку" else "Изменить порядок загрузок"
                        d.add(summary, d.action(icon, description, d.accent, Color.TRANSPARENT) {
                            arrangingDownloads = !arrangingDownloads
                            refreshEpisodes()
                        }, 48, 48)
                    }
                    if (stored.isEmpty()) {
                        d.gap(body, 10)
                        d.line(body, d.title("Пока нет загрузок", 22, d.text, 2))
                        d.gap(body, 8)
                        d.line(body, d.label("Откройте меню выпуска и нажмите «Скачать», чтобы слушать без интернета.", 16, d.muted))
                    } else episodes(app.orderedDownloads(stored), true, true)
                }
                app.timeline -> {
                    searchEpisodes(app.library.feed, true)
                    app.manualProgress?.let { busy(true); refreshProgress(it) }
                }
                else -> {
                    subscriptions()
                }
            }
            if (!app.adding && !app.settingsOpen) {
                controls.small(shell)
                if (preview == null) navigation()
            }
        }
        bindPlayer(true)
        target.post {
            if (scroll === target) {
                val entry = restore?.row?.let(anchors::get)
                val position = if (entry == null) y else (rowY(entry) + (restore?.offset ?: 0)).coerceAtLeast(0)
                if (position != 0) target.scrollTo(0, position)
                coversReady = true
                queueCovers()
            }
        }
    }

    private fun header(name: String?, back: String? = null, show: Podcast? = null) {
        val bar = d.line(shell, d.box(true))
        bar.setPadding(d.dp(if (back == null) 20 else 6), d.dp(2), d.dp(10), d.dp(2))
        bar.minimumHeight = d.dp(54)
        if (back != null) {
            d.add(bar, d.action(back, "Назад", d.text, Color.TRANSPARENT, app::goBack), 48, 48)
            d.gap(bar, 4)
        }
        if (show != null) {
            d.add(bar, app.showArtwork(show), 42, 42)
            d.gap(bar, 10)
            val names = d.add(bar, d.box(false), 0, AUTO, 1f)
            names.setPadding(0, d.dp(4), 0, d.dp(4))
            val title = d.line(names, d.title(show.title, 17, d.text, 2))
            if (Build.VERSION.SDK_INT >= 28) title.isAccessibilityHeading = true
            d.gap(names, 3)
            d.line(names, d.label(count(show.episodes.size), 13, d.muted))
        } else {
            val subscriptions = back == null && !app.timeline && !app.offlineShelf
            val heading = d.title(requireNotNull(name), 21, d.text, 2)
            if (subscriptions || (back == null && app.timeline)) {
                addSearch(bar, heading, episodes = !subscriptions)
            } else d.add(bar, heading, 0, AUTO, 1f)
            if (Build.VERSION.SDK_INT >= 28) heading.isAccessibilityHeading = true
        }
        if (show != null) {
            refresh = d.add(bar, d.action("refresh", "Обновить выпуски", d.accent, Color.TRANSPARENT) {
                app.request(show.source, true)
            }, 48, 48)
            d.add(bar, d.action("more", "Управление подпиской", d.text, Color.TRANSPARENT) {
                if (!app.fetching) {
                    AlertDialog.Builder(app).setTitle(show.title)
                        .setItems(arrayOf("Удалить подписку")) { _, _ -> app.unsubscribe(show) }
                        .setNegativeButton("Отмена", null).show()
                }
            }, 48, 48)
        } else if (back == null) {
            if (!app.timeline && !app.offlineShelf) {
                d.add(bar, d.action("add", "Добавить подкаст", d.accent, Color.TRANSPARENT, app::addScreen), 48, 48)
            } else if (app.timeline) {
                refresh = d.add(bar, d.action("refresh", "Обновить все подписки", d.accent, Color.TRANSPARENT, app::refreshAll), 48, 48)
            }
            d.add(bar, d.action("more", "Настройки", d.text, Color.TRANSPARENT, app::settingsScreen), 48, 48)
        }
    }

    fun closeRssSheet() { rssSheet?.dismiss() }

    fun showRssSheet() {
        if (rssSheet != null || !::body.isInitialized) return
        val dialog = Dialog(app)
        rssSheet = dialog
        val outer = body
        val sheet = d.box(false)
        sheet.background = d.rounded(d.card, 18)
        d.pad(sheet, 16, 12)
        val container = ScrollView(app).apply { addView(sheet) }
        try {
            body = sheet
            val row = d.line(sheet, d.box(true))
            d.add(row, d.title("Добавить подкаст", 21, d.text, 2), 0, AUTO, 1f)
            d.add(row, d.action("back", "Закрыть панель", d.muted, Color.TRANSPARENT, ::closeRssSheet), 48, 48)
            editor()
            val paste = d.line(sheet, d.label("Вставить ссылку", 15, d.accent, true))
            paste.minHeight = d.dp(48)
            paste.gravity = Gravity.CENTER_VERTICAL
            d.tap(paste, Color.TRANSPARENT, 9, "Вставить ссылку из буфера") {
                val text = app.getSystemService(ClipboardManager::class.java)?.primaryClip
                    ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
                if (text.isNullOrBlank()) warning("Нет текстовой RSS-ссылки в буфере.")
                else address?.setText(text.take(Link.MAX_CHARS + 1))
            }
            val opml = d.line(sheet, d.label("Импорт OPML", 15, d.accent, true))
            opml.minHeight = d.dp(48)
            opml.gravity = Gravity.CENTER_VERTICAL
            d.tap(opml, Color.TRANSPARENT, 9, "Импорт OPML") { closeRssSheet(); app.importOpml() }
        } finally { body = outer }
        dialog.setContentView(container)
        dialog.setOnDismissListener {
            if (rssSheet === dialog) {
                rssSheet = null
                address = null
                message = null
                submit = null
                app.rssSheetDismissed()
            }
        }
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        dialog.window?.setLayout(ALL, AUTO)
    }

    private fun settings() {
        fun group(title: String) { d.gap(body, 8); d.line(body, d.title(title, 16, d.accent, 2)); d.gap(body, 4) }
        fun item(title: String, action: () -> Unit) {
            val row = d.line(body, d.box(true))
            d.pad(row, 12, 4)
            row.minimumHeight = d.dp(48)
            d.add(row, d.title(title, 15, d.text, 2), 0, AUTO, 1f)
            d.add(row, d.symbol("right", d.muted), 24, 24)
            d.tap(row, d.card, 7, title, action)
            divider(body)
        }
        group("Библиотека")
        item("Импорт OPML", app::importOpml)
        item("Экспорт OPML", app::exportOpml)
        item("Автообновление RSS · " + FeedSchedule.read(app).description()) {
            app.feedScheduleDialog(d, ::refreshEpisodes)
        }
        group("Уведомления")
        fun notice(label: String, checked: Boolean, download: Boolean) {
            d.line(body, Switch(app).apply {
                text = label
                textSize = 15f
                setTextColor(d.text)
                setSingleLine(false)
                switchPadding = d.dp(12)
                minimumHeight = d.dp(48)
                background = d.rounded(d.card, 7)
                d.pad(this, 12, 8)
                isChecked = checked
                setOnCheckedChangeListener { _, enabled -> app.setEpisodeNotice(download, enabled) }
            })
            divider(body)
        }
        notice("Новые выпуски", EpisodeAlerts.newEnabled(app), false)
        notice("Скачанные выпуски", EpisodeAlerts.downloadsEnabled(app), true)
        if (!EpisodeAlerts.permitted(app)) item("Разрешить уведомления Android", app::openNotificationSettings)
        group("Приложение")
        item("Проверить обновления", app::updates)
        d.line(body, Switch(app).apply {
            text = "Получать бета-версии"
            textSize = 15f
            setTextColor(d.text)
            setSingleLine(false)
            switchPadding = d.dp(12)
            minimumHeight = d.dp(48)
            background = d.rounded(d.card, 7)
            d.pad(this, 12, 8)
            isChecked = app.updatePreferences.includeBeta
            setOnCheckedChangeListener { _, enabled -> app.changeUpdateChannel(enabled) }
        })
        divider(body)
        item("Репозиторий на GitHub", app::openRepository)
        item("Лицензии", app::showLicenses)
        d.gap(body, 18)
        val row = d.line(body, d.box(true))
        d.pad(row, 10, 8)
        val icon = d.add(row, android.widget.ImageView(app), 48, 48)
        icon.setImageDrawable(app.applicationInfo.loadIcon(app.packageManager))
        d.gap(row, 10)
        val labels = d.add(row, d.box(false), 0, AUTO, 1f)
        d.line(labels, d.title("Castflow", 19, d.text, 1))
        d.line(labels, d.label(app.currentVersion(), 14, d.muted))
    }

    private fun editor() {
        if (!app.adding) {
            val height = app.resources.configuration.screenHeightDp
            if (height >= 450) {
                d.add(body, Design.Artwork(app, null, true), ALL, if (height < 640) 106 else 158)
                d.gap(body, 24)
            }
            d.line(body, d.title("Что послушаем?", 24, d.text, 2))
            d.gap(body, 8)
            d.line(body, d.label("Скопируйте RSS-ссылку на сайте подкаста и вставьте её сюда.", 16, d.muted))
            d.gap(body, 22)
        }
        val caption = d.line(body, d.title("Ссылка на RSS", 15, d.text, 2))
        d.gap(body, 9)
        val input = d.line(body, EditText(app))
        address = input
        input.id = View.generateViewId()
        caption.labelFor = input.id
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.setSingleLine(true)
        input.isSaveEnabled = false
        input.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        input.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        input.hint = "https://…"
        input.setTextColor(d.text)
        input.setHintTextColor(d.muted)
        input.textSize = 17f
        input.minHeight = d.dp(56)
        d.pad(input, 15, 12)
        val field = d.rounded(d.card, 16)
        field.setStroke(d.dp(1), d.outline)
        input.background = field
        input.setOnFocusChangeListener { _, focus ->
            field.setStroke(d.dp(if (focus) 2 else 1), if (focus) d.accent else d.outline)
        }
        d.gap(body, 10)
        message = note()
        val button = d.line(body, d.cta("Добавить подкаст") { app.request(input.text.toString(), false) })
        submit = button
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                if (!app.fetching) button.performClick()
                true
            }
        }
        d.gap(body, 14)

    }

    private fun note() = d.line(body, d.label("", 14, d.error)).apply {
        setPadding(0, 0, 0, d.dp(12))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }

    fun busy(busy: Boolean) {
        address?.isEnabled = !busy
        submit?.text = if (busy) "Отменить" else "Добавить подкаст"
        if (busy) refresh?.set("stop", "Отменить обновление")
        else refresh?.set("refresh", if (app.timeline && app.channel == null) "Обновить все подписки" else "Обновить выпуски")
        message?.let {
            it.setTextColor(d.muted)
            it.text = if (busy) "Загружаем выпуски…" else ""
            it.visibility = if (busy) View.VISIBLE else View.GONE
        }
    }

    internal fun refreshProgress(progress: RefreshProgress) {
        message?.apply {
            setTextColor(d.muted)
            text = "Обновление: " + progress.done + " из " + progress.total
            visibility = View.VISIBLE
        }
    }

    internal fun refreshResult(progress: RefreshProgress) {
        message?.apply {
            setTextColor(if (progress.failed > 0) d.error else d.muted)
            text = "Обновлено: " + progress.updated + " · Без изменений: " + progress.unchanged + " · Ошибки: " + progress.failed
            visibility = View.VISIBLE
        }
    }

    fun refreshCanceled() {
        message?.apply {
            setTextColor(d.muted)
            text = "Обновление отменено"
            visibility = View.VISIBLE
        }
    }

    fun warning(reason: String) {
        val line = message ?: return
        line.setTextColor(d.error)
        line.text = reason
        line.visibility = View.VISIBLE
        line.post { line.requestRectangleOnScreen(Rect(0, 0, line.width, line.height)) }
    }

    private fun divider(parent: LinearLayout) {
        d.add(parent, View(app).apply { setBackgroundColor(d.outline); alpha = .42f }, ALL, 1)
    }

    private fun queryInput(key: String, hint: String, onChange: (String) -> Unit): EditText {
        val input = EditText(app)
        input.hint = hint
        input.contentDescription = hint
        input.setSingleLine()
        input.isSaveEnabled = false
        input.setTextColor(d.text)
        input.setHintTextColor(d.muted)
        input.setText(queries[key].orEmpty())
        input.textSize = 15f
        input.minHeight = d.dp(48)
        input.background = d.rounded(d.card, 9)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        input.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        input.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        d.pad(input, 12, 5)
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty()
                queries[key] = query
                onChange(query)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        return input
    }

    private fun addSearch(bar: LinearLayout, heading: View, episodes: Boolean) {
        val key = routeKey()
        val hint = if (episodes) "Поиск по выпускам" else "Поиск в подписках"
        val field = queryInput(key, hint) { filterRows?.invoke(it) }
        val control = SubscriptionSearch(app, d, heading, field, key in queries, episodes) { open ->
            if (open) queries.putIfAbsent(key, "") else queries.remove(key)
        }
        search = control
        d.add(bar, control.host, 0, AUTO, 1f)
    }

    private fun subscriptions() {
        val outer = body
        lateinit var results: LinearLayout
        val panel = d.line(body, d.box(true))
        for ((label, invoke) in listOf(
            (if (grid) "Список" else "Сетка") to {
                grid = !grid
                display.edit().putBoolean("subscription-grid", grid).apply()
                show(scroll?.scrollY ?: 0)
            },
            (if (byName) "По названию" else "По дате добавления") to {
                byName = !byName
                display.edit().putBoolean("subscription-name-order", byName).apply()
                show(0)
            }
        )) {
            val control = d.add(panel, d.label(label, 14, d.accent), 0, 48, 1f)
            control.gravity = Gravity.CENTER
            d.tap(control, Color.TRANSPARENT, 9, label, invoke)
        }
        fun draw(query: String) {
            results.removeAllViews()
            anchors.clear()
            clearVisibleCovers()
            rowCovers.clear()
            val raw = app.library.shows.values.filter { it.title.contains(query.trim(), ignoreCase = true) }
            val shows = if (byName) raw.sortedWith(compareBy({ it.title.lowercase(Locale.ROOT) }, { it.source })) else raw
            try {
                body = results
                if (shows.isEmpty()) d.line(body, d.label(if (app.library.shows.isEmpty())
                    "Подписок пока нет. Добавьте подкаст по RSS." else "Подписки не найдены.", 15, d.muted))
                else if (!grid) shows.forEach(::subscription)
                else {
                    val cols = (app.resources.configuration.screenWidthDp / 126).coerceIn(2, 6)
                    for (group in shows.chunked(cols)) {
                        val row = d.line(body, d.box(true))
                        row.gravity = Gravity.TOP or Gravity.START
                        for (show in group) {
                            val tile = d.add(row, d.box(false), 0, AUTO, 1f)
                            anchors[show.source] = tile
                            val edge = ((app.resources.configuration.screenWidthDp - 24) / cols - 12).coerceAtLeast(54)
                            d.pad(tile, 6, 6)
                            d.tap(tile, Color.TRANSPARENT, 8, show.title) { app.details(show) }
                            d.add(tile, rowCover(Design.Artwork(app, show.title, false), "", show.artwork, true), ALL, edge)
                            d.line(tile, d.title(show.title, 14, d.text, 2)).minLines = 2
                        }
                        repeat(cols - group.size) { d.add(row, View(app), 0, 1, 1f) }
                    }
                }
            } finally { body = outer; queueCovers() }
        }
        filterRows = ::draw
        results = d.line(outer, d.box(false))
        draw(queries["subscriptions"].orEmpty())
    }

    private fun subscription(show: Podcast) {
        val row = d.line(body, d.box(true))
        anchors[show.source] = row
        d.tap(row, Color.TRANSPARENT, 8, null) { app.details(show) }
        d.pad(row, 8, 6)
        d.add(row, rowCover(Design.Artwork(app, show.title, false), "", show.artwork, true), 48, 48)
        d.gap(row, 10)
        val names = d.add(row, d.box(false), 0, AUTO, 1f)
        d.line(names, d.title(show.title, 18, d.text, 2))
        d.gap(names, 5)
        d.line(names, d.label(if (show.episodes.isEmpty()) "Обновите, чтобы загрузить выпуски"
            else count(show.episodes.size), 14, d.muted))
        d.add(row, d.symbol("right", d.muted), 24, 24)
        divider(body)
    }

    private fun details(show: Podcast) {
        val config = body.resources.configuration
        val inline = config.screenWidthDp >= 360 && config.fontScale <= 1.1f
        val tools = d.line(body, d.box(true))
        val row = d.box(inline)
        val heading = d.title("Выпуски", 17, d.text, 2)
        if (inline) d.add(row, heading, 0, AUTO, 1f) else d.line(row, heading)
        val open = d.add(row, d.label("Описание подкаста", 14, d.accent, true), AUTO, AUTO)
        open.gravity = Gravity.CENTER_VERTICAL
        d.tap(open, Color.TRANSPARENT, 8, "Описание подкаста") {
            AlertDialog.Builder(app).setTitle(show.title).setMessage(show.description.ifBlank {
                "Описание ещё не сохранено. Оно появится после обновления RSS, если его предоставляет подкаст."
            }).setPositiveButton("Закрыть", null).show()
        }
        addSearch(tools, row, episodes = true)
        val key = routeKey()
        val ascending = key in episodeAscending
        val order = if (ascending) "Сначала старые" else "Сначала новые"
        d.add(tools, d.action(if (ascending) "ascending" else "descending",
            "Сортировка выпусков по дате. $order", d.accent, Color.TRANSPARENT) {
            if (!episodeAscending.add(key)) episodeAscending.remove(key)
            show(0)
        }, 48, 48)
        if (show.episodes.isEmpty()) d.line(body, d.label("Обновите, чтобы загрузить выпуски", 14, d.muted))
        message = note()
    }

    private fun episodeDetails(episode: Podcast.Episode) {
        val config = app.resources.configuration
        val edge = when {
            config.fontScale > 1.4f || config.screenHeightDp < 640 -> 104
            config.screenWidthDp < 360 -> 136
            else -> 172
        }
        d.pad(body, 18, 8)
        val art = d.add(body, app.episodeArtwork(episode, shown = true), edge, edge)
        art.cornerRadiusPx = d.dp(16).toFloat()
        (art.layoutParams as LinearLayout.LayoutParams).gravity = Gravity.CENTER_HORIZONTAL
        d.gap(body, 16)
        d.line(body, d.label(episode.show, 14, d.accent, true)).gravity = Gravity.CENTER
        d.gap(body, 6)
        val title = d.line(body, d.label(episode.title, 21, d.text, true))
        title.gravity = Gravity.CENTER
        if (Build.VERSION.SDK_INT >= 28) title.isAccessibilityHeading = true
        val metadata = listOfNotNull(
            episode.published.takeIf { it > 0 }?.let {
                DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.forLanguageTag("ru"))
                    .format(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()))
            },
            episode.seconds.takeIf { it > 0 }?.let { PlayerPanel.clock(it * 1000) }
        )
        if (metadata.isNotEmpty()) {
            d.gap(body, 8)
            d.line(body, d.label(metadata.joinToString("  ·  "), 14, d.muted)).gravity = Gravity.CENTER
        }
        d.gap(body, 10)
        val actions = d.line(body, d.box(true))
        // Adjacent 48dp targets do not overlap. Each visible circle is inset by 8dp,
        // so the visible surfaces stay 16dp apart (including the right edge of Play).
        previewPlay = episode to d.add(actions, d.compactPlay("Слушать") {
            app.play(episode, app.offlineShelf)
        }, 0, 48, 1f)
        val download = d.add(actions, EpisodeDownloadAction(app, d, {
            app.downloads.view(episode)
        }, { app.requestDownload(episode) }, { app.cancelDownload(episode) }), 48, 48)
        previewDownload = episode to download
        download.bind(app.downloads.view(episode))
        d.add(actions, d.compactAction("share", EpisodeShare.LABEL, d.accent, d.tint) {
            app.shareEpisode(episode)
        }, 48, 48)
        d.gap(body, 14)
        d.line(body, d.label("Описание выпуска", 17, d.text, true))
        d.gap(body, 8)
        d.line(body, d.label(episode.description.ifBlank { "Автор не добавил описание к выпуску." }, 16, d.text))
            .setTextIsSelectable(true)
        d.gap(body, 12)
    }

    private fun opmlEntry() {
        val entry = d.line(body, d.label("Импорт и экспорт OPML", 15, d.accent, true))
        entry.gravity = Gravity.CENTER_VERTICAL
        d.pad(entry, 14, 3)
        d.tap(entry, d.tint, 13, null, app::showOpml)
        d.gap(body, 10)
    }

    private fun searchEpisodes(items: List<Podcast.Episode>, showPodcast: Boolean) {
        val outer = body
        val key = routeKey()
        lateinit var results: LinearLayout
        fun draw(query: String) {
            results.removeAllViews()
            clearVisibleCovers()
            rowCovers.clear()
            anchors.clear()
            transfers.clear()
            rowPlayback.clear()
            val q = query.trim()
            val matching = items.filter { it.title.contains(q, true) || showPodcast && it.show.contains(q, true) }
            val sorted = if (key in episodeAscending) matching.sortedWith(compareBy({ it.published == 0L }, { it.published }))
                else matching.sortedByDescending { it.published }
            try {
                body = results
                if (sorted.isEmpty()) d.line(body, d.label(when {
                    q.isNotEmpty() -> "Выпуски не найдены."
                    else -> "Пока нет выпусков."
                }, 15, d.muted))
                episodes(sorted, showPodcast)
            } finally { body = outer }
            queueCovers()
            bindPlayer(true)
        }
        filterRows = ::draw
        results = d.line(outer, d.box(false))
        draw(queries[key].orEmpty())
    }

    private fun episodeDay(episode: Podcast.Episode) = episode.published.takeIf { it > 0 }
        ?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() }

    private fun dayLabel(episode: Podcast.Episode) = episodeDay(episode)?.let {
        if (it.year == java.time.LocalDate.now().year) date.format(it)
        else DateTimeFormatter.ofPattern("d MMM yyyy", Locale.forLanguageTag("ru")).format(it)
    } ?: "Дата не указана"

    // Keep duration and status together in both the feed and the podcast's episode list.
    private fun episodeMetadata(day: String, duration: String, marker: Design.Symbol, ink: Int): LinearLayout {
        val tail = d.box(true)
        val text = duration.ifEmpty { day }
        if (text.isNotEmpty()) d.add(tail, d.label(text, 13, ink), AUTO, AUTO, 1f)
        d.add(tail, marker, 18, 18)
        if (text.isNotEmpty()) (marker.layoutParams as LinearLayout.LayoutParams).marginStart = d.dp(6)
        if (day.isEmpty() || duration.isEmpty()) return tail

        val stamp = d.label(day, 13, ink)
        val dot = d.label("  ·  ", 13, ink)
        dot.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        return object : LinearLayout(app) {
            init {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                d.add(this, stamp, AUTO, AUTO)
                d.add(this, dot, AUTO, AUTO)
                d.add(this, tail, AUTO, AUTO)
            }

            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val free = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                stamp.measure(free, free)
                dot.measure(free, free)
                tail.measure(free, free)
                val wrap = View.MeasureSpec.getMode(widthMeasureSpec) != View.MeasureSpec.UNSPECIFIED &&
                    stamp.measuredWidth + dot.measuredWidth + tail.measuredWidth > View.MeasureSpec.getSize(widthMeasureSpec)
                orientation = if (wrap) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                dot.visibility = if (wrap) View.GONE else View.VISIBLE
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
    }

    private val episodeClick = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "Открыть выпуск"))
        }
    }

    private fun episodes(items: List<Podcast.Episode>, showPodcast: Boolean, downloaded: Boolean = false) {
        val movable = if (downloaded && arrangingDownloads) app.audio.readyDownloads(items).mapTo(hashSetOf(), ::episodeKey) else emptySet()
        val end = minOf(limit, items.size)
        for (i in 0 until end) {
            val ep = items[i]
            if (showPodcast && !downloaded && (i == 0 || episodeDay(ep) != episodeDay(items[i - 1]))) {
                d.line(body, d.title(dayLabel(ep), 15, d.accent, 1)).setPadding(0, d.dp(9), 0, d.dp(4))
            }
            val row = d.line(body, d.box(true))
            anchors[episodeKey(ep)] = row
            if (!downloaded || !arrangingDownloads) {
                d.tap(row, Color.TRANSPARENT, 8, null) { app.openEpisode(ep) }
                row.accessibilityDelegate = episodeClick
            }
            val inset = d.dp(if (showPodcast) 5 else 12)
            val feed = showPodcast && !downloaded
            row.setPadding(d.dp(4), inset, 0, if (feed) d.dp(10) else inset)
            val showArt = app.library.shows[ep.source]?.artwork.orEmpty()
            val edge = when {
                downloaded && !arrangingDownloads -> 48
                downloaded || app.resources.configuration.screenWidthDp < 360 -> 36
                else -> 42
            }
            val hasCover = showPodcast || (ep.artwork.isNotBlank() && ep.artwork != showArt)
            if (!downloaded || !arrangingDownloads) {
                // Keep the cover's compact visual size, but independently reserve a
                // 48dp accessible Play/Pause target. The rest of the row opens details.
                val target = d.add(row, object : FrameLayout(app) {
                    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
                }, 48, 48)
                if (hasCover) {
                    val cover = rowCover(Design.Artwork(app, ep.show, false), ep.artwork, showArt, !downloaded)
                    if (downloaded) cover.cornerRadiusPx = d.dp(10).toFloat()
                    target.addView(cover, FrameLayout.LayoutParams(d.dp(edge), d.dp(edge), Gravity.CENTER))
                }
                // When the show's own art is already in the header, a compact play
                // glyph provides the same action without duplicating that artwork.
                val glyph = d.symbol("play", if (hasCover) Color.WHITE else d.buttonText).apply {
                    glyphDp = if (hasCover) 15 else 18
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    background = d.rounded(if (hasCover) 0xB3000000.toInt() else d.accent, 50)
                }
                val glyphEdge = if (hasCover) 26 else 32
                target.addView(glyph, FrameLayout.LayoutParams(d.dp(glyphEdge), d.dp(glyphEdge), Gravity.CENTER))
                d.tap(target, Color.TRANSPARENT, 10, null) {
                    val active = ep.same(app.player.episode) &&
                        (app.player.playing || app.player.loading || app.playbackPending)
                    if (downloaded && !active && app.downloads.offline(ep) == null) {
                        android.widget.Toast.makeText(app, "Выпуск ещё не скачан", android.widget.Toast.LENGTH_SHORT).show()
                    } else app.play(ep, downloaded)
                }
                val control = RowPlayback(ep, downloaded, target, glyph, hasCover)
                rowPlayback.add(control)
                bindRowPlayback(control)
                d.gap(row, if (downloaded) 7 else 3)
            } else if (hasCover) {
                // Dragging downloads has its own independent controls; don't start audio.
                val cover = rowCover(Design.Artwork(app, ep.show, false), ep.artwork, showArt, false)
                cover.cornerRadiusPx = d.dp(10).toFloat()
                d.add(row, cover, edge, edge)
                d.gap(row, 7)
            }
            val labels = d.add(row, d.box(false), 0, AUTO, 1f)
            val listened = app.library.listenedTo(ep)
            val metaInk = if (listened) d.listenedInk else d.muted
            if (showPodcast) {
                d.line(labels, d.title(ep.show, 13, if (listened) d.listenedInk else d.accent, 1))
                d.gap(labels, 4)
            }
            val title = d.line(labels, d.title(ep.title, 16, if (listened) d.listenedInk else d.text, 3))
            // The visual status is color-only; screen readers still hear the listened state.
            if (listened) {
                if (android.os.Build.VERSION.SDK_INT >= 30) title.stateDescription = "Прослушано"
                else title.contentDescription = ep.title + ", Прослушано"
            }
            val day = if (ep.published == 0L) "" else
                date.format(Instant.ofEpochMilli(ep.published).atZone(ZoneId.systemDefault()))
            val length = if (ep.seconds <= 0) "" else PlayerPanel.clock(ep.seconds * 1000)
            val meta = listOf(day, length).filter { it.isNotEmpty() }.joinToString("   ·   ")
            val marker = if (!downloaded) d.symbol("available", d.downloadInk) else null
            if (marker != null) {
                d.gap(labels, 5)
                d.add(labels, episodeMetadata(day, length, marker, metaInk), AUTO, AUTO)
            } else if (meta.isNotEmpty()) {
                d.gap(labels, 5)
                d.line(labels, d.label(meta, 13, metaInk))
            }
            val status = d.line(labels, d.label("", 13, metaInk))
            status.setPadding(0, d.dp(2), 0, 0)
            status.tag = marker
            transfers[episodeKey(ep)] = ep to status
            renderTransfer(ep, status)
            d.gap(row, 6)
            if (!downloaded) {
                d.add(row, d.action("more", "Действия выпуска: " + ep.title, d.text, Color.TRANSPARENT) {
                    app.episodeActions(ep)
                }, 48, 48)
            } else if (arrangingDownloads) {
                if (movable.size > 1 && episodeKey(ep) in movable) dragHandle(row, ep)
            } else {
                downloadAction(row, ep)
            }
            divider(body)
        }
        if (end < items.size) d.line(body, d.cta("Ещё выпуски") {
            limit += PAGE
            show(scroll?.scrollY ?: 0)
        })
    }

    private fun downloadAction(row: LinearLayout, ep: Podcast.Episode) {
        val action = when (app.downloads.view(ep).mode) {
            TransferMode.READY -> d.action("trash", "Удалить скачанное: " + ep.title, d.downloadInk, Color.TRANSPARENT) {
                app.removeDownload(ep)
            }
            TransferMode.QUEUED, TransferMode.DOWNLOADING ->
                d.action("trash", "Отменить загрузку: " + ep.title, d.downloadInk, Color.TRANSPARENT) {
                    app.downloads.cancel(ep)
                }
            TransferMode.FAILED -> d.action("trash", "Очистить загрузку: " + ep.title, d.downloadInk, Color.TRANSPARENT) {
                app.removeDownload(ep)
            }
            TransferMode.NONE -> return
        }
        d.add(row, action, 48, 48)
    }

    private fun dragHandle(row: LinearLayout, episode: Podcast.Episode) {
        val key = episodeKey(episode)
        val handle = d.add(row, d.action("reorder", "Порядок загрузки: " + episode.title, d.accent, Color.TRANSPARENT) {
            app.chooseDownloadPosition(episode)
        }, 48, 48)
        handle.setOnLongClickListener {
            handle.startDragAndDrop(ClipData.newPlainText("castflow-download-order", ""),
                View.DragShadowBuilder(row), Drag(key), 0)
        }
        row.setOnDragListener { _, event ->
            val source = event.localState as? Drag ?: return@setOnDragListener false
            if (source.key == key) return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_ENTERED -> row.alpha = 0.72f
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DRAG_ENDED -> row.alpha = 1f
                DragEvent.ACTION_DROP -> app.reorderDownloads(source.key, key)
            }
            true
        }
    }

    private fun navigation() {
        val nav = d.line(shell, d.box(true))
        nav.setBackgroundColor(d.card)
        // Four tabs share the width; large system text may wrap without truncation.
        val largeText = app.resources.configuration.fontScale > 1.3f
        d.pad(nav, if (largeText) 2 else 10, 2)
        val labels = arrayOf("Подписки", "Лента", "Загрузки", "Каталог")
        val glyphs = arrayOf("subscriptions", "feed", "download", "search")
        val selected = if (app.catalogOpen) 3 else if (app.offlineShelf) 2 else if (app.timeline) 1 else 0
        for (i in labels.indices) {
            val active = i == selected
            val name = labels[i]
            val tab = d.add(nav, d.box(false), 0, AUTO, 1f)
            tab.minimumWidth = d.dp(48)
            d.tap(tab, Color.TRANSPARENT, 22, name) {
                when (i) { 3 -> app.openCatalog(); 2 -> app.downloaded(); else -> app.section(i == 1) }
            }
            tab.gravity = Gravity.CENTER
            tab.isSelected = active
            val color = if (active) d.accent else d.muted
            val icon = d.add(tab, d.symbol(glyphs[i], color), 44, 25)
            if (active) icon.background = d.rounded(d.tint, 12)
            d.gap(tab, 3)
            d.add(tab, d.label(name, 13, color, active).apply {
                gravity = Gravity.CENTER; maxLines = 2
            }, ALL, AUTO)
        }
    }

    fun bindDownload(key: String, structural: Boolean) {
        previewDownload?.let { (episode, button) ->
            if (key.isEmpty() || key in episodeKeys(episode)) button.bind(app.downloads.view(episode))
        }
        if (structural && app.offlineShelf && app.preview == null && !app.expanded && !app.adding && app.channel == null) {
            show(scroll?.scrollY ?: 0)
        } else if (key.isEmpty()) {
            transfers.values.forEach { (episode, label) -> renderTransfer(episode, label) }
        } else {
            transfers.values.filter { (episode, _) -> key in episodeKeys(episode) }
                .forEach { (episode, label) -> renderTransfer(episode, label) }
        }
    }

    private fun renderTransfer(episode: Podcast.Episode, label: TextView) {
        val status = app.downloads.view(episode)
        val text = when (status.mode) {
            TransferMode.NONE -> ""
            TransferMode.QUEUED -> "В очереди"
            TransferMode.DOWNLOADING -> if (status.total > 0)
                "Скачиваем: " + ((status.bytes * 100L / status.total).coerceIn(0L, 100L)) + "%"
                else "Скачиваем: " + (status.bytes / 1024L) + " КБ"
            TransferMode.READY -> if (playerDownload != null) "Скачано" else ""
            TransferMode.FAILED -> status.reason.orEmpty().ifBlank { DOWNLOAD_STOPPED }
        }
        (label.tag as? Design.Symbol)?.let { marker ->
            marker.visibility = when (status.mode) {
                TransferMode.READY -> {
                    marker.set("saved", "Скачано", d.offlineInk)
                    View.VISIBLE
                }
                TransferMode.NONE -> {
                    marker.set("available", "Доступно для скачивания", d.downloadInk)
                    View.VISIBLE
                }
                else -> View.GONE
            }
        }
        playerDownload?.let { button ->
            val icon = when (status.mode) {
                TransferMode.READY -> "downloaded"
                TransferMode.QUEUED, TransferMode.DOWNLOADING -> "stop"
                TransferMode.FAILED -> "refresh"
                TransferMode.NONE -> "download"
            }
            button.set(icon, if (text.isBlank()) "Загрузка выпуска" else "Загрузка выпуска. $text")
        }
        label.setTextColor(when {
            playerDownload == null && app.library.listenedTo(episode) -> d.listenedInk
            status.mode == TransferMode.FAILED -> d.error
            else -> d.muted
        })
        label.text = text
        label.visibility = if (text.isEmpty() || (playerDownload != null && status.mode == TransferMode.READY))
            View.GONE else View.VISIBLE
    }

    private fun bindRowPlayback(control: RowPlayback) {
        val selected = control.episode.same(app.player.episode)
        val waiting = selected && (app.player.loading || app.playbackPending)
        val active = waiting || selected && app.player.playing
        val action = when {
            waiting -> "Отменить запуск выпуска"
            active -> "Пауза выпуска"
            control.downloaded && app.downloads.offline(control.episode) == null -> "Выпуск ещё не скачан"
            else -> "Воспроизвести выпуск"
        }
        control.button.contentDescription = "$action: ${control.episode.title}"
        control.glyph.visibility = if (!control.hasCover || active) View.VISIBLE else View.GONE
        control.glyph.set(if (active) "pause" else "play", "")
    }

    fun bindPlayer(structural: Boolean) {
        if (structural && app.expanded && shownEpisode !== app.player.episode) {
            refreshEpisodes()
            return
        }
        panel?.bind(structural)
        if (!structural) return
        rowPlayback.forEach(::bindRowPlayback)
        val (episode, button) = previewPlay ?: return
        val selected = episode.same(app.player.episode)
        val name = if (selected) PlayerPanel.action(app.player, app.playbackPending) else "Воспроизвести"
        button.text = when (name) {
            "Воспроизвести" -> "Слушать"
            "Отменить запуск воспроизведения" -> "Пауза"
            else -> name
        }
        button.contentDescription = name + ": " + episode.title
    }
}
