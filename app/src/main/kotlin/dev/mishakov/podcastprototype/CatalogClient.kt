// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.util.AtomicFile
import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.TimeUnit

data class CatalogEntry(
    val id: String, val title: String, val author: String,
    val artwork: String, val appleUrl: String, val feedUrl: String,
    val genres: Set<Int>, val rank: Int? = null,
    val feedResolved: Boolean = true
)
data class CatalogResult(val entries: List<CatalogEntry>, val receivedAt: Long, val stale: Boolean = false)
data class CatalogCategory(val id: Int, val label: String, val parentId: Int?, internal val appleName: String)

/** Apple taxonomy: https://podcasters.apple.com/support/1691-apple-podcasts-categories
 * Public genre URLs identify separate Games (1507) and Video Games (1509).
 */
object CatalogCategories {
    val items: List<CatalogCategory> = buildList {
        fun group(id: Int, title: String, en: String, vararg children: Triple<Int, String, String>) {
            add(CatalogCategory(id, title, null, en))
            children.forEach { (child, name, english) -> add(CatalogCategory(child, name, id, english)) }
        }
        fun c(id: Int, ru: String, en: String) = Triple(id, ru, en)
        group(1301, "Искусство", "Arts", c(1482,"Книги","Books"), c(1402,"Дизайн","Design"), c(1459,"Мода и красота","Fashion & Beauty"), c(1306,"Еда","Food"), c(1405,"Исполнительские искусства","Performing Arts"), c(1406,"Изобразительное искусство","Visual Arts"))
        group(1321, "Бизнес", "Business", c(1410,"Карьера","Careers"), c(1493,"Предпринимательство","Entrepreneurship"), c(1412,"Инвестиции","Investing"), c(1491,"Управление","Management"), c(1492,"Маркетинг","Marketing"), c(1494,"Некоммерческие организации","Non-Profit"))
        group(1303, "Юмор", "Comedy", c(1496,"Комедийные интервью","Comedy Interviews"), c(1495,"Импровизация","Improv"), c(1497,"Стендап","Stand-Up"))
        group(1304, "Образование", "Education", c(1501,"Курсы","Courses"), c(1499,"Инструкции","How To"), c(1498,"Изучение языков","Language Learning"), c(1500,"Саморазвитие","Self-Improvement"))
        group(1483, "Художественные истории", "Fiction", c(1486,"Комедийные истории","Comedy Fiction"), c(1484,"Драма","Drama"), c(1485,"Научная фантастика","Science Fiction"))
        group(1511, "Государство", "Government")
        group(1487, "История", "History")
        group(1512, "Здоровье и фитнес", "Health & Fitness", c(1513,"Альтернативная медицина","Alternative Health"), c(1514,"Фитнес","Fitness"), c(1518,"Медицина","Medicine"), c(1517,"Психическое здоровье","Mental Health"), c(1515,"Питание","Nutrition"), c(1516,"Сексуальность","Sexuality"))
        group(1305, "Дети и семья", "Kids & Family", c(1519,"Образование для детей","Education for Kids"), c(1521,"Родительство","Parenting"), c(1522,"Домашние животные","Pets & Animals"), c(1520,"Истории для детей","Stories for Kids"))
        group(1502, "Досуг", "Leisure", c(1510,"Анимация и манга","Animation & Manga"), c(1503,"Автомобили","Automotive"), c(1504,"Авиация","Aviation"), c(1506,"Рукоделие","Crafts"), c(1507,"Игры","Games"), c(1505,"Хобби","Hobbies"), c(1508,"Дом и сад","Home & Garden"), c(1509,"Видеоигры","Video Games"))
        group(1310, "Музыка", "Music", c(1523,"Обсуждение музыки","Music Commentary"), c(1524,"История музыки","Music History"), c(1525,"Музыкальные интервью","Music Interviews"))
        group(1489, "Новости", "News", c(1490,"Бизнес-новости","Business News"), c(1526,"Ежедневные новости","Daily News"), c(1531,"Новости развлечений","Entertainment News"), c(1530,"Обсуждение новостей","News Commentary"), c(1527,"Политика","Politics"), c(1529,"Спортивные новости","Sports News"), c(1528,"Новости технологий","Tech News"))
        group(1314, "Религия и духовность", "Religion & Spirituality", c(1438,"Буддизм","Buddhism"), c(1439,"Христианство","Christianity"), c(1463,"Индуизм","Hinduism"), c(1440,"Ислам","Islam"), c(1441,"Иудаизм","Judaism"), c(1532,"Религия","Religion"), c(1444,"Духовность","Spirituality"))
        group(1533, "Наука", "Science", c(1538,"Астрономия","Astronomy"), c(1539,"Химия","Chemistry"), c(1540,"Науки о Земле","Earth Sciences"), c(1541,"Науки о жизни","Life Sciences"), c(1536,"Математика","Mathematics"), c(1534,"Естествознание","Natural Sciences"), c(1537,"Природа","Nature"), c(1542,"Физика","Physics"), c(1535,"Общественные науки","Social Sciences"))
        group(1324, "Общество и культура", "Society & Culture", c(1543,"Документальные","Documentary"), c(1302,"Личные дневники","Personal Journals"), c(1443,"Философия","Philosophy"), c(1320,"Путешествия","Places & Travel"), c(1544,"Отношения","Relationships"))
        group(1545, "Спорт", "Sports", c(1549,"Бейсбол","Baseball"), c(1548,"Баскетбол","Basketball"), c(1554,"Крикет","Cricket"), c(1560,"Фэнтези-спорт","Fantasy Sports"), c(1547,"Американский футбол","Football"), c(1553,"Гольф","Golf"), c(1550,"Хоккей","Hockey"), c(1552,"Регби","Rugby"), c(1551,"Бег","Running"), c(1546,"Футбол","Soccer"), c(1558,"Плавание","Swimming"), c(1556,"Теннис","Tennis"), c(1557,"Волейбол","Volleyball"), c(1559,"Дикая природа","Wilderness"), c(1555,"Борьба","Wrestling"))
        group(1318, "Технологии", "Technology")
        group(1488, "Реальные преступления", "True Crime")
        group(1309, "Кино", "TV & Film", c(1562,"Обсуждение шоу","After Shows"), c(1564,"История кино","Film History"), c(1565,"Интервью о кино","Film Interviews"), c(1563,"Обзоры фильмов","Film Reviews"), c(1561,"Обзоры телевидения","TV Reviews"))
    }
    fun label(id: Int?): String = items.firstOrNull { it.id == id }?.label ?: "Все"
    fun matches(genre: Int?, ids: Set<Int>): Boolean =
        genre == null || genre in ids || items.any { it.parentId == genre && it.id in ids }
    internal fun valid(genre: Int?) = genre == null || items.any { it.id == genre }
    // Longest suffix first: Games must not validate Video Games.
    internal fun chartTitle(genre: Int, title: String): Boolean {
        val trimmed = title.trim()
        return items.sortedByDescending { it.appleName.length }.firstOrNull {
            val suffix = it.appleName
            trimmed.endsWith(suffix, ignoreCase = true) && trimmed.length > suffix.length &&
                !trimmed[trimmed.length - suffix.length - 1].isLetterOrDigit()
        }?.id == genre
    }
}

