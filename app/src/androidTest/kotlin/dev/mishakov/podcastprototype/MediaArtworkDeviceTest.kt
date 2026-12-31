// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Notification
import android.app.NotificationManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Real user play route, foreground service, MediaController and actual system notification.
 * Synthetic bytes and only a guarded disposable AOSP emulator. */
@RunWith(AndroidJUnit4::class)
class MediaArtworkDeviceTest {
    private val probe=InstrumentationRegistry.getInstrumentation()
    private val context get()=probe.targetContext
    private val notifications get()=context.getSystemService(NotificationManager::class.java)
    private fun shell(command:String)=ParcelFileDescriptor.AutoCloseInputStream(
        probe.uiAutomation.executeShellCommand(command)).use{it.bufferedReader().readText().trim()}
    private fun notice()=notifications.activeNotifications.firstOrNull {
        it.id==EpisodePlaybackService.NOTIFICATION
    }?.notification
    @Suppress("DEPRECATION")
    private fun controller():MediaController? {
        val token=notice()?.extras?.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)?:return null
        return MediaController(context,token)
    }
    private fun waitFor(message:String,predicate:()->Boolean) {
        val end=SystemClock.elapsedRealtime()+25000
        while(SystemClock.elapsedRealtime()<end) {
            if(predicate()) return
            SystemClock.sleep(50)
        }
        fail(message)
    }
    private fun nodes(view:View):Sequence<View> = sequence {
        if(view.visibility!=View.VISIBLE) return@sequence
        yield(view)
        if(view is ViewGroup) for(i in 0 until view.childCount) yieldAll(nodes(view.getChildAt(i)))
    }
    private fun click(app:MainActivity,key:String) {
        val all=nodes(app.window.decorView).toList()
        val control=all.firstOrNull{it.contentDescription==key}
            ?:error("Missing action $key: "+all.mapNotNull{it.contentDescription})
        assertTrue(control.performClick())
    }
    private fun openPlay(app:MainActivity,ep:Podcast.Episode,downloaded:Boolean=false) {
        val label=if(downloaded) "Удалить скачанное: " else "Действия выпуска: "
        val action=nodes(app.window.decorView).first{it.contentDescription==label+ep.title}
        assertTrue((action.parent as View).performClick())
        assertTrue(ep.same(app.preview))
        click(app,"Воспроизвести: "+ep.title)
    }
    private fun png(color:Int):ByteArray {
        val b=Bitmap.createBitmap(640,480,Bitmap.Config.ARGB_8888)
        b.eraseColor(color)
        return try {ByteArrayOutputStream().also{check(b.compress(Bitmap.CompressFormat.PNG,100,it))}.toByteArray()}
        finally{b.recycle()}
    }
    private fun audio():ByteArray {
        val rate=8000;val count=rate*90
        return ByteBuffer.allocate(44+count*2).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray());putInt(capacity()-8);put("WAVEfmt ".toByteArray())
            putInt(16);putShort(1);putShort(1);putInt(rate);putInt(rate*2);putShort(2);putShort(16)
            put("data".toByteArray());putInt(count*2)
            repeat(count){ putShort((sin(2.0*PI*220*it/rate)*350).toInt().toShort()) }
        }.array()
    }
    private fun color(b:Bitmap)=b.getPixel(b.width/2,b.height/2)
    private fun largeIconColor(n:Notification):Int? {
        val icon=n.getLargeIcon()?:return null
        val drawable=icon.loadDrawable(context)?:return null
        val b=Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888)
        try { drawable.setBounds(0,0,16,16);drawable.draw(Canvas(b));return color(b) }
        finally{b.recycle()}
    }
    private fun verify(title:String,expectedColor:Int) {
        waitFor("Media metadata and notification artwork never reached $title") {
            val player=controller()
            val data=player?.metadata
            val n=notice()
            player?.playbackState?.state==PlaybackState.STATE_PLAYING &&
                data!=null && data.getString(MediaMetadata.METADATA_KEY_TITLE)==title &&
                data.getBitmap(MediaMetadata.METADATA_KEY_ART)?.let{color(it)==expectedColor}==true &&
                n!=null && largeIconColor(n)==expectedColor
        }
        val metadata=requireNotNull(controller()?.metadata)
        assertEquals("Синтетический подкаст",metadata.getString(MediaMetadata.METADATA_KEY_ARTIST))
        for(key in listOf(MediaMetadata.METADATA_KEY_ART,MediaMetadata.METADATA_KEY_ALBUM_ART,MediaMetadata.METADATA_KEY_DISPLAY_ICON)){
            val image=requireNotNull(metadata.getBitmap(key))
            assertEquals(expectedColor,color(image))
            assertTrue(maxOf(image.width,image.height)<=256)
        }
        val n=requireNotNull(notice())
        assertEquals(R.drawable.ic_playback_notification,n.smallIcon.resId)
        assertEquals(Notification.CATEGORY_TRANSPORT,n.category)
        assertEquals(Notification.VISIBILITY_PRIVATE,n.visibility)
        assertEquals(listOf("Назад на 15 секунд","Пауза","Вперёд на 30 секунд"),n.actions.map{it.title.toString()})
        assertTrue((controller()?.playbackState?.actions?:0L) and PlaybackState.ACTION_PAUSE != 0L)
    }
    private fun systemNodeContains(node:AccessibilityNodeInfo?,text:String):Boolean {
        if(node==null)return false
        if(node.text?.toString()?.contains(text)==true || node.contentDescription?.toString()?.contains(text)==true) return true
        return (0 until node.childCount).any{systemNodeContains(node.getChild(it),text)}
    }
    private fun captureSystem(output:File,title:String,command:String,name:String) {
        val result=shell(command)
        SystemClock.sleep(1100)
        val root=probe.uiAutomation.rootInActiveWindow
        val system=root?.packageName?.toString()=="com.android.systemui"
        val visible=systemNodeContains(root,title)
        val screenshot=requireNotNull(probe.uiAutomation.takeScreenshot())
        try {File(output,"$name.png").outputStream().use{assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG,100,it))}}
        finally {screenshot.recycle()}
        File(output,"system-ui.txt").appendText("$name: systemUI=$system episodeTitle=$visible commandResult=$result\n")
    }
    @Test fun sessionArtworkControlsAndOfflineFallback() {
        if(InstrumentationRegistry.getArguments().getString("systemArtworkFixture")!="true")return
        assertEquals("1",shell("getprop ro.kernel.qemu"))
        val source="https://example.invalid/system-art/feed.xml"
        val show="Синтетический подкаст"
        val podcastArt="https://example.invalid/system-art/show.png"
        val preferred="https://example.invalid/system-art/preferred.png"
        val missing="https://example.invalid/system-art/missing.png"
        val offlineArt="https://example.invalid/system-art/offline-unavailable.png"
        fun ep(name:String,url:String,art:String,date:Long)=Podcast.Episode(source,show,name,
            "https://example.invalid/system-art/$url.wav",90,date,"Описание",art)
        val a=ep("AC016 Preferred cover","a",preferred,3)
        val b=ep("AC016 Podcast fallback","b",missing,2)
        val c=ep("AC016 Offline cover","c",offlineArt,1)
        val red=png(Color.RED);val green=png(Color.GREEN);val wav=audio()
        val hits=ConcurrentHashMap<String,Int>()
        val transport=Transport { url ->
            val key=url.toString()
            hits.merge(key,1,Int::plus)
            val body=when(key){
                preferred->red;podcastArt->green;missing,offlineArt->null
                a.audio,b.audio,c.audio->wav
                else->error("Unexpected synthetic request")
            }
            object:HttpURLConnection(url){
                override fun getResponseCode()=if(body==null)404 else 200
                override fun getContentType()=if(key.endsWith(".png"))"image/png" else "audio/wav"
                override fun getContentLengthLong()=body?.size?.toLong()?:0L
                override fun getInputStream()=ByteArrayInputStream(requireNotNull(body))
                override fun connect()=Unit
                override fun disconnect()=Unit
                override fun usingProxy()=false
            }
        }
        // Seed the existing shared cache so the initial subscription row does not
        // need any unprovided network. The preferred episode is deliberately cold.
        lateinit var seed:ArtworkLoader
        val cached=CountDownLatch(1)
        probe.runOnMainSync {
            seed=ArtworkLoader(context,transport).apply{visible=true}
            assertTrue(seed.loadForMedia(podcastArt,"",true,ArtworkPermit().apply{visible=true}){
                assertEquals(Color.GREEN,color(it));cached.countDown()
            })
        }
        assertTrue(cached.await(8,TimeUnit.SECONDS))
        probe.runOnMainSync {seed.close()}
        Library(context).use { db ->
            assertTrue(db.load().shows.isEmpty())
            db.save(Podcast(source,show,listOf(a,b,c),podcastArt),false)
        }
        val downloads=EpisodeDownloads.get(context)
        assertTrue(downloads.enqueue(c,transport))
        downloads.run(requireNotNull(downloads.next())){}
        assertEquals(TransferMode.READY,downloads.view(c).mode)
        val output=requireNotNull(context.getExternalFilesDir("ac016-media-art"))
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitFor("App ready"){var ready=false;scenario.onActivity{ready=it.ready};ready}
                scenario.onActivity { app ->
                    MainActivity::class.java.getDeclaredField("transport").apply{isAccessible=true;set(app,transport)}
                    MainActivity::class.java.getDeclaredField("artwork").apply{
                        isAccessible=true
                        (get(app) as ArtworkLoader).close()
                        set(app,ArtworkLoader(app,transport).apply{visible=true})
                    }
                    click(app,"Лента")
                    openPlay(app,a)
                }
                verify(a.title,Color.RED)
                assertEquals(1,hits[preferred])
                assertEquals(1,hits[podcastArt])
                captureSystem(output,a.title,"cmd statusbar expand-notifications","notification-shade")
                captureSystem(output,a.title,"cmd statusbar expand-settings","quick-settings")
                shell("cmd statusbar collapse")
                SystemClock.sleep(500)
                scenario.onActivity { app ->
                    app.goBack()
                    openPlay(app,b)
                }
                verify(b.title,Color.GREEN)
                assertTrue((hits[missing]?:0)>0)
                assertEquals(1,hits[podcastArt])
                // The downloaded episode has an uncached preferred cover: the
                // app and media service must use cached show art without HTTP.
                scenario.onActivity { app ->
                    app.goBack()
                    click(app,"Загрузки")
                    openPlay(app,c,downloaded=true)
                }
                verify(c.title,Color.GREEN)
                assertNull(hits[offlineArt])
                assertEquals(1,hits[c.audio]) // initial download only, no audio streaming
                // A nonzero marker makes a restart from the beginning observable.
                // The runtime position after a decoder tick is not the Android
                // MediaController estimate (PLAYING snapshots are extrapolated by
                // MediaSessionRecord since the last published position).
                fun decodedPosition(): Int {
                    var value = -1
                    probe.runOnMainSync { value = PlaybackRuntime.get(context).player.position }
                    return value
                }
                val media=requireNotNull(controller())
                media.transportControls.seekTo(24_000L)
                waitFor("The offline decoder did not progress from the seek marker") {
                    val position = decodedPosition()
                    position in 24_300..28_000
                }
                val before=requireNotNull(media.playbackState).position
                val beforeDecoded=decodedPosition()
                media.transportControls.pause()
                waitFor("Pause via actual system media session"){media.playbackState?.state==PlaybackState.STATE_PAUSED}
                val pausedDecoded=decodedPosition()
                val paused=requireNotNull(media.playbackState).position
                assertTrue("Pause rewound decoder: before=$beforeDecoded paused=$pausedDecoded",
                    pausedDecoded >= beforeDecoded)
                assertEquals("Paused media session must report the sampled decoder position",
                    pausedDecoded.toLong(), paused)
                assertEquals(Color.GREEN,color(requireNotNull(media.metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART))))
                SystemClock.sleep(800)
                assertEquals("Decoder position changed while paused",pausedDecoded,decodedPosition())
                media.transportControls.play()
                waitFor("Resume via actual system media session"){media.playbackState?.state==PlaybackState.STATE_PLAYING}
                val firstResumed=requireNotNull(media.playbackState).position
                val firstResumedDecoded=decodedPosition()
                assertTrue("Resume rewound decoder: paused=$pausedDecoded resumed=$firstResumedDecoded",
                    firstResumedDecoded >= pausedDecoded)
                // Compare the extrapolated controller snapshot only after new
                // real progress, rather than immediately after publishing PLAYING
                // from the last (coarser) decoder sample. Keep the original
                // monotonic controller assertion and check the decoder throughout.
                waitFor("Offline decoder/media position did not advance after resume") {
                    val resumedDecoded=decodedPosition()
                    assertTrue("Decoder returned to an earlier position: paused=$pausedDecoded resumed=$resumedDecoded",
                        resumedDecoded >= pausedDecoded)
                    resumedDecoded > pausedDecoded + 300 &&
                        (media.playbackState?.position?:-1L)>=before
                }
                verify(c.title,Color.GREEN)
                assertNull(hits[offlineArt])
                assertEquals(1,hits[c.audio])
                val after=requireNotNull(media.playbackState).position
                assertTrue("Media position regressed: before=$before after=$after",after>=before)
                File(output,"system-ui.txt").appendText(
                    "pause/resume: controller before=$before paused=$paused firstResumed=$firstResumed after=$after; "+
                        "decoder before=$beforeDecoded paused=$pausedDecoded firstResumed=$firstResumedDecoded after=${decodedPosition()}\n")
            }
        } finally {
            shell("cmd statusbar collapse")
            probe.runOnMainSync {PlaybackRuntime.get(context).select(null,0)}
            waitFor("Service did not close"){notice()==null}
            downloads.delete(c)
            Library(context).use{it.remove(source)}
        }
    }
}
