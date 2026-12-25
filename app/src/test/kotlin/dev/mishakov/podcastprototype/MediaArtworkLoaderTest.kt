// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaArtworkLoaderTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun permit() = ArtworkPermit().apply { visible = true }
    private fun art(color: Int, w: Int = 1024, h: Int = 640): ByteArray {
        val bitmap = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        return try { ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }.toByteArray() }
        finally { bitmap.recycle() }
    }
    private fun network(contents: Map<String,ByteArray?>, requests: ConcurrentHashMap<String,Int>,
                        entered: (String) -> Unit = {}): Transport = Transport { url ->
        val key=url.toString()
        check(contents.containsKey(key))
        requests.merge(key,1,Int::plus)
        entered(key)
        val bytes=contents[key]
        object : HttpURLConnection(url) {
            override fun getResponseCode() = if (bytes==null) 404 else 200
            override fun getContentType() = "image/png"
            override fun getContentLengthLong() = bytes?.size?.toLong() ?: 0L
            override fun getInputStream() = ByteArrayInputStream(requireNotNull(bytes))
            override fun disconnect() = Unit
            override fun connect() = Unit
            override fun usingProxy() = false
        }
    }
    private fun await(what:String,predicate:()->Boolean) {
        repeat(500) {
            shadowOf(Looper.getMainLooper()).idleFor(10,TimeUnit.MILLISECONDS)
            if(predicate()) return
            Thread.sleep(5)
        }
        fail(what)
    }
    private fun imageColor(bitmap: Bitmap)=bitmap.getPixel(bitmap.width/2,bitmap.height/2)

    @Test fun preferredBoundedImageAndConcurrentRequestsUseOneCachedFetch() {
        val episode="https://example.invalid/media-preferred.png"
        val show="https://example.invalid/media-show.png"
        val requests=ConcurrentHashMap<String,Int>()
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val transport=network(mapOf(episode to art(Color.RED),show to art(Color.GREEN)),requests) {
            if(it==episode) {entered.countDown();check(release.await(6,TimeUnit.SECONDS))}
        }
        val first=ArtworkLoader(context,transport).apply{visible=true}
        val second=ArtworkLoader(context,transport).apply{visible=true}
        try {
            var a:Bitmap?=null
            var b:Bitmap?=null
            assertTrue(first.loadForMedia(episode,show,true,permit()){a=it})
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            assertTrue(second.loadForMedia(episode,show,true,permit()){b=it})
            release.countDown()
            await("Preferred cover for both consumers"){a!=null&&b!=null}
            for (image in listOf(requireNotNull(a),requireNotNull(b))) {
                assertEquals(Color.RED,imageColor(image))
                assertEquals(256,image.width)
                assertEquals(160,image.height)
                assertTrue(image.allocationByteCount<=256*256*4)
            }
            assertEquals(1,requests[episode])
            assertNull(requests[show])
        } finally {release.countDown();first.close();second.close()}
        val cacheOnly=ArtworkLoader(context,transport).apply{visible=true}
        try {
            var cached:Bitmap?=null
            assertTrue(cacheOnly.loadForMedia(episode,show,false,permit()){cached=it})
            await("Disk cache reused without network") {cached!=null}
            assertEquals(Color.RED,imageColor(requireNotNull(cached)))
            assertEquals(1,requests[episode])
        } finally {cacheOnly.close()}
    }

    @Test fun failedEpisodeFallsBackToPodcastAndOfflineUsesOnlyCache() {
        val missing="https://example.invalid/media-missing.png"
        val show="https://example.invalid/media-fallback.png"
        val requests=ConcurrentHashMap<String,Int>()
        val transport=network(mapOf(missing to null,show to art(Color.GREEN)),requests)
        val loader=ArtworkLoader(context,transport).apply{visible=true}
        try {
            var value:Bitmap?=null
            assertTrue(loader.loadForMedia(missing,show,true,permit()){value=it})
            await("Podcast fallback not delivered"){value!=null}
            assertEquals(Color.GREEN,imageColor(requireNotNull(value)))
            assertEquals(mapOf(missing to 1,show to 1),requests)
            var offline:Bitmap?=null
            assertTrue(loader.loadForMedia("https://example.invalid/never-fetch.png",show,false,permit()){offline=it})
            await("Cached podcast offline fallback"){offline!=null}
            assertEquals(Color.GREEN,imageColor(requireNotNull(offline)))
            assertEquals(2,requests.values.sum())
        } finally {loader.close()}
    }

    @Test fun canceledSelectionNeverReceivesOldBitmapAndEmptyOfflineDoesNotFetch() {
        val old="https://example.invalid/media-old.png"
        val next="https://example.invalid/media-next.png"
        val requests=ConcurrentHashMap<String,Int>()
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val transport=network(mapOf(old to art(Color.RED),next to art(Color.BLUE)),requests) {
            if(it==old) {entered.countDown();check(release.await(6,TimeUnit.SECONDS))}
        }
        val loader=ArtworkLoader(context,transport).apply{visible=true}
        try {
            val previous=permit()
            var oldValue:Bitmap?=null
            var currentValue:Bitmap?=null
            assertTrue(loader.loadForMedia(old,"",true,previous){oldValue=it})
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            previous.visible=false
            assertTrue(loader.loadForMedia(next,"",true,permit()){currentValue=it})
            release.countDown()
            await("New cover") {currentValue!=null}
            assertNull(oldValue)
            assertEquals(Color.BLUE,imageColor(requireNotNull(currentValue)))
            var impossible=false
            assertTrue(loader.loadForMedia("https://example.invalid/not-in-cache.png","",false,permit()){impossible=true})
            // Drain the bounded worker with a following cached request as a barrier.
            var done=false
            assertTrue(loader.loadForMedia(next,"",false,permit()){done=true})
            await("Cache-only queue drained"){done}
            assertFalse(impossible)
            assertEquals(2,requests.values.sum())
        } finally {release.countDown();loader.close()}
    }
}
