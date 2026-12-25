// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EpisodeDownloadActionTest {
    @Test fun stateDispatchAndReadyNeverDeletes() {
        val context = RuntimeEnvironment.getApplication()
        var status = TransferView(TransferMode.NONE)
        var requests = 0
        var cancels = 0
        val action = EpisodeDownloadAction(context, Design(context), { status },
            { requests++; status = TransferView(TransferMode.QUEUED) },
            { cancels++; status = TransferView(TransferMode.NONE) })
        assertEquals("Скачать выпуск", action.contentDescription)
        assertTrue(action.performClick())
        assertEquals(1, requests)
        assertTrue(action.contentDescription.contains("Отменить загрузку"))
        status = TransferView(TransferMode.DOWNLOADING, 42, 100)
        action.bind(status)
        assertTrue(action.contentDescription.contains("42%"))
        assertTrue(action.performClick())
        assertEquals(1, cancels)
        assertEquals("Скачать выпуск", action.contentDescription)
        status = TransferView(TransferMode.FAILED, reason = "Нет сети")
        action.bind(status)
        assertTrue(action.contentDescription.contains("Нет сети"))
        assertTrue(action.performClick())
        assertEquals(2, requests)
        // A click racing a completion must also be harmless.
        status = TransferView(TransferMode.READY)
        assertTrue(action.performClick())
        assertEquals("Скачано", action.contentDescription)
        assertFalse(action.isClickable)
        assertFalse(action.performClick())
        assertNull(action.background)
        assertEquals(2, requests)
        assertEquals(1, cancels)
    }

    @Test fun unknownSizeAndReadabilityNeverFakePercentage() {
        val context = RuntimeEnvironment.getApplication()
        var status = TransferView(TransferMode.DOWNLOADING, 5120)
        val action = EpisodeDownloadAction(context, Design(context), { status }, {}, {})
        assertFalse(action.contentDescription.contains("%"))
        assertTrue(action.contentDescription.contains("Отменить загрузку"))
        assertEquals("5К", EpisodeDownloadAction.compactBytes(5120))
        assertEquals("1М", EpisodeDownloadAction.compactBytes(1048576))
        assertEquals(0, EpisodeDownloadAction.percent(TransferView(TransferMode.DOWNLOADING, -10, 100)))
        assertEquals(100, EpisodeDownloadAction.percent(TransferView(TransferMode.DOWNLOADING, 110, 100)))
        assertEquals(42, EpisodeDownloadAction.percent(TransferView(TransferMode.DOWNLOADING, 42, 100)))
    }

    @Test fun slotDoesNotChangeGeometryOnAnyTransferState() {
        val context = RuntimeEnvironment.getApplication()
        val design = Design(context)
        var status = TransferView(TransferMode.NONE)
        val action = EpisodeDownloadAction(context, design, { status }, {}, {})
        val spec = View.MeasureSpec.makeMeasureSpec(design.dp(48), View.MeasureSpec.EXACTLY)
        for (mode in TransferMode.entries) {
            status = TransferView(mode, 21, 50)
            action.bind(status)
            action.measure(spec, spec)
            action.layout(0, 0, action.measuredWidth, action.measuredHeight)
            assertEquals(design.dp(48), action.width)
            assertEquals(design.dp(48), action.height)
            val shown = (0 until action.childCount).map(action::getChildAt).single { it.visibility == View.VISIBLE }
            assertEquals(design.dp(32), shown.width)
            assertEquals(design.dp(32), shown.height)
            assertEquals(design.dp(8), shown.left)
            assertEquals(design.dp(8), shown.top)
        }
    }
}
