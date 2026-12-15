// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/** Dedicated CI entry point: launch each actual signed migration APK and read its native views. */
@RunWith(AndroidJUnit4::class)
class UpgradeLaunchProbe {
    private fun labels(root: View): Sequence<String> = sequence {
        if (root.visibility == View.VISIBLE) {
            if (root is TextView) yield(root.text.toString())
            if (root is ViewGroup) {
                for (i in 0 until root.childCount) yieldAll(labels(root.getChildAt(i)))
            }
        }
    }

    @Test fun opensTheSeededSubscription() {
        val probe = InstrumentationRegistry.getInstrumentation()
        val context = probe.targetContext
        assertTrue("Only the disposable debug migration fixture is supported",
            context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        assertTrue("Use the explicitly seeded CI probe", InstrumentationRegistry.getArguments()
            .getString("upgradeFixture") == "true")
        val activity = probe.startActivitySync(Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(context.packageName, "dev.mishakov.podcastprototype.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var observed = emptyList<String>()
        try {
            val deadline = SystemClock.elapsedRealtime() + 30_000
            while (SystemClock.elapsedRealtime() < deadline) {
                probe.runOnMainSync { observed = labels(activity.window.decorView).take(12).toList() }
                if ("CI Migration" in observed) return
                SystemClock.sleep(75)
            }
            fail("The installed APK did not render the synthetic subscription: " + observed.joinToString().take(500))
        } finally {
            probe.runOnMainSync { activity.finish() }
        }
    }

    @Test fun opensTheSeparateBetaWithoutThePrototypeSubscription() {
        val probe = InstrumentationRegistry.getInstrumentation()
        assertTrue("Use the explicitly seeded CI probe", InstrumentationRegistry.getArguments()
            .getString("upgradeFixture") == "true")
        val deadline = SystemClock.elapsedRealtime() + 30_000
        val beta = "dev.mishakov.awesomecast"
        var observed = "<no active window>"
        val automation = probe.uiAutomation
        val launch = automation.executeShellCommand(
            "am start -W -n $beta/dev.mishakov.podcastprototype.MainActivity"
        )
        val started = ParcelFileDescriptor.AutoCloseInputStream(launch).use { it.bufferedReader().readText() }
        assertTrue("Android did not start the separate beta", "Status: ok" in started)
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = automation.rootInActiveWindow
            if (root != null) {
                try {
                    observed = root.packageName?.toString().orEmpty()
                    if (observed == beta) {
                        val labels = mutableListOf<String>()
                        collect(root, labels, 0)
                        observed += ": " + labels.take(12).joinToString()
                        if ("Ссылка на RSS" in labels) {
                            assertTrue("Prototype subscription leaked into the beta profile", "CI Migration" !in labels)
                            return
                        }
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }
            SystemClock.sleep(150)
        }
        fail("The separate beta did not show the empty library: " + observed.take(500))
    }

    @Suppress("DEPRECATION")
    private fun collect(node: AccessibilityNodeInfo, labels: MutableList<String>, depth: Int) {
        if (depth > 16 || labels.size > 96) return
        node.text?.toString()?.let(labels::add)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try { collect(child, labels, depth + 1) } finally { child.recycle() }
        }
    }
}