class CatalogException(message: String, val retryAfterSeconds: Long? = null) : IOException(message)

data class CatalogResponse(val status: Int, val headers: Map<String, String>, val body: String = "") {
    internal fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
}

/** Network seam used by fixture tests; no publisher feeds or audio are requested here. */
fun interface CatalogHttp {
    fun get(url: String, headers: Map<String, String>, cancelled: () -> Boolean): CatalogResponse
}
private const val MAX_JSON_BYTES = 2 * 1024 * 1024
private const val DAY = 86_400_000L
private const val LIMIT = 50
private val hosts = setOf("itunes.apple.com", "rss.marketingtools.apple.com")
private fun checkCancelled(cancelled: () -> Boolean) {
    if (cancelled() || Thread.currentThread().isInterrupted) throw InterruptedException()
}
private fun safeCatalogUri(url: String): URI {
    val uri = try { URI(url) } catch (_: Exception) { throw CatalogException("Недопустимый адрес каталога.") }
    if (uri.scheme != "https" || uri.host !in hosts || uri.rawUserInfo != null ||
        uri.port != -1 || uri.rawFragment != null || url.length > 4096
    ) throw CatalogException("Недопустимый адрес каталога.")
    return uri
}

/** Fixed Apple endpoints; disallow all redirects rather than trusting a destination. */
class AppleCatalogHttp : CatalogHttp {
    override fun get(url: String, headers: Map<String, String>, cancelled: () -> Boolean): CatalogResponse {
        val uri = safeCatalogUri(url)
        checkCancelled(cancelled)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        fun check() {
            checkCancelled(cancelled)
            if (System.nanoTime() >= deadline) throw CatalogException("Каталог долго не отвечает.")
        }
        val proxy = ProxySelector.getDefault()?.select(uri)?.firstOrNull()
        if (proxy == null || proxy.type() == Proxy.Type.DIRECT) {
            for (ip in InetAddress.getAllByName(uri.host)) {
                val addr = ip.address
                if (ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isLinkLocalAddress ||
                    ip.isAnyLocalAddress || ip.isMulticastAddress ||
                    addr.size == 16 && (addr[0].toInt() and 0xfe) == 0xfc
                ) throw CatalogException("Недопустимый адрес каталога.")
            }
        }
        check()
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.setRequestProperty("User-Agent", "Castflow/1.2 (Apple Podcasts catalog)")
            connection.setRequestProperty("Accept", "application/json, text/javascript;q=0.9")
            connection.setRequestProperty("Accept-Encoding", "identity")
            headers.forEach { (key, value) ->
                if (key in setOf("If-None-Match", "If-Modified-Since") && value.length <= 512 &&
                    !value.contains('\n') && !value.contains('\r')) connection.setRequestProperty(key, value)
            }
            val status = connection.responseCode
            check()
            val responseHeaders = connection.headerFields.entries.mapNotNull { (key, values) ->
                if (key == null || values.isNullOrEmpty()) null else key to values.joinToString(", ")
            }.toMap()
            if (status != 200) return CatalogResponse(status, responseHeaders)
            val content = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
            if (content !in setOf("application/json", "text/javascript", "application/javascript"))
                throw CatalogException("Каталог вернул неподдерживаемый формат.")
            if (!connection.contentEncoding.isNullOrEmpty() &&
                !connection.contentEncoding.equals("identity", true)) throw CatalogException("Каталог вернул неподдерживаемый формат.")
            val length = connection.contentLengthLong
            if (length == 0L || length > MAX_JSON_BYTES) throw CatalogException("Ответ каталога слишком большой или пустой.")
            val bytes = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val chunk = ByteArray(16_384)
                while (true) {
                    check()
                    val n = input.read(chunk)
                    check()
                    if (n < 0) break
                    if (n == 0 || n > MAX_JSON_BYTES - out.size()) throw CatalogException("Ответ каталога слишком большой.")
                    out.write(chunk, 0, n)
                }
                if (out.size() == 0 || length >= 0 && out.size().toLong() != length)
                    throw CatalogException("Ответ каталога получен не полностью.")
                out.toByteArray()
            }
            val body = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
            return CatalogResponse(status, responseHeaders, body)
        } finally { connection.disconnect() }
    }
}

