// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CatalogClientTest {
    @get:Rule val folder = TemporaryFolder()
    private var clock = 1_800_000_000_000L
    private val hits = mutableListOf<Pair<String, Map<String, String>>>()
    private val content = mapOf("Content-Type" to "application/json")
    private fun client(response: (String, Map<String, String>) -> CatalogResponse) =
        CatalogClient(folder.root, CatalogHttp { url, headers, _ ->
            hits += url to headers
            response(url, headers)
        }, { clock })
    private fun json(body: String, vararg headers: Pair<String,String>) = CatalogResponse(200, content + headers, body)
    private fun item(id: Int, genre: Int = 1509, feed: String = "https://rss.example.org/$id",
                     kind: String = "podcast") = """
       {"kind":"$kind","collectionId":$id,"collectionName":"Подкаст $id","artistName":"Автор $id",
        "feedUrl":"$feed","artworkUrl100":"https://images.example.org/$id.png",
        "collectionViewUrl":"https://podcasts.apple.com/ru/podcast/id$id","genreIds":["$genre","26"]}
    """.trimIndent()
    private fun results(vararg rows: String) = """{"resultCount":${rows.size},"results":[${rows.joinToString(",")}]}"""
    private fun v2(url: String, country: String = "ru", ids: List<Int> = listOf(22, 11)) =
        """{"feed":{"title":"Топ-подкасты","country":"$country","links":[{"self":"$url"}],"results":[""" +
        ids.joinToString(",") { """{"id":"$it","name":"Рейтинг $it","kind":"podcasts","artistName":"Автор $it","genres":[{"genreId":"1509"}],"url":"https://podcasts.apple.com/ru/podcast/id$it"}""" } + "]}}"
    private fun legacy(url: String, title: String = "iTunes Store: Топ-подкасты в жанре Video Games") =
        """{"feed":{"id":{"label":"$url"},"title":{"label":"$title"},"entry":[
           {"id":{"label":"https://podcasts.apple.com/ru/podcast/id22","attributes":{"im:id":"22"}},
            "im:name":{"label":"Первый"},"im:artist":{"label":"Автор"},
            "category":{"attributes":{"im:id":"1318"}}},
           {"id":{"attributes":{"im:id":"11"}},"im:name":{"label":"Второй"}}
        ]}}"""

    @Test fun searchEncodesUtf8PreservesRelevanceAndFiltersSubcategoriesWithoutMoreRequests() {
        val c = client { url, _ ->
            assertTrue(url.startsWith("https://itunes.apple.com/search?term="))
            assertTrue(url.contains("%D0%91%D0%B5%D0%BD%D0%B7"))
            assertTrue(url.contains("country=ru&media=podcast&entity=podcast&limit=50"))
            assertFalse(url.contains("attribute="))
            json(results(item(22), item(11, 1507), item(22), item(33, 1533)), "Cache-Control" to "max-age=86400")
        }
        val all = c.search("Бензовоз", "RU")
        assertEquals(listOf("22", "11", "33"), all.entries.map { it.id })
        assertEquals(listOf("22","11"), c.search("Бензовоз", "ru", 1502).entries.map { it.id })
        assertEquals(listOf("22"), c.search("Бензовоз", "ru", 1509).entries.map { it.id })
        assertEquals(listOf("11"), c.search("Бензовоз", "ru", 1507).entries.map { it.id })
        assertEquals(1, hits.size)
        assertTrue(folder.root.listFiles().orEmpty().isEmpty()) // no durable query/history cache
        assertEquals(19, CatalogCategories.items.count { it.parentId == null })
        assertEquals(CatalogCategories.items.size, CatalogCategories.items.map { it.id }.distinct().size)
        assertEquals("Видеоигры", CatalogCategories.label(1509))
    }

    @Test fun chartBatchPreservesRanksAndMissingIdsDoNotBecomeSubscriptions() {
        val ids = (100..149).toList().reversed()
        val c = client { url, _ ->
            if (url.contains("/api/v2/")) json(v2(url, ids = ids), "Cache-Control" to "private, max-age=0, must-revalidate", "ETag" to "W/\"chart\"")
            else {
                assertTrue(url.startsWith("https://itunes.apple.com/lookup?id="))
                assertEquals(50, url.substringAfter("id=").substringBefore('&').split(',').size)
                // One absent ID and one public-feed omission, independent of chart order.
                json(results(*ids.drop(1).reversed().map { item(it, feed = if (it == 100) "" else "https://rss.example.org/$it") }.toTypedArray()))
            }
        }
        val top = c.popular("ru")
        assertEquals(ids.map(Int::toString), top.entries.map { it.id })
        assertEquals((1..50).toList(), top.entries.map { it.rank })
        assertFalse(top.entries.first().feedResolved)
        assertTrue(top.entries.last().feedResolved)
        assertEquals("", top.entries.last().feedUrl)
        assertEquals(2, hits.size)
        assertEquals("Рейтинг 148", top.entries[1].title)
        assertEquals("https://rss.example.org/148", top.entries[1].feedUrl)
    }

    @Test fun legacyMustValidateExactCountryGenreAndDoesNotFilterPrimaryGenre() {
        val c = client { url, _ ->
            if (url.contains("/rss/")) json(legacy(url))
            else json(results(item(11), item(22, 1318)))
        }
        val top = c.popular("ru", 1509)
        assertEquals(listOf("22","11"), top.entries.map { it.id })
        assertTrue(1318 in top.entries.first().genres)
        assertEquals(2, hits.size)
        assertTrue(hits.first().first.endsWith("/genre=1509/json"))
        val wrong = client { url, _ -> json(legacy(url.replace("/us/", "/ru/"))) }
        assertThrows(CatalogException::class.java) { wrong.popular("us", 1509) }
        val generic = client { url, _ -> json(legacy(url, "Top Podcasts")) }
        assertThrows(CatalogException::class.java) { generic.popular("gb", 1509) }
        val wrongGenre = client { url, _ -> json(legacy(url, "Top Podcasts in Video Games")) }
        assertThrows(CatalogException::class.java) { wrongGenre.popular("gb", 1507) }
        val modernWrong = client { url, _ -> json(v2(url, "us")) }
        assertThrows(CatalogException::class.java) { modernWrong.popular("kz") }
        val empty = client { url, _ -> json(v2(url, "jp", emptyList())) }
        assertThrows(CatalogException::class.java) { empty.popular("jp") }
    }

    @Test fun responseCannotTurnHttpPrivateOrCredentialFeedIntoAvailableFeed() {
        val c = client { _, _ -> json(results(item(11, feed = "http://rss.example.org/a"),
            item(22, feed = "https://user:pass@rss.example.org/b"), item(33, feed = "https://127.0.0.1/a"),
            item(44, feed = "https://rss.local/a"), item(55, feed = "https://rss.example.org/a?token=example"))) }
        val entries = c.search("Тест", "ru").entries
        assertEquals(listOf("", "", "", "", "https://rss.example.org/a?token=example"), entries.map { it.feedUrl })
        assertTrue(entries.all { it.feedResolved })
        assertEquals(1, hits.size)
    }

    @Test fun cachePrivateModernRevalidatesAndNeverShowsOldChartOffline() {
        var online = true
        var first = true
        val c = client { url, headers ->
            if (url.contains("/lookup")) json(results(item(22), item(11)), "Cache-Control" to "max-age=86400")
            else if (!online) throw IOException()
            else if (first) {
                first = false
                json(v2(url), "Cache-Control" to "private, max-age=0, must-revalidate", "ETag" to "W/\"chart\"")
            } else {
                assertEquals("W/\"chart\"", headers["If-None-Match"])
                CatalogResponse(304, mapOf("ETag" to "W/\"chart\""))
            }
        }
        val original = c.popular("ru")
        clock += 100L
        assertEquals(original, c.popular("ru"))
        assertEquals(3, hits.size) // second chart conditional, lookup still fresh
        online = false
        assertThrows(CatalogException::class.java) { c.popular("ru") }
        assertTrue(folder.root.walkTopDown().any { it.name.endsWith(".json") })
        // The private chart is persisted across client recreation but still not available offline.
        val reopened = client { _, _ -> throw IOException() }
        assertThrows(CatalogException::class.java) { reopened.popular("ru") }
    }

    @Test fun legacyDailySnapshotIsExplicitlyHistoricalAfterConnectionFailure() {
        var online = true
        val c = client { url, _ ->
            if (!online) throw IOException()
            if (url.contains("/rss/")) json(legacy(url))
            else json(results(item(11), item(22)))
        }
        val first = c.popular("ru", 1509)
        assertFalse(first.stale)
        online = false
        clock += 60_000L
        assertFalse(c.popular("ru", 1509).stale)
        assertEquals(2, hits.size)
        clock += 86_400_000L
        val old = c.popular("ru", 1509)
        assertTrue(old.stale)
        assertEquals(first.receivedAt, old.receivedAt)
        assertEquals(listOf("22","11"), old.entries.map { it.id })
        clock += 7 * 86_400_000L
        assertThrows(CatalogException::class.java) { c.popular("ru", 1509) }
    }

    @Test fun noStoreAndNoCacheAreHonouredRatherThanDailyDefault() {
        val noStore = client { url, _ ->
            if (url.contains("/api/v2/")) json(v2(url), "Cache-Control" to "no-store, max-age=86400")
            else json(results(item(22), item(11)), "Cache-Control" to "no-store")
        }
        noStore.popular("ru")
        noStore.popular("ru")
        assertEquals(4, hits.size)
        assertFalse(folder.root.walkTopDown().any { it.name.endsWith(".json") })

        hits.clear()
        val noCache = client { _, _ -> json(results(item(22)), "Cache-Control" to "no-cache, max-age=86400") }
        noCache.search("Название", "ru")
        noCache.search("Название", "ru")
        assertEquals(2, hits.size)
    }

    @Test fun maxAgeAndAgeRestrictCacheLifetime() {
        val c = client { _, _ -> json(results(item(22)), "Cache-Control" to "max-age=60", "Age" to "50") }
        c.search("Название","ru")
        clock += 9_999L
        c.search("Название","ru")
        assertEquals(1,hits.size)
        clock += 1L
        c.search("Название","ru")
        assertEquals(2,hits.size)
    }

    @Test fun rateLimitAndRetryAfterNeverRetryAutomatically() {
        var limited = true
        val c = client { _, _ -> if (limited) CatalogResponse(429, mapOf("Retry-After" to "15"))
            else json(results(item(22)), "Cache-Control" to "no-store") }
        val wait = assertThrows(CatalogException::class.java) { c.search("Название","ru") }
        assertEquals(15L, wait.retryAfterSeconds)
        clock += 14_999L
        assertThrows(CatalogException::class.java) { c.search("Название","ru") }
        assertEquals(1, hits.size)
        clock += 1L
        limited = false
        repeat(11) { c.search("Название","ru") }
        assertEquals(12, hits.size)
        assertThrows(CatalogException::class.java) { c.search("Название","ru") }
        clock += 60_000L
        c.search("Название","ru")
        assertEquals(13, hits.size)
    }

    @Test fun cancellationAbortsBeforeLookupAndDoesNotPersistResult() {
        var cancel = false
        val c = client { url, _ -> cancel = true; json(v2(url)) }
        assertThrows(InterruptedException::class.java) { c.popular("ru", cancelled = { cancel }) }
        assertEquals(1, hits.size)
        assertFalse(folder.root.walkTopDown().any { it.name.endsWith(".json") })
        assertThrows(InterruptedException::class.java) { c.search("Название","ru",cancelled = { true }) }
        assertEquals(1,hits.size)
    }

    @Test fun invalidJsonAndUnsafeParametersFailClosedWithoutNetworkFallback() {
        val malformed = listOf(
            """{"resultCount":0,"results":[]} trailing""",
            """{"resultCount":0,"resultCount":1,"results":[]}""",
            "callback({\"resultCount\":0,\"results\":[]})",
            """{"resultCount":1,"results":[]}""",
            """{"resultCount":1,"results":[{"kind":"song","trackId":1}]}""",
            "{" + "\"a\":".repeat(22) + "[]}",
            """{"resultCount":0,"results":[]}""" + " ".repeat(2 * 1024 * 1024)
        )
        malformed.forEach { body ->
            val c = client { _, _ -> json(body) }
            assertThrows(CatalogException::class.java) { c.search("Название","ru") }
        }
        val c = client { _, _ -> CatalogResponse(200,mapOf("Content-Type" to "text/html"),"<html></html>") }
        assertThrows(CatalogException::class.java) { c.search("Название","ru") }
        val before = hits.size
        assertThrows(CatalogException::class.java) { c.search("Название","ru/../us") }
        assertThrows(CatalogException::class.java) { c.popular("ru", -1) }
        assertThrows(CatalogException::class.java) { c.resolve("1&other=2","ru") }
        assertEquals(before,hits.size)
        assertThrows(CatalogException::class.java) { AppleCatalogHttp().get("https://itunes.apple.com.evil.example/api",emptyMap()) { false } }
    }

    @Test fun actualEmptySearchAndUnresolvedBatchHaveDistinctStates() {
        val c = client { _, _ -> json(results()) }
        assertTrue(c.search("Нет такого подкаста","ru").entries.isEmpty())
        val missing = client { url, _ ->
            if (url.contains("/api/v2/")) json(v2(url))
            else CatalogResponse(503,emptyMap())
        }
        val top = missing.popular("ru")
        assertEquals(listOf("22","11"), top.entries.map { it.id })
        assertTrue(top.entries.none { it.feedResolved })
        assertThrows(CatalogException::class.java) { missing.resolve("22","ru") }
    }
}
