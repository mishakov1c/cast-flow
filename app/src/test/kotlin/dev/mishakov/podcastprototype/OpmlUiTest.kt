// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class OpmlUiTest {
    private fun views(view: View): Sequence<View> = sequence {
        if (view.visibility != View.VISIBLE) return@sequence
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(views(view.getChildAt(i)))
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        repeat(600) {
            shadowOf(Looper.getMainLooper()).idleFor(20, TimeUnit.MILLISECONDS)
            if (condition()) return
            Thread.sleep(6)
        }
        fail(message)
    }

    private fun pressMenu(app: MainActivity, position: Int) {
        val root = requireNotNull(app.findViewById<View>(android.R.id.content))
        assertTrue(views(root).filterIsInstance<TextView>().first { it.text.toString() == "Импорт и экспорт OPML" }.performClick())
        val list = requireNotNull(ShadowAlertDialog.getLatestAlertDialog().listView)
        val item = list.adapter.getView(position, null, list)
        assertTrue(list.performItemClick(item, position, list.adapter.getItemId(position)))
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun subscriptionEntryUsesSafAndOnlyWritesAfterPreviewConfirmation() {
        val syntheticUrl = "https://example.invalid/new.xml?pass=synthetic"
        val input = Uri.parse("content://com.example.fixture/in.opml")
        val output = Uri.parse("content://com.example.fixture/out.opml")
        val feed = Opml.Feed(syntheticUrl, "Demo")
        val bytes = ByteArrayOutputStream()
        Robolectric.buildActivity(MainActivity::class.java).setup().use { scenario ->
            val app = scenario.get()
            waitFor("Synthetic library did not open") { app.ready }
            val resolver = shadowOf(app.contentResolver)
            resolver.registerInputStreamSupplier(input) { Opml.export(listOf(feed)).inputStream() }
            resolver.registerOutputStream(output, bytes)
            val native = shadowOf(app)
            pressMenu(app, 0)
            val read = requireNotNull(native.nextStartedActivityForResult).intent
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, read.action)
            assertTrue(read.hasCategory(Intent.CATEGORY_OPENABLE))
            native.receiveResult(read, Activity.RESULT_OK, Intent().setData(input))
            waitFor("Preview was not displayed") {
                val dialog = ShadowAlertDialog.getLatestAlertDialog()
                dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.text?.toString() == "Добавить"
            }
            assertTrue(app.library.shows.isEmpty())
            Library(app).use { assertTrue(it.opmlSubscriptions().isEmpty()) }
            val preview = ShadowAlertDialog.getLatestAlertDialog()
            val copy = views(requireNotNull(preview.window).decorView).filterIsInstance<TextView>()
                .joinToString("\n") { it.text.toString() }
            assertTrue(copy.contains("Новых: 1"))
            assertFalse(copy.contains("pass=synthetic"))
            assertTrue(preview.getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            waitFor("Confirm did not add the placeholder") { app.library.shows.containsKey(syntheticUrl) }
            assertTrue(app.library.shows.getValue(syntheticUrl).episodes.isEmpty())
            assertEquals(listOf(feed), Library(app).use { it.opmlSubscriptions() })
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            pressMenu(app, 1)
            assertTrue(ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick())
            shadowOf(Looper.getMainLooper()).idle()
            val write = requireNotNull(native.nextStartedActivityForResult).intent
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, write.action)
            assertEquals("Castflow.opml", write.getStringExtra(Intent.EXTRA_TITLE))
            native.receiveResult(write, Activity.RESULT_OK, Intent().setData(output))
            waitFor("No OPML was written to the provider") { bytes.size() > 0 }
            assertEquals(listOf(feed), Opml.parse(bytes.toByteArray().inputStream()).feeds)
        }
    }
}