/** At most twelve network attempts per rolling minute. No waiting/retry storms. */
class CatalogRateLimiter {
    private val attempts = ArrayDeque<Long>()
    private var blockedUntil = 0L
    @Synchronized
    fun acquire(now: Long) {
        while (attempts.isNotEmpty() && now - attempts.first >= 60_000L) attempts.removeFirst()
        val available = maxOf(blockedUntil, if (attempts.size >= 12) attempts.first + 60_000L else 0L)
        if (available > now) throw CatalogException("Слишком много запросов. Повторите позже.", ((available - now + 999L) / 1000L))
        attempts.addLast(now)
    }
    @Synchronized
    fun block(now: Long, seconds: Long) {
        blockedUntil = maxOf(blockedUntil, now + seconds.coerceIn(1, 86_400) * 1000L)
    }
}

/** Strict JSON; no JSONP, duplicate keys, trailing content or excessive depth. */
private fun objectJson(raw: String): JSONObject {
    if (raw.length > MAX_JSON_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES)
        throw CatalogException("Ответ каталога слишком большой.")
    try {
        val reader = JsonReader(StringReader(raw))
        reader.isLenient = false
        var nodes = 0
        fun read(depth: Int): Any {
            if (++nodes > 80_000 || depth > 24) throw CatalogException("Ответ каталога слишком сложный.")
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> JSONObject().also { obj ->
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        if (name.length > 1024 || obj.has(name)) throw CatalogException("Повреждённый ответ каталога.")
                        obj.put(name, read(depth + 1))
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> JSONArray().also { array ->
                    reader.beginArray()
                    while (reader.hasNext()) array.put(read(depth + 1))
                    reader.endArray()
                }
                JsonToken.STRING -> reader.nextString().also { if (it.length > 256_000) throw CatalogException("Ответ каталога слишком сложный.") }
                JsonToken.NUMBER -> reader.nextString().let { number ->
                    number.toLongOrNull() ?: number.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw CatalogException("Повреждённый ответ каталога.")
                }
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
                else -> throw CatalogException("Повреждённый ответ каталога.")
            }
        }
        reader.use {
            val result = read(0) as? JSONObject ?: throw CatalogException("Повреждённый ответ каталога.")
            if (reader.peek() != JsonToken.END_DOCUMENT) throw CatalogException("Повреждённый ответ каталога.")
            return result
        }
    } catch (e: CatalogException) { throw e }
    catch (_: Exception) { throw CatalogException("Повреждённый ответ каталога.") }
}

