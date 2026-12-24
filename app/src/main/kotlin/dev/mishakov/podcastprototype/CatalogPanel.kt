// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.content.res.ColorStateList
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.ViewGroup
import android.widget.Button
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ArrayAdapter
import android.widget.ProgressBar
import android.widget.ScrollView
import java.io.InterruptedIOException
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import dev.mishakov.podcastprototype.Design.Companion.ALL
import dev.mishakov.podcastprototype.Design.Companion.AUTO

/** Independent catalog presentation; no library/audio state is written before a user subscribes. */
internal class CatalogPanel(
    private val app: MainActivity, private val d: Design,
    private val client: CatalogClient, private val transport: Transport
) {
    private val prefs = app.getSharedPreferences("catalog-preferences", 0)
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val generation = AtomicInteger()
    private var task: Future<*>? = null
    private var scheduled: Runnable? = null
    private var closed = false
    private var active = false
    private var query = ""
    private var country = prefs.getString("country", "RU")?.takeIf { it in Locale.getISOCountries() } ?: "RU"
    private var genre: Int? = null
    private var result: CatalogResult? = null
    private var loading = false
    private var error: String? = null
    private var selection: CatalogEntry? = null
    private var details: Podcast? = null
    private var detailError: String? = null
    private var detailLoading = false
    private var subscribing = false
    private var subscribeMessage: String? = null
    private var body: LinearLayout? = null
    private var clearCovers: (() -> Unit)? = null
    private var cover: ((Design.Artwork, String) -> Design.Artwork)? = null
    private var scanCovers: (() -> Unit)? = null
    val hasDetail get() = selection != null
    private val ru = Locale.forLanguageTag("ru")
    private val date = DateTimeFormatter.ofPattern("d MMM, HH:mm", ru).withZone(ZoneId.systemDefault())
    private val day = DateTimeFormatter.ofPattern("d MMM yyyy", ru).withZone(ZoneId.systemDefault())

    fun enter() { active = true; selection = null; details = null; refresh() }
    fun leave() { active = false; cancel(); subscribing = false; selection = null; details = null; detach() }
    fun close() { closed = true; leave(); worker.shutdownNow() }
    fun detach() { body = null; clearCovers = null; cover = null; scanCovers = null }
    fun closeDetail() {
        cancel(); subscribing = false; selection = null; details = null; detailError = null; detailLoading = false
        if (result == null && error == null) refresh()
    }
    private fun cancel(): Int {
        scheduled?.let(ui::removeCallbacks); scheduled = null
        task?.cancel(true); task = null
        return generation.incrementAndGet()
    }
    private fun valid(token: Int) = !closed && active && generation.get() == token && !Thread.currentThread().isInterrupted
    private fun reply(token: Int, action: () -> Unit) { ui.post { if (valid(token)) action() } }
    private fun refresh(delay: Long = 0) {
        val token = cancel()
        error = null; subscribeMessage = null; result = null; subscribing = false
        val term = query.trim()
        loading = term.isEmpty() || term.length >= 2
        render()
        if (!active || !loading) return
        val cc = country; val category = genre
        val run = Runnable {
            if (!valid(token)) return@Runnable
            task = worker.submit {
                try {
                    val next = if (term.isEmpty()) client.popular(cc, category) { !valid(token) }
                        else client.search(term, cc, category) { !valid(token) }
                    reply(token) { result = next; loading = false; render() }
                } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                catch (_: InterruptedIOException) { reply(token) { loading = false; error = "Не удалось получить данные каталога. Повторите позже."; render() } }
                catch (e: Exception) {
                    reply(token) { loading = false; error = if (e is CatalogException) e.message
                        else "Не удалось получить данные каталога. Проверьте подключение."; render() }
                }
            }
        }
        scheduled = run
        ui.postDelayed(run, delay)
    }

    fun toolbar(shell: LinearLayout) {
        val header = d.line(shell, d.box(true)); d.pad(header, 12, 0); header.minimumHeight = d.dp(if (hasDetail) 48 else 44)
        if (hasDetail) d.add(header, d.action("back", "Назад", d.text, Color.TRANSPARENT, app::goBack), 48, 48)
        d.add(header, d.title(if (hasDetail) "Подкаст" else "Каталог", 23, d.text, 2), 0, AUTO, 1f)
        if (hasDetail) return
        val controls = d.line(shell, d.box(false)); d.pad(controls, 12, 0)
        val search = d.line(controls, d.box(true)).apply {
            tag = "catalog-search"; minimumHeight = d.dp(48)
            background = InsetDrawable(d.rounded(d.card, 9), 0, d.dp(3), 0, d.dp(3))
            setPadding(0, 0, 0, 0)
        }
        d.add(search, d.symbol("search", d.accent), 34, 48)
        val field = d.add(search, EditText(app).apply {
            setSingleLine(true); inputType = InputType.TYPE_CLASS_TEXT
            filters = arrayOf(android.text.InputFilter.LengthFilter(200))
            setTextColor(d.text); setHintTextColor(d.muted); textSize = 16f
            hint = "Название или автор"; background = null
            includeFontPadding = false; minimumHeight = d.dp(48); setPadding(0, 0, 0, 0)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(query); setSelection(text.length)
        }, 0, AUTO, 1f)
        d.add(search, d.action("close", "Очистить поиск", d.muted, Color.TRANSPARENT) { field.setText("") }, 48, 48)
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                query = s?.toString().orEmpty().take(200); refresh(700)
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        field.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) {
                app.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
                field.clearFocus(); refresh(); true
            } else false
        }
        val countryLine = d.line(controls, d.box(true))
        d.add(countryLine, d.label("Страна каталога", 13, d.muted), 0, AUTO, 1f)
        val countryButton = d.label("${countryName(country)}  ▾", 15, d.text, true)
        countryButton.gravity = Gravity.CENTER
        countryButton.maxWidth = d.dp((app.resources.configuration.screenWidthDp * .56f).toInt().coerceAtLeast(96))
        compactTap(countryButton, d.card, 7, 9, 0, 11, "Страна каталога: ${countryName(country)}", ::chooseCountry)
        countryButton.tag = "catalog-country"
        d.add(countryLine, countryButton, AUTO, AUTO)
        val chips = listOf(null to "Все", 1309 to "Кино", 1509 to "Видеоигры", 1533 to "Наука")
        val strip = d.line(controls, CatalogFlow(app, d.dp(4))).apply { tag = "catalog-categories" }
        for ((id, label) in chips + (Int.MIN_VALUE to moreLabel())) {
            val selected = id == genre || id == Int.MIN_VALUE && genre !in chips.map { it.first }
            val chip = d.label(label, 13, if (selected) d.accent else d.muted, selected)
            chip.gravity = Gravity.CENTER
            compactTap(chip, if (selected) d.tint else d.card, 7, 10, 2, 8, "Категория: $label") {
                if (id == Int.MIN_VALUE) chooseGenre() else setGenre(id)
            }
            chip.isSelected = selected
            strip.addView(chip, ViewGroup.LayoutParams(AUTO, AUTO))
        }
    }
    /** Background is deliberately smaller than its accessible, real touch/focus target. */
    private fun compactTap(view: View, color: Int, radius: Int, insetY: Int, insetX: Int,
                           paddingX: Int, description: String?, click: () -> Unit) {
        val ripple = ColorStateList.valueOf(if (d.dark) 0x25FFFFFF else 0x170F0F21)
        view.background = InsetDrawable(RippleDrawable(ripple, d.rounded(color, radius), d.rounded(Color.WHITE, radius)),
            d.dp(insetX), d.dp(insetY), d.dp(insetX), d.dp(insetY))
        view.minimumWidth = d.dp(48); view.minimumHeight = d.dp(48)
        view.setPadding(d.dp(paddingX), d.dp(insetY + 2), d.dp(paddingX), d.dp(insetY + 2))
        view.isFocusable = true
        if (description != null) view.contentDescription = description
        view.setOnClickListener { click() }
    }

    private fun compactCta(label: String, click: () -> Unit) = Button(app, null, android.R.attr.borderlessButtonStyle).apply {
        tag = "catalog-cta"
        setAllCaps(false); text = label; textSize = 16f; setTextColor(d.accent)
        transformationMethod = null; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        stateListAnimator = null; includeFontPadding = false; minHeight = d.dp(48); gravity = Gravity.CENTER
        compactTap(this, d.tint, 8, 7, 0, 12, null, click)
    }

    private fun catalogAction(checked: Boolean, label: String, click: () -> Unit): View = CatalogMark(app, checked, d.accent).apply {
        tag = "catalog-row-action"
        d.tap(this, Color.TRANSPARENT, 8, label, click)
        minimumWidth = d.dp(48)
    }

    private fun countryName(code: String) = Locale("", code).getDisplayCountry(ru).ifBlank { code }
    private fun moreLabel() = if (genre != null && genre !in setOf(1309,1509,1533)) CatalogCategories.label(genre) else "Ещё"
    private fun setGenre(id: Int?) { genre = id; refresh(); app.catalogDetailChanged() }
    private fun chooseGenre() {
        val entries = CatalogCategories.items
        val labels = listOf("Все") + entries.map { (if (it.parentId == null) "" else "    ") + it.label }
        val checked = entries.indexOfFirst { it.id == genre } + 1
        val dialog = AlertDialog.Builder(app).setTitle("Категории Apple Podcasts")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, i ->
                dialog.dismiss(); setGenre(if (i == 0) null else entries[i-1].id)
            }.setNegativeButton("Отмена", null).create()
        dialog.show()
    }
    private fun chooseCountry() {
        val box = d.box(false); d.pad(box, 12, 8)
        val field = d.line(box, EditText(app).apply { hint = "Найти страну"; setSingleLine(true) })
        val codes = Locale.getISOCountries().sortedBy { countryName(it) }
        var filtered = codes
        val adapter = ArrayAdapter(app, android.R.layout.simple_list_item_1,
            filtered.map { "${countryName(it)} · $it" }.toMutableList())
        val list = d.add(box, ListView(app).apply { this.adapter = adapter }, ALL, 350)
        val alert = AlertDialog.Builder(app).setTitle("Страна каталога").setView(box).setNegativeButton("Отмена", null).create()
        list.setOnItemClickListener { _, _, index, _ ->
            country = filtered[index]; prefs.edit().putString("country", country).apply()
            alert.dismiss(); refresh(); app.catalogDetailChanged()
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val needle = s.toString().trim(); filtered = codes.filter { countryName(it).contains(needle,true) || it.contains(needle,true) }
                adapter.clear(); adapter.addAll(filtered.map { "${countryName(it)} · $it" }); adapter.notifyDataSetChanged()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        alert.show()
    }

    fun attach(root: LinearLayout, clear: () -> Unit, cover: (Design.Artwork,String) -> Design.Artwork, scan: () -> Unit) {
        body = root; clearCovers = clear; this.cover = cover; scanCovers = scan; render()
    }
    private fun subscribed(entry: CatalogEntry): String? = safeUrl(entry.feedUrl)?.let(app.library::sourceFor)
    private fun updateResolved(resolved: CatalogEntry) {
        result = result?.let { snapshot -> snapshot.copy(entries = snapshot.entries.map { if (it.id == resolved.id) resolved.copy(rank = it.rank) else it }) }
    }
    private fun safeUrl(url: String): String? = try { Link.https(url) } catch (_: Exception) { null }
    private fun art(title: String, publisher: String): Design.Artwork {
        // The independent catalog does not have confirmed Apple promo-art rights.
        // Neutral local placeholder for unknown shows; publisher's original RSS artwork when known.
        val view = Design.Artwork(app, if (publisher.isBlank()) null else title, false)
        return if (publisher.isNotBlank()) cover?.invoke(view, publisher) ?: view else view
    }
    private fun render() {
        val root = body ?: return
        clearCovers?.invoke(); root.removeAllViews()
        if (hasDetail) renderDetail(root) else renderList(root)
        scanCovers?.invoke()
    }
    private fun renderList(root: LinearLayout) {
        val isSearch = query.isNotBlank()
        val heading = d.line(root, d.box(true))
        d.add(heading, d.title(if (isSearch) "Результаты поиска" else "Популярное", 20, d.text, 2), 0, AUTO, 1f)
        d.add(heading, d.label("Apple Podcasts", 12, d.muted), AUTO, AUTO)
        val qualifier = if (isSearch && genre != null) " · в найденных результатах" else ""
        d.line(root, d.label("${countryName(country)} · ${CatalogCategories.label(genre)}$qualifier", 13, d.muted))
        d.gap(root, 4)
        subscribeMessage?.let { d.line(root, d.label(it, 14, d.muted)); d.gap(root, 6) }
        if (loading) { progress(root, "Загрузка каталога…"); return }
        if (error != null) { message(root, if (isSearch) "Поиск недоступен" else "Рейтинг недоступен", error.orEmpty()) { refresh() }; return }
        if (isSearch && query.trim().length < 2) { d.line(root, d.label("Введите не менее двух символов.", 15, d.muted)); return }
        val data = result ?: return
        if (data.stale) d.line(root, d.label("Сохранённые данные от ${date.format(Instant.ofEpochMilli(data.receivedAt))}. Не удалось обновить.", 13, d.muted))
        if (data.entries.isEmpty()) { message(root, "Ничего не найдено", "Попробуйте другой запрос или измените категорию.", null); return }
        for (entry in data.entries) {
            val source = subscribed(entry)
            val current = source?.let(app.library.shows::get)
            val row = d.line(root, d.box(true)).apply { tag = "catalog-row" }; d.pad(row, 2, 7)
            val main = d.add(row, d.box(true), 0, AUTO, 1f)
            d.add(main, art(entry.title, current?.artwork.orEmpty()).apply { tag = "catalog-cover" }, 46, 46); d.gap(main, 8)
            val labels = d.add(main, d.box(false), 0, AUTO, 1f)
            d.line(labels, d.title(entry.title, 16, d.text, 3)); d.gap(labels, 2)
            if (entry.author.isNotBlank()) d.line(labels, d.title(entry.author, 13, d.muted, 2))
            if (!entry.feedResolved) d.line(labels, d.label("RSS ещё не проверен", 12, d.muted))
            else if (safeUrl(entry.feedUrl) == null) d.line(labels, d.label("Нет публичного RSS", 12, d.muted))
            d.tap(main, Color.TRANSPARENT, 8, "Открыть: ${entry.title}") { open(entry) }
            val action = if (source != null) "Подписка есть: ${entry.title}" else "Подписаться: ${entry.title}"
            if (source != null || !entry.feedResolved || safeUrl(entry.feedUrl) != null) {
                val plus = d.add(row, catalogAction(source != null, action) {
                    if (source != null) app.openCatalogExisting(source) else subscribe(entry)
                }, 48, 48)
                plus.isEnabled = !subscribing; plus.alpha = if (subscribing) .5f else 1f
            }
            divider(root)
        }
    }
    private fun progress(root: LinearLayout, label: String) {
        val row = d.line(root, d.box(true)); d.pad(row, 0, 12); d.add(row, ProgressBar(app), 32, 32); d.gap(row, 12)
        d.add(row, d.label(label, 15, d.muted), 0, AUTO, 1f)
    }
    private fun message(root: LinearLayout, heading: String, text: String, retry: (() -> Unit)?) {
        d.gap(root, 6); d.line(root, d.title(heading, 19, d.text, 2)); d.gap(root, 4)
        d.line(root, d.label(text, 15, d.muted)); retry?.let { d.gap(root, 4); d.line(root, compactCta("Повторить", it)) }
    }
    private fun divider(root: LinearLayout) { d.add(root, View(app).apply { setBackgroundColor(d.outline) }, ALL, 1) }
    private fun open(entry: CatalogEntry) {
        subscribed(entry)?.let { app.openCatalogExisting(it); return }
        if (subscribing) return
        app.rememberCatalogPosition(); subscribeMessage = null
        selection = entry; details = null; detailError = null; detailLoading = true
        app.catalogDetailChanged(); loadDetail(entry)
    }
    private fun loadDetail(entry: CatalogEntry) {
        val token = cancel(); detailLoading = true; detailError = null; render()
        val cc = country
        task = worker.submit {
            try {
                val resolved = resolve(entry, cc, token)
                val url = safeUrl(resolved.feedUrl)
                if (url == null) {
                    reply(token) { selection = resolved; updateResolved(resolved); detailLoading = false; detailError = "Публичный RSS недоступен."; render() }; return@submit
                }
                val show = transport.feedWhile(url, { valid(token) }, { valid(token) })
                reply(token) { selection = resolved; updateResolved(resolved); details = show; detailLoading = false; render() }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            catch (_: InterruptedIOException) { reply(token) { detailLoading = false; detailError = "Не удалось прочитать RSS. Повторите позже."; render() } }
            catch (e: Exception) { reply(token) { detailLoading = false; detailError = Problem.message(e,"Не удалось получить публичный RSS."); render() } }
        }
    }
    private fun resolve(entry: CatalogEntry, cc: String, token: Int): CatalogEntry =
        if (entry.feedResolved) entry else client.resolve(entry.id, cc) { !valid(token) } ?: entry.copy(feedResolved = true)
    private fun renderDetail(root: LinearLayout) {
        val entry = selection ?: return
        val show = details
        val row = d.line(root, d.box(true)); d.pad(row, 0, 2)
        d.add(row, art(entry.title, show?.artwork.orEmpty()), 76, 76); d.gap(row, 10)
        val labels = d.add(row, d.box(false), 0, AUTO, 1f)
        d.line(labels, d.title(show?.title ?: entry.title, 22, d.text, 4)); d.gap(labels, 2)
        if (entry.author.isNotBlank()) d.line(labels, d.label(entry.author, 14, d.muted))
        d.gap(root, 2)
        val existing = subscribed(entry) ?: show?.confirmedRssAlias?.let(app.library::sourceFor)
        if (existing != null) d.line(root, compactCta("Открыть подписку") { app.openCatalogExisting(existing) })
        else if (safeUrl(entry.feedUrl) != null || !entry.feedResolved) {
            val btn = d.line(root, compactCta(if (subscribing) "Проверяем подписку…" else "+ Подписаться") { subscribe(entry) })
            btn.isEnabled = !subscribing && !detailLoading; btn.alpha = if (btn.isEnabled) 1f else .55f
        }
        subscribeMessage?.let { d.gap(root, 6); d.line(root, d.label(it, 14, d.muted)) }
        val apple = safeApple(entry.appleUrl)
        if (apple != null) {
            val link = d.line(root, d.label("Открыть в Apple Podcasts", 14, d.accent, true)); link.gravity = Gravity.CENTER_VERTICAL
            d.tap(link, Color.TRANSPARENT, 8, null) {
                try { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apple)).addCategory(Intent.CATEGORY_BROWSABLE)) }
                catch (_: Exception) { }
            }
        }
        if (detailLoading) { progress(root, "Загрузка публичного RSS…"); return }
        if (detailError != null) {
            message(root, "RSS недоступен", detailError.orEmpty()) { loadDetail(entry) }
            val manual = d.line(root, d.label("Добавить RSS вручную", 15, d.accent,true)); manual.gravity = Gravity.CENTER_VERTICAL
            d.tap(manual, Color.TRANSPARENT, 8, null, app::addScreen); return
        }
        if (show == null) return
        val description = EpisodeDescription.plain(show.description)
        if (description.isNotBlank()) { d.gap(root, 3); d.line(root, d.title("О подкасте", 18, d.text, 2)); d.gap(root, 4); d.line(root, d.label(description, 15, d.muted)); d.gap(root, 6) }
        divider(root); d.gap(root, 6); d.line(root, d.title("Выпуски", 20, d.text, 2))
        d.line(root, d.label("Прослушивание и загрузка — после подписки.", 13, d.muted)); d.gap(root,4)
        for (episode in show.episodes.sortedByDescending { it.published }) {
            val ep = d.line(root, d.box(true)); d.pad(ep, 2, 4)
            d.add(ep, d.symbol("feed", d.accent), 32, 40); d.gap(ep,6)
            val text = d.add(ep, d.box(false), 0, AUTO, 1f)
            d.line(text, d.title(episode.title, 15, d.text, 3))
            val metadata = listOfNotNull(episode.published.takeIf { it > 0 }?.let { day.format(Instant.ofEpochMilli(it)) },
                episode.seconds.takeIf { it > 0 }?.let { "${it / 60} мин" }).joinToString(" · ")
            if (metadata.isNotBlank()) { d.gap(text,2); d.line(text, d.label(metadata, 13, d.muted)) }
            val description = EpisodeDescription.plain(episode.description)
            if (description.isNotBlank()) d.tap(ep, Color.TRANSPARENT, 6, "Сведения: ${episode.title}") {
                AlertDialog.Builder(app).setTitle(episode.title).setMessage(description).setPositiveButton("Закрыть", null).show()
            }
            divider(root)
        }
    }
    private fun safeApple(raw: String): String? = safeUrl(raw)?.takeIf { Uri.parse(it).host == "podcasts.apple.com" }

    /** Exact and already-verified aliases first. One title candidate merely triggers proof, never a merge. */
    private fun subscribe(entry: CatalogEntry) {
        if (subscribing) return
        subscribed(entry)?.let { app.openCatalogExisting(it); return }
        val token = cancel(); val cc = country; val initial = app.library
        val preview = details?.takeIf { selection?.id == entry.id }
        subscribing = true; subscribeMessage = "Проверяем RSS и подписку…"; render()
        task = worker.submit {
            try {
                val resolved = resolve(entry, cc, token)
                val address = safeUrl(resolved.feedUrl) ?: throw Problem("Публичный RSS недоступен. Добавьте RSS вручную.")
                val knownSource = initial.sourceFor(address)
                if (knownSource != null) {
                    reply(token) { updateResolved(resolved); subscribing = false; subscribeMessage = "Подписка уже есть"; render() }
                    return@submit
                }
                val show = preview?.takeIf { it.source == address } ?: transport.feedWhile(address, { valid(token) }, { valid(token) })
                val urls = setOfNotNull(show.source, show.confirmedRssAlias)
                var existing = urls.firstNotNullOfOrNull(initial::sourceFor)
                val matches = initial.shows.values.filter { it.title.trim().equals(show.title.trim(), true) || it.title.trim().equals(entry.title.trim(), true) }
                if (existing == null && matches.isNotEmpty()) {
                    if (matches.size != 1) throw Problem("Есть несколько похожих подписок. Добавление остановлено: проверьте RSS вручную.")
                    val candidate = matches.single()
                    val old = transport.feedWhile(candidate.source, { valid(token) }, { valid(token) })
                    val oldUrls = setOfNotNull(old.source, old.confirmedRssAlias)
                    if (urls.intersect(oldUrls).isEmpty()) throw Problem("Не удалось подтвердить, что RSS отличается от существующей подписки. Добавление остановлено.")
                    existing = candidate.source
                }
                val confirmed = if (existing != null) urls else emptySet()
                reply(token) {
                    updateResolved(resolved)
                    if (selection?.id == entry.id) { selection = resolved; details = show }
                    app.saveCatalog(show, existing, confirmed) { source, problem ->
                        subscribing = false
                        subscribeMessage = if (problem != null) problem else if (source != null) "Подписка сохранена" else "Не удалось сохранить подписку"
                        if (active) render()
                    }
                }
            } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            catch (e: Exception) { reply(token) { subscribing = false; subscribeMessage = Problem.message(e,"Не удалось проверить подписку. Повторите позже."); render() } }
        }
    }
}
/** Natural-size chips flow into another row when measured width or font scale requires it. */
private class CatalogFlow(context: android.content.Context, private val gap: Int) : ViewGroup(context) {
    private data class Row(val views: List<View>, val height: Int, val width: Int)
    private var rows = emptyList<Row>()
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val measured = mutableListOf<Row>(); var children = mutableListOf<View>(); var rowWidth = 0; var rowHeight = 0
        fun finish() {
            if (children.isNotEmpty()) measured.add(Row(children.toList(), rowHeight, rowWidth))
            children = mutableListOf(); rowWidth = 0; rowHeight = 0
        }
        for (i in 0 until childCount) {
            val child = getChildAt(i); if (child.visibility == View.GONE) continue
            child.measure(MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (children.isNotEmpty() && rowWidth + gap + child.measuredWidth > available) finish()
            if (children.isNotEmpty()) rowWidth += gap
            rowWidth += child.measuredWidth; rowHeight = maxOf(rowHeight, child.measuredHeight); children.add(child)
        }
        finish(); rows = measured
        setMeasuredDimension(resolveSize(rows.maxOfOrNull { it.width } ?: 0, widthMeasureSpec), resolveSize(rows.sumOf { it.height }, heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        var y = 0
        for (row in rows) {
            var x = 0
            for (v in row.views) {
                val t = y + (row.height - v.measuredHeight) / 2
                v.layout(x, t, x + v.measuredWidth, t + v.measuredHeight); x += v.measuredWidth + gap
            }
            y += row.height
        }
    }
}

/** Catalog-only bare + / tick. Drawing size is not the touch target size. */
private class CatalogMark(context: android.content.Context, private val checked: Boolean, color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = Paint.Style.STROKE; strokeWidth = resources.displayMetrics.density * 2f
        strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
    override fun onDraw(canvas: Canvas) {
        val density = resources.displayMetrics.density; val x = width / 2f; val y = height / 2f
        if (checked) {
            val path = Path().apply { moveTo(x - 9 * density, y); lineTo(x - 3 * density, y + 6 * density); lineTo(x + 10 * density, y - 7 * density) }
            canvas.drawPath(path, paint)
        } else {
            canvas.drawLine(x - 10 * density, y, x + 10 * density, y, paint)
            canvas.drawLine(x, y - 10 * density, x, y + 10 * density, paint)
        }
    }
}
