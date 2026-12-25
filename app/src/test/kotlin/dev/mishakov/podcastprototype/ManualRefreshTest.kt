// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ManualRefreshTest {
    @Test fun cachedEvidenceRequiresCommittedRowsAndRejectsOldIdentity() {
        Library(RuntimeEnvironment.getApplication()).use { store ->
            val source = Samples.FEED
            val original = Podcast.Episode(source, "Show", "Old", Samples.TRACK, 100, 1)
            store.save(Podcast(source, "Show", listOf(original)), false)
            val before = requireNotNull(store.refreshSnapshot(source))
            assertNull(before.validator)
            val tag = FeedValidator(source, "\"test\"", "Fri, 25 Dec 2026 00:00:00 GMT")
            val updated = Podcast(source, "New", listOf(original))
            assertEquals(RefreshOutcome.UPDATED, store.commitRefresh(source, before, FeedRead(updated, tag)) { false })
            val cached = requireNotNull(store.refreshSnapshot(source))
            assertEquals(tag, cached.validator)
            store.position(original, 1234)
            store.markListened(original,true)
            assertEquals(RefreshOutcome.UNCHANGED, store.commitRefresh(source,cached,FeedRead(null,tag)) { false })
            assertEquals(1234,store.load().position(original))
            assertTrue(store.load().listenedTo(original))
            store.save(updated,true)
            assertNull(store.refreshSnapshot(source)?.validator)
            assertNull(store.commitRefresh(source,cached,FeedRead(null,tag)) { false })
            store.remove(source)
            store.save(updated,false)
            assertNotEquals(cached.identity,store.refreshSnapshot(source)?.identity)
            assertEquals(RefreshOutcome.FAILED,store.commitRefresh(source,cached,FeedRead(updated,tag)) { false })
        }
    }

    @Test fun conditionalHeadersNeverCrossRedirectAndMissingEvidenceRetriesFull() {
        val first=Samples.FEED
        val end="https://redirect.example.org/rss"
        val tag=FeedValidator(end,"\"cached\"",null)
        var requests=0
        val transport=Transport { url ->
            requests++
            object : Samples.Connection(url,Samples.rss()) {
                override fun getResponseCode(): Int {
                    if (url.toString()==first) {
                        assertNull(getRequestProperty("If-None-Match"))
                        location=end
                        return 301
                    }
                    assertEquals(tag.etag,getRequestProperty("If-None-Match"))
                    return 304
                }
            }
        }
        val unchanged=transport.refreshFeed(first,tag,{true})
        assertNull(unchanged.show); assertEquals(tag,unchanged.validator); assertEquals(2,requests)
        requests=0
        val invalid=Transport { url ->
            requests++
            object : Samples.Connection(url,Samples.rss()) {
                override fun getResponseCode(): Int {
                    assertNull(getRequestProperty("If-None-Match"))
                    return if (requests==1) 304 else 200
                }
            }
        }.refreshFeed(first,null,{true})
        assertNotNull(invalid.show); assertEquals(2,requests)
    }

    @Test fun slowHostDoesNotPreventOtherHostAndCancellationStopsPendingWork() {
        val pool=Executors.newFixedThreadPool(4)
        val coordinator=Executors.newSingleThreadExecutor()
        val release=CountDownLatch(1)
        val other=CountDownLatch(1)
        val count=AtomicInteger()
        val active=java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            val job=coordinator.submit<RefreshProgress?> {
                ManualRefresh(pool).run(listOf("https://a.example/a","https://a.example/b","https://a.example/c",
                    "https://a.example/d","https://b.example/a"),active::get,{ source ->
                    count.incrementAndGet()
                    if (source.contains("b.example")) other.countDown() else release.await()
                    RefreshOutcome.UPDATED
                }) {}
            }
            assertTrue(other.await(2,TimeUnit.SECONDS))
            assertTrue(count.get() in 1..3)
            active.set(false)
            assertNull(job.get(3,TimeUnit.SECONDS))
            assertTrue(count.get()<=3)
        } finally { release.countDown();pool.shutdownNow();coordinator.shutdownNow() }
    }
}