private fun JSONObject.string(key: String): String = opt(key).let { if (it is String) it else "" }
private fun JSONObject.numericId(key: String): String {
    val value = opt(key)
    val text = when (value) {
        is String -> value
        is Long, is Int -> value.toString()
        else -> ""
    }
    return text.takeIf { it.matches(Regex("[1-9][0-9]{0,18}")) }.orEmpty()
}
private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map {
    optJSONObject(it) ?: throw CatalogException("Повреждённый ответ каталога.")
}
private fun JSONArray?.ids(): Set<Int> = if (this == null) emptySet() else
    (0 until length()).mapNotNull { i ->
        when (val token = opt(i)) {
            is String -> token.toIntOrNull()
            is Long -> token.toInt().takeIf { it.toLong() == token }
            is Int -> token
            else -> null
        }
    }.filter { it > 0 }.toSet()
private fun JSONObject.label(key: String) = optJSONObject(key)?.string("label").orEmpty()
private fun normalizedFeed(raw: String) = try { Link.https(raw) } catch (_: Problem) { "" }
private fun safeAppleLink(raw: String, id: String, country: String): String {
    val uri = try { URI(Link.https(raw)) } catch (_: Exception) { null }
    return if (uri != null && uri.host in setOf("podcasts.apple.com", "itunes.apple.com") &&
        uri.port == -1 && uri.path.split('/').any { it == "id$id" }) uri.toString()
    else "https://podcasts.apple.com/$country/podcast/id$id"
}
private fun titleText(value: String) = value.trim().take(500)

