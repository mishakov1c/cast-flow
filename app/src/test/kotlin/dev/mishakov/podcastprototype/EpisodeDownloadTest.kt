// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class EpisodeDownloadTest {
    @get:Rule val tmp = TemporaryFolder()
    private val source = "https://example.invalid/feed"
    private val sample = "https://example.invalid/ep.wav"

    private fun media(
        bytes: ByteArray, length: Long, mime: String = "audio/wav", status: Int = 200,
        header: (HttpURLConnection) -> Unit = {}
    ) = Transport(Transport.Connector { url ->
        check(url.toString() == sample)
        object : HttpURLConnection(url) {
            override fun getResponseCode(): Int {
                header(this)
                return status
            }
            override fun getContentLengthLong() = length
            override fun getContentType() = mime
            override fun getInputStream() = ByteArrayInputStream(bytes)
            override fun disconnect() = Unit
            override fun connect() = Unit
            override fun usingProxy() = false
        }
    })

    @Test fun streamedFullBodyVerifiesLengthAndNeverRequestsARange() {
        val bytes = ByteArray(170_000) { (it % 231).toByte() }
        for (length in listOf(bytes.size.toLong(), -1L)) {
            val out = ByteArrayOutputStream()
            var progress = -1L
            val transport = media(bytes, length, header = {
                assertEquals("identity", it.getRequestProperty("Accept-Encoding"))
                assertNull(it.getRequestProperty("Range"))
            })
            transport.copyEpisode(sample, out, { false }) { read, expected ->
                assertEquals(length, expected)
                assertTrue(read >= progress)
                progress = read
            }
            assertArrayEquals(bytes, out.toByteArray())
            assertEquals(bytes.size.toLong(), progress)
        }
    }

    @Test fun rejectsPartialTruncatedWrongMimeAndOversizedBeforePromotion() {
        val bytes = byteArrayOf(65, 66, 67)
        for (candidate in listOf(
            media(bytes, 5L), media(bytes, 3L, status = 206),
            media(bytes, 3L, mime = "text/html"),
            media(bytes, EPISODE_CAP + 1),
            media(byteArrayOf(), -1L)
        )) assertThrows(IOException::class.java) {
            candidate.copyEpisode(sample, ByteArrayOutputStream(), { false }) { _, _ -> }
        }
    }

    @Test fun downloadCanBeCancelledDuringCopy() {
        val data = ByteArray(200_000)
        var cancelled = false
        val out = ByteArrayOutputStream()
        assertThrows(InterruptedIOException::class.java) {
            media(data, data.size.toLong()).copyEpisode(sample, out, { cancelled }) { done, _ ->
                if (done > 0) cancelled = true
            }
        }
        assertTrue(out.size() in 1 until data.size)
    }

    @Test fun interruptedFilesNeverAppearPlayableAndAtomicMoveSurvivesRelaunch() {
        val folder = tmp.newFolder()
        val files = DownloadFiles(folder) { Long.MAX_VALUE / 2 }
        val id = episodeKey(source, sample)
        assertNotEquals(id, episodeKey(source + "2", sample))
        assertEquals(TransferMode.NONE, files.snapshot(id).mode)
        files.prepare(id)
        val incomplete = files.part(id, UUID.randomUUID()).apply { writeBytes(byteArrayOf(99, 10)) }
        assertNull(files.audio(id))
        assertEquals(TransferMode.FAILED, files.snapshot(id).mode)
        val reopened = DownloadFiles(folder) { Long.MAX_VALUE / 2 }
        reopened.cleanupInterruptedParts()
        assertFalse(incomplete.exists())
        assertNull(reopened.audio(id))
        val part = reopened.part(id, UUID.randomUUID()).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        reopened.commit(id, part)
        File(folder, "$id.pending").createNewFile() // death after atomic rename, before cleanup
        assertEquals(TransferMode.READY, files.snapshot(id).mode)
        assertArrayEquals(byteArrayOf(1, 2, 3), files.audio(id)?.readBytes())
        reopened.reject(id)
        assertEquals(TransferMode.FAILED, reopened.snapshot(id).mode)
        assertNull(reopened.audio(id))
        assertTrue(File(folder, "$id.audio").exists()) // never silently delete a rejected existing download
        files.delete(id)
        assertEquals(TransferMode.NONE, reopened.snapshot(id).mode)
    }

    @Test fun insufficientFreeSpaceRefusesTransfer() {
        val files = DownloadFiles(tmp.newFolder()) { MIN_FREE_SPACE - 1 }
        val id = episodeKey(source, sample)
        val error = assertThrows(Problem::class.java) { files.prepare(id) }
        assertEquals(DOWNLOAD_SPACE, error.message)
        assertEquals(TransferMode.NONE, files.snapshot(id).mode)
    }
}
