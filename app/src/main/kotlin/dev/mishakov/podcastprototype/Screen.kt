// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.content.ClipData
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.DragEvent
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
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

    private val buttons = mutableMapOf<Podcast.Episode, Design.Symbol>()
    private val transfers = mutableMapOf<String, Pair<Podcast.Episode, TextView>>()
    private val history = ArrayDeque<Pair<Int, Int>>()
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
        history.push((scroll?.scrollY ?: 0) to limit)
        limit = PAGE
    }

    fun restore() {
        val (y, size) = history.pollFirst() ?: (0 to PAGE)
        limit = size
        show(y)
    }

    fun reset() {
        limit = PAGE
        history.clear()
        show(0)
    }

    fun refreshEpisodes() { show(scroll?.scrollY ?: 0) }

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
        clearVisibleCovers()
        rowCovers.clear()
        coversReady = false
        shell.removeAllViews()
        buttons.clear()
        transfers.clear()
        submit = null
        address = null
        message = null
        refresh = null
        val controls = PlayerPanel(app, d)
        panel = controls
        val current = app.channel?.let { app.library.shows[it] }
        shownEpisode = app.player.episode
        val expanded = app.expanded && shownEpisode != null
        when {
            expanded -> header("Сейчас играет", "down")
            app.adding -> header("Новый подкаст", "back")
            current != null -> header("Подкаст", "back", current)
            else -> header(when {
                app.offlineShelf -> "Загрузки"
                app.timeline -> "Лента"
                else -> "Подписки"
            })
        }
        val target = d.add(shell, ScrollView(app), ALL, 0, 1f)
        scroll = target
        target.setOnScrollChangeListener { _, _, _, _, _ -> if (scroll === target) queueCovers() }
        target.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> if (scroll === target) queueCovers() }
        target.isVerticalScrollBarEnabled = false
        body = d.box(false)
        body.setPadding(d.dp(18), d.dp(8), d.dp(18), d.dp(20))
        target.addView(body, FrameLayout.LayoutParams(ALL, AUTO))
        if (expanded) {
            controls.large(body)
            app.player.episode?.let { episode ->
                d.gap(body, 12)
                d.line(body, d.cta("Описание выпуска") { app.describe(episode) })
                d.gap(body, 6)
                val status = d.line(body, d.label("", 13, d.muted))
                transfers[episodeKey(episode)] = episode to status
                renderTransfer(episode, status)
                d.line(body, d.cta("Загрузка выпуска") { app.episodeActions(episode) })
            }
        } else {
            when {
                app.adding || app.library.shows.isEmpty() -> {
                    editor()
                    if (!app.adding) opmlEntry()
                }
                current != null -> {
                    details(current)
                    filterEpisodes(current.episodes, false)
                }
                app.offlineShelf -> {
                    val stored = app.library.feed.filter { app.downloads.view(it).mode != TransferMode.NONE }
                    if (stored.isEmpty()) {
                        d.gap(body, 10)
                        d.line(body, d.title("Пока нет загрузок", 22, d.text, 2))
                        d.gap(body, 8)
                        d.line(body, d.label("Откройте меню выпуска и нажмите «Скачать», чтобы слушать без интернета.", 16, d.muted))
                    } else episodes(app.orderedDownloads(stored), true, true)
                }
                app.timeline -> filterEpisodes(app.library.feed, true)
                else -> {
                    opmlEntry()
                    app.library.shows.values.forEach(::subscription)
                }
            }
            if (!app.adding) {
                controls.small(shell)
                if (current == null && app.library.shows.isNotEmpty()) navigation()
            }
        }
        bindPlayer(true)
        target.post {
            if (scroll === target) {
                if (y != 0) target.scrollTo(0, y)
                coversReady = true
                queueCovers()
            }
        }
    }

    private fun header(name: String, back: String? = null, show: Podcast? = null) {
        val bar = d.line(shell, d.box(true))
        bar.setPadding(d.dp(if (back == null) 20 else 6), d.dp(8), d.dp(12), d.dp(6))
        bar.minimumHeight = d.dp(68)
        if (back != null) {
            d.add(bar, d.action(back, "Назад", d.text, Color.TRANSPARENT, app::goBack), 48, 48)
            d.gap(bar, 4)
        }
        val heading = d.add(bar, d.title(name, if (back == null) 28 else 21, d.text, 2), 0, AUTO, 1f)
        if (Build.VERSION.SDK_INT >= 28) heading.isAccessibilityHeading = true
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
            if (app.library.shows.isNotEmpty()) {
                d.add(bar, d.action("add", "Добавить подкаст", d.buttonText, d.accent, app::addScreen), 48, 48)
            }
            d.add(bar, d.action("info", "О приложении", d.text, Color.TRANSPARENT, app::about), 48, 48)
        }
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
        d.line(body, d.label("Только RSS 2.0 по HTTPS. Выпуски не начнут играть сами.", 13, d.muted))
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
        else refresh?.set("refresh", "Обновить выпуски")
        message?.let {
            it.setTextColor(d.muted)
            it.text = if (busy) "Загружаем выпуски…" else ""
            it.visibility = if (busy) View.VISIBLE else View.GONE
        }
    }

    fun warning(reason: String) {
        val line = message ?: return
        line.setTextColor(d.error)
        line.text = reason
        line.visibility = View.VISIBLE
        line.post { line.requestRectangleOnScreen(Rect(0, 0, line.width, line.height)) }
    }

    private fun subscription(show: Podcast) {
        val row = d.line(body, d.box(true))
        d.tap(row, d.card, 22, null) { app.details(show) }
        d.pad(row, 14, 14)
        d.add(row, rowCover(Design.Artwork(app, show.title, false), "", show.artwork, true), 64, 64)
        d.gap(row, 14)
        val names = d.add(row, d.box(false), 0, AUTO, 1f)
        d.line(names, d.title(show.title, 18, d.text, 2))
        d.gap(names, 5)
        d.line(names, d.label(if (show.episodes.isEmpty()) "Обновите, чтобы загрузить выпуски"
            else count(show.episodes.size), 14, d.muted))
        d.add(row, d.symbol("right", d.muted), 24, 24)
        d.gap(body, 12)
    }

    private fun details(show: Podcast) {
        val hero = d.line(body, d.box(true))
        d.add(hero, app.showArtwork(show), 84, 84)
        d.gap(hero, 16)
        val names = d.add(hero, d.box(false), 0, AUTO, 1f)
        d.line(names, d.title(show.title, 21, d.text, 4))
        d.gap(names, 7)
        d.line(names, d.label(if (show.episodes.isEmpty()) "Обновите, чтобы загрузить выпуски"
            else count(show.episodes.size), 14, d.muted))
        d.gap(body, 21)
        message = note()
        d.line(body, d.title("Выпуски", 19, d.text, 2))
        d.gap(body, 13)
    }

    private fun opmlEntry() {
        val entry = d.line(body, d.label("Импорт и экспорт OPML", 15, d.accent, true))
        entry.gravity = Gravity.CENTER_VERTICAL
        d.pad(entry, 14, 3)
        d.tap(entry, d.tint, 13, null, app::showOpml)
        d.gap(body, 10)
    }

    private fun filterEpisodes(items: List<Podcast.Episode>, showPodcast: Boolean) {
        val row = d.line(body, d.box(true))
        for ((label, onlyNew) in listOf("Все" to false, "Новые" to true)) {
            val selected = app.newOnly == onlyNew
            val option = d.add(row, d.label(label, 15, if (selected) d.accent else d.text, selected), 0, 48, 1f)
            option.gravity = Gravity.CENTER
            option.isSelected = selected
            d.tap(option, if (selected) d.tint else Color.TRANSPARENT, 12, label) {
                app.chooseNewOnly(onlyNew)
            }
        }
        d.gap(body, 10)
        val filtered = if (app.newOnly) items.filterNot(app.library::listenedTo) else items
        if (filtered.isEmpty()) {
            d.line(body, d.label(if (items.isNotEmpty()) "Нет новых выпусков."
                else "Пока нет выпусков. Обновите подписку, когда будет интернет.", 15, d.muted))
        }
        episodes(filtered, showPodcast)
    }

    private fun episodes(items: List<Podcast.Episode>, showPodcast: Boolean, downloaded: Boolean = false) {
        val movable = if (downloaded) app.audio.readyDownloads(items).mapTo(hashSetOf(), ::episodeKey) else emptySet()
        val end = minOf(limit, items.size)
        for (i in 0 until end) {
            val ep = items[i]
            val row = d.line(body, d.box(true))
            d.tap(row, d.card, 19, null) { app.play(ep, downloaded) }
            row.setPadding(d.dp(15), d.dp(14), d.dp(11), d.dp(14))
            val showArt = app.library.shows[ep.source]?.artwork.orEmpty()
            val art = rowCover(Design.Artwork(app, ep.show, false), ep.artwork, showArt, !downloaded)
            val compactArt = downloaded || app.resources.configuration.screenWidthDp < 360
            val edge = if (compactArt) 36 else 42
            d.add(row, art, edge, edge)
            d.gap(row, if (compactArt) 8 else 10)
            val labels = d.add(row, d.box(false), 0, AUTO, 1f)
            if (showPodcast) {
                d.line(labels, d.title(ep.show, 13, d.accent, 1))
                d.gap(labels, 4)
            }
            d.line(labels, d.title(ep.title, 16, d.text, 3))
            val day = if (ep.published == 0L) "" else
                date.format(Instant.ofEpochMilli(ep.published).atZone(ZoneId.systemDefault()))
            val length = if (ep.seconds <= 0) "" else PlayerPanel.clock(ep.seconds * 1000)
            val meta = listOf(day, length).filter { it.isNotEmpty() }.joinToString("   ·   ")
            if (meta.isNotEmpty()) {
                d.gap(labels, 7)
                d.line(labels, d.label(meta, 13, d.muted))
            }
            if (app.library.listenedTo(ep)) {
                d.gap(labels, 4)
                d.line(labels, d.label("Прослушано", 13, d.muted))
            }
            val status = d.line(labels, d.label("", 13, d.muted))
            status.setPadding(0, d.dp(5), 0, 0)
            transfers[episodeKey(ep)] = ep to status
            renderTransfer(ep, status)
            d.gap(row, 6)
            buttons[ep] = d.add(row, d.action("play", "Воспроизвести: " + ep.title, d.accent, d.tint) {
                app.play(ep, downloaded)
            }, 48, 48)
            d.add(row, d.action("more", "Действия выпуска: " + ep.title, d.text, Color.TRANSPARENT) {
                app.episodeActions(ep)
            }, 48, 48)
            if (movable.size > 1 && episodeKey(ep) in movable) dragHandle(row, ep)
            d.gap(body, 10)
        }
        if (end < items.size) d.line(body, d.cta("Ещё выпуски") {
            limit += PAGE
            show(scroll?.scrollY ?: 0)
        })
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
        d.pad(nav, 16, 6)
        val labels = arrayOf("Подписки", "Лента", "Загрузки")
        val glyphs = arrayOf("subscriptions", "feed", "download")
        val selected = if (app.offlineShelf) 2 else if (app.timeline) 1 else 0
        for (i in labels.indices) {
            val active = i == selected
            val name = labels[i]
            val tab = d.add(nav, d.box(false), 0, AUTO, 1f)
            d.tap(tab, Color.TRANSPARENT, 22, name) {
                if (i == 2) app.downloaded() else app.section(i == 1)
            }
            tab.gravity = Gravity.CENTER
            tab.isSelected = active
            val color = if (active) d.accent else d.muted
            val icon = d.add(tab, d.symbol(glyphs[i], color), 64, 32)
            if (active) icon.background = d.rounded(d.tint, 18)
            d.gap(tab, 3)
            d.add(tab, d.label(name, 13, color, active), AUTO, AUTO)
        }
    }

    fun bindDownload(key: String, structural: Boolean) {
        if (structural && app.offlineShelf && !app.expanded && !app.adding && app.channel == null) {
            show(scroll?.scrollY ?: 0)
        } else if (key.isEmpty()) {
            transfers.values.forEach { (episode, label) -> renderTransfer(episode, label) }
        } else {
            transfers[key]?.let { (episode, label) -> renderTransfer(episode, label) }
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
            TransferMode.READY -> "Скачано"
            TransferMode.FAILED -> status.reason.orEmpty().ifBlank { DOWNLOAD_STOPPED }
        }
        label.setTextColor(if (status.mode == TransferMode.FAILED) d.error else d.muted)
        label.text = text
        label.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    fun bindPlayer(structural: Boolean) {
        if (structural && app.expanded && shownEpisode !== app.player.episode) {
            refreshEpisodes()
            return
        }
        panel?.bind(structural)
        if (!structural) return
        for ((episode, button) in buttons) {
            val selected = episode.same(app.player.episode)
            val name = if (selected) PlayerPanel.action(app.player, app.playbackPending) else "Воспроизвести"
            button.set(if (selected) PlayerPanel.glyph(app.player, app.playbackPending) else "play", name + ": " + episode.title)
        }
    }
}