private data class Cached(
    val body: String, val received: Long, val validated: Long, val headers: Map<String, String>, val ageAtValidation: Long
) {
    val directives: Map<String, String> = headers["cache-control"].orEmpty().split(',').map {
        it.substringBefore('=').trim().lowercase(Locale.ROOT) to it.substringAfter('=', "").trim().trim('"')
    }.filter { it.first.isNotEmpty() }.toMap()
    val discard: Boolean get() = "no-store" in directives || headers["vary"].orEmpty().split(',').any { it.trim() == "*" }
    val mustValidate: Boolean get() = "no-cache" in directives || "must-revalidate" in directives ||
        headers["pragma"].orEmpty().contains("no-cache", true)
    fun age(now: Long): Long = if (now < validated) Long.MAX_VALUE else
        (now - validated).coerceAtMost(Long.MAX_VALUE - ageAtValidation) + ageAtValidation
    fun life(): Long {
        if ("max-age" in directives) return directives["max-age"]?.toLongOrNull()?.takeIf { it >= 0L }
            ?.coerceAtMost(86_400)?.times(1000L) ?: 0L
        if ("expires" in headers) return (date(headers["expires"])?.minus(date(headers["date"]) ?: validated)
            ?: 0L).coerceIn(0L, DAY)
        // User-requested daily chart snapshot where source supplies no stricter instructions.
        return DAY
    }
    fun fresh(now: Long) = !discard && !mustValidate && age(now) < life()
    fun previousAllowed(now: Long): Boolean {
        if (discard || mustValidate) return false
        val extension = directives["stale-if-error"]?.toLongOrNull()?.coerceIn(0L, 604_800L)?.times(1000L)
        // A clearly labeled historical legacy snapshot, never a current chart.
        return if (extension != null) age(now) < life() + extension
        else "max-age" !in directives && "expires" !in headers && age(now) < 7 * DAY
    }
    fun conditional(): Map<String, String> = buildMap {
        headers["etag"]?.takeIf { it.length <= 512 && !it.contains('\n') && !it.contains('\r') }?.let { put("If-None-Match", it) }
        headers["last-modified"]?.takeIf { it.length <= 512 && date(it) != null }?.let { put("If-Modified-Since", it) }
    }
    companion object {
        val retainedHeaders = setOf("cache-control", "etag", "last-modified", "expires", "date", "age", "pragma", "vary")
        fun capture(r: CatalogResponse): Map<String, String> = retainedHeaders.mapNotNull { h ->
            r.header(h)?.takeIf { it.length <= 1024 && !it.contains('\n') && !it.contains('\r') }?.let { h to it }
        }.toMap()
        fun date(value: String?): Long? = try {
            value?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
        } catch (_: Exception) { null }
        fun responseAge(headers: Map<String, String>, now: Long): Long = maxOf(
            headers["age"]?.toLongOrNull()?.coerceIn(0, 604_800)?.times(1000L) ?: 0L,
            date(headers["date"])?.let { (now - it).coerceIn(0L, 7 * DAY) } ?: 0L)
    }
}

/** Synchronous, cancellation-aware public catalog; call on a background worker.
 * Search/lookup terms stay in bounded memory. Only chart snapshots are on disk.
 */
class CatalogClient(
    cacheDir: File,
    private val http: CatalogHttp = AppleCatalogHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    private val rateLimit: CatalogRateLimiter = if (http is AppleCatalogHttp) sharedRate else CatalogRateLimiter()
) {
    private companion object {
        val sharedRate = CatalogRateLimiter()
        val isoCountries = Locale.getISOCountries().map { it.lowercase(Locale.ROOT) }.toHashSet()
    }
    private val disk = File(cacheDir, "apple-catalog-v1")
    private val memory = object : LinkedHashMap<String, Cached>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Cached>?) = size > 12
    }
    private data class Read<T>(val value: T, val received: Long, val stale: Boolean = false)
    private fun country(value: String): String = value.trim().lowercase(Locale.ROOT).also {
        if (it !in isoCountries) throw CatalogException("Эта страна недоступна в каталоге.")
    }
    private fun category(genre: Int?) {
        if (!CatalogCategories.valid(genre)) throw CatalogException("Эта категория недоступна.")
    }
    private fun id(value: String) = value.also {
        if (!it.matches(Regex("[1-9][0-9]{0,18}"))) throw CatalogException("Подкаст недоступен.")
    }
    private fun diskFile(key: String) = File(disk,
        MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) } + ".json")
    private fun load(key: String, chart: Boolean): Cached? {
        memory[key]?.let { return it }
        if (!chart) return null
        val file = diskFile(key)
        return try {
            val atomic = AtomicFile(file)
            if (!file.exists() && !File(file.path + ".bak").exists()) return null
            val bytes = atomic.openRead().use { input ->
                val data = ByteArrayOutputStream()
                val chunk = ByteArray(16_384)
                while (true) {
                    val count = input.read(chunk)
                    if (count < 0) break
                    if (count == 0 || count > MAX_JSON_BYTES * 2 - data.size()) throw IOException()
                    data.write(chunk, 0, count)
                }
                data.toByteArray()
            }
            val envelope = JSONObject(bytes.toString(Charsets.UTF_8))
            val headers = envelope.getJSONObject("headers")
            val item = Cached(envelope.getString("body"), envelope.getLong("received"),
                envelope.getLong("validated"), headers.keys().asSequence().associateWith { headers.getString(it) }, envelope.getLong("age"))
            if (item.received < 0 || item.validated < item.received || item.ageAtValidation !in 0..(7 * DAY) || item.discard ||
                item.body.toByteArray(Charsets.UTF_8).size > MAX_JSON_BYTES) return null
            memory[key] = item
            item
        } catch (_: Exception) { null }
    }
    private fun forget(key: String, chart: Boolean) {
        memory.remove(key)
        if (chart) AtomicFile(diskFile(key)).delete()
    }
    private fun persist(key: String, value: Cached, chart: Boolean) {
        if (value.discard) { forget(key, chart); return }
        memory[key] = value
        if (!chart) return
        try {
            if (!disk.isDirectory && !disk.mkdirs()) return
            val envelope = JSONObject().put("body", value.body).put("received", value.received)
                .put("validated", value.validated).put("headers", JSONObject(value.headers)).put("age", value.ageAtValidation)
            val bytes = envelope.toString().toByteArray(Charsets.UTF_8)
            if (bytes.size > MAX_JSON_BYTES * 2) return
            val atomic = AtomicFile(diskFile(key))
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (_: IOException) { atomic.failWrite(output) }
            val files = disk.listFiles().orEmpty().filter { it.isFile && it.name.matches(Regex("[0-9a-f]{64}\\.json")) }
                .sortedByDescending { it.lastModified() }
            var total = 0L
            files.forEachIndexed { index, file ->
                total += file.length()
                if (index >= 20 || total > 16L * 1024 * 1024) AtomicFile(file).delete()
            }
        } catch (_: Exception) { /* Cache failure never prevents showing a valid response. */ }
    }

    private fun retryAfter(response: CatalogResponse, at: Long): Long =
        response.header("Retry-After")?.trim()?.let { raw ->
            raw.toLongOrNull() ?: Cached.date(raw)?.let { ((it - at).coerceAtLeast(0) + 999L) / 1000L }
        }?.coerceIn(1, 86_400) ?: 60L

    private fun <T : Any> read(url: String, chart: Boolean, legacy: Boolean, cancelled: () -> Boolean,
                         parse: (String) -> T): Read<T> {
        safeCatalogUri(url)
        checkCancelled(cancelled)
        var old = load(url, chart)
        var previous: T? = null
        if (old != null) {
            try { previous = parse(old.body) } catch (_: CatalogException) {
                forget(url, chart); old = null
            }
        }
        if (old != null && previous != null && old.fresh(now())) return Read(previous, old.received)
        var mayShowHistory = true // only a transient failure, not wrong chart identity or schema
        try {
            rateLimit.acquire(now())
            val response = http.get(url, old?.conditional().orEmpty(), cancelled)
            checkCancelled(cancelled)
            val at = now()
            mayShowHistory = response.status == 429 || response.status in 500..599
            when (response.status) {
                304 -> {
                    if (old == null || previous == null || old.conditional().isEmpty())
                        throw CatalogException("Каталог вернул неполный ответ.")
                    val newHeaders = (old.headers - "age" - "date") + Cached.capture(response)
                    val updated = old.copy(validated = at, headers = newHeaders, ageAtValidation = Cached.responseAge(newHeaders, at))
                    persist(url, updated, chart)
                    return Read(previous, old.received)
                }
                429 -> {
                    val wait = retryAfter(response, at)
                    rateLimit.block(at, wait)
                    throw CatalogException("Apple просит подождать. Повторите позже.", wait)
                }
                200 -> {
                    val type = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                    if (type !in setOf("application/json", "text/javascript", "application/javascript"))
                        throw CatalogException("Каталог вернул неподдерживаемый формат.")
                    val captured = Cached.capture(response)
                    val cache = Cached(response.body, at, at, captured, Cached.responseAge(captured, at))
                    if (cache.discard) { forget(url, chart); old = null; previous = null }
                    val parsed = parse(response.body)
                    checkCancelled(cancelled)
                    persist(url, cache, chart)
                    return Read(parsed, at)
                }
                else -> throw CatalogException(if (chart) "Рейтинг недоступен." else "Каталог недоступен.")
            }
        } catch (e: InterruptedException) { throw e }
        catch (e: Exception) {
            checkCancelled(cancelled)
            if (legacy && mayShowHistory && old != null && previous != null && old.previousAllowed(now()))
                return Read(previous, old.received, stale = true)
            if (e is CatalogException) throw e
            throw CatalogException(if (chart) "Рейтинг недоступен. Проверьте подключение." else "Каталог недоступен. Проверьте подключение.")
        }
    }

    private fun parseSearch(raw: String, country: String, ids: Set<String>? = null): List<CatalogEntry> {
        val document = objectJson(raw)
        val results = document.optJSONArray("results") ?: throw CatalogException("Повреждённый ответ каталога.")
        val count = document.opt("resultCount")
        if (count !is Number || count.toLong() != results.length().toLong() || results.length() > LIMIT ||
            count.toDouble() != results.length().toDouble()) throw CatalogException("Повреждённый ответ каталога.")
        val parsed = results.objects().mapNotNull { row ->
            if (row.string("kind") != "podcast") return@mapNotNull null
            val id = row.numericId("collectionId").ifEmpty { row.numericId("trackId") }
            val title = titleText(row.string("collectionName").ifBlank { row.string("trackName") })
            if (id.isEmpty() || title.isEmpty() || ids != null && id !in ids) return@mapNotNull null
            CatalogEntry(id, title, titleText(row.string("artistName")),
                Link.artworkOrEmpty(row.string("artworkUrl100").ifBlank { row.string("artworkUrl600") }),
                safeAppleLink(row.string("collectionViewUrl").ifBlank { row.string("trackViewUrl") }, id, country),
                normalizedFeed(row.string("feedUrl")), row.optJSONArray("genreIds").ids())
        }.distinctBy { it.id }
        if (results.length() != 0 && parsed.isEmpty()) throw CatalogException("Каталог вернул неподдерживаемые данные.")
        return parsed
    }

    private fun modern(raw: String, country: String, expected: String): List<CatalogEntry> {
        val feed = objectJson(raw).optJSONObject("feed") ?: throw CatalogException("Рейтинг недоступен.")
        val links = feed.optJSONArray("links") ?: throw CatalogException("Рейтинг недоступен.")
        if (feed.string("country").lowercase(Locale.ROOT) != country ||
            links.objects().none { it.string("self") == expected } || feed.string("title").isBlank())
            throw CatalogException("Apple вернула другой рейтинг.")
        val results = feed.optJSONArray("results") ?: throw CatalogException("Рейтинг недоступен.")
        if (results.length() !in 1..LIMIT) throw CatalogException("Рейтинг недоступен.")
        return results.objects().mapIndexed { index, row ->
            val id = row.numericId("id")
            val title = titleText(row.string("name"))
            if (id.isBlank() || title.isBlank() || row.string("kind") !in setOf("podcasts", "podcast"))
                throw CatalogException("Повреждённый рейтинг.")
            CatalogEntry(id, title, titleText(row.string("artistName")), Link.artworkOrEmpty(row.string("artworkUrl100")),
                safeAppleLink(row.string("url"), id, country), "",
                row.optJSONArray("genres")?.objects().orEmpty().mapNotNull { it.numericId("genreId").toIntOrNull() }.toSet(), index + 1, false)
        }.distinctBy { it.id }
    }

    private fun legacy(raw: String, country: String, genre: Int, expected: String): List<CatalogEntry> {
        val feed = objectJson(raw).optJSONObject("feed") ?: throw CatalogException("Рейтинг этой категории недоступен.")
        if (feed.label("id") != expected || !CatalogCategories.chartTitle(genre, feed.label("title")))
            throw CatalogException("Apple вернула другой рейтинг категории.")
        val entries = feed.optJSONArray("entry") ?: throw CatalogException("Рейтинг этой категории недоступен.")
        if (entries.length() !in 1..LIMIT) throw CatalogException("Рейтинг этой категории недоступен.")
        return entries.objects().mapIndexed { index, row ->
            val idObject = row.optJSONObject("id")
            val id = idObject?.optJSONObject("attributes")?.numericId("im:id").orEmpty()
            val title = titleText(row.label("im:name"))
            if (id.isBlank() || title.isBlank()) throw CatalogException("Повреждённый рейтинг.")
            val cat = row.optJSONObject("category")?.optJSONObject("attributes")?.numericId("im:id")?.toIntOrNull()
            val art = row.optJSONArray("im:image")?.objects().orEmpty().lastOrNull()?.string("label").orEmpty()
            // Chart membership is not filtered by the show's primary genre.
            CatalogEntry(id, title, titleText(row.label("im:artist")), Link.artworkOrEmpty(art),
                safeAppleLink(idObject?.string("label").orEmpty(), id, country), "", listOfNotNull(cat).toSet(), index + 1, false)
        }.distinctBy { it.id }
    }

    private fun lookup(ids: List<String>, country: String, cancelled: () -> Boolean): List<CatalogEntry> {
        val values = ids.map(::id).distinct().sorted()
        if (values.isEmpty() || values.size > LIMIT) throw CatalogException("Неверные данные каталога.")
        val url = "https://itunes.apple.com/lookup?id=${values.joinToString(",")}&country=$country&entity=podcast&limit=$LIMIT"
        return read(url, false, false, cancelled) { parseSearch(it, country, values.toSet()) }.value
    }

    @Synchronized
    fun search(query: String, country: String, genre: Int? = null, cancelled: () -> Boolean = { false }): CatalogResult {
        val region = this.country(country)
        category(genre)
        val term = query.trim()
        checkCancelled(cancelled)
        if (term.length < 2) return CatalogResult(emptyList(), now())
        if (term.length > 200) throw CatalogException("Поисковый запрос слишком длинный.")
        val encoded = URLEncoder.encode(term, "UTF-8")
        // Category narrowing is local and preserves API relevance order.
        val url = "https://itunes.apple.com/search?term=$encoded&country=$region&media=podcast&entity=podcast&limit=$LIMIT"
        val result = read(url, false, false, cancelled) { parseSearch(it, region) }
        return CatalogResult(result.value.filter { CatalogCategories.matches(genre, it.genres) }, result.received)
    }

    @Synchronized
    fun popular(country: String, genre: Int? = null, cancelled: () -> Boolean = { false }): CatalogResult {
        val region = this.country(country)
        category(genre)
        val url = if (genre == null) "https://rss.marketingtools.apple.com/api/v2/$region/podcasts/top/$LIMIT/podcasts.json"
            else "https://itunes.apple.com/$region/rss/toppodcasts/limit=$LIMIT/genre=$genre/json"
        val chart = read(url, true, genre != null, cancelled) { raw ->
            if (genre == null) modern(raw, region, url) else legacy(raw, region, genre, url)
        }
        checkCancelled(cancelled)
        val metadata = try {
            lookup(chart.value.map { it.id }, region, cancelled).associateBy { it.id }
        } catch (e: InterruptedException) { throw e }
        catch (_: CatalogException) { emptyMap() }
        checkCancelled(cancelled)
        val enriched = chart.value.map { row ->
            val match = metadata[row.id]
            if (match == null) row else row.copy(feedUrl = match.feedUrl, feedResolved = true,
                genres = row.genres + match.genres, appleUrl = match.appleUrl,
                artwork = row.artwork.ifBlank { match.artwork })
        }
        return CatalogResult(enriched, chart.received, chart.stale)
    }

    /** Explicit action may retry a single unresolved item; never called per list row. */
    @Synchronized
    fun resolve(id: String, country: String, cancelled: () -> Boolean = { false }): CatalogEntry? =
        lookup(listOf(id), this.country(country), cancelled).firstOrNull()
}
