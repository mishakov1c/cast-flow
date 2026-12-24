// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The debug probe drives ONLY public UI of the official non-debuggable signed APK.
 * It is not signed with the production key and cannot read the release's private storage. */
@RunWith(AndroidJUnit4::class)
class PublicCastflowUpdaterProbe {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val automation get() = instrument.uiAutomation
    private val release = "dev.mishakov.awesomecast"
    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        automation.executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun find(root: AccessibilityNodeInfo?, pkg: String, predicate: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.packageName?.toString() == pkg && root.isVisibleToUser && predicate(root)) return root
        for (i in 0 until root.childCount) find(root.getChild(i), pkg, predicate)?.let { return it }
        return null
    }

    private fun click(node: AccessibilityNodeInfo) {
        var target: AccessibilityNodeInfo? = node
        while (target != null) {
            if (target.isClickable && target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
            target = target.parent
        }
        throw AssertionError("Expected visible clickable UI node")
    }

    private fun label(pkg: String, value: String, contains: Boolean = false, timeout: Long = 90_000): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + timeout
        var systemWaits = 0
        while (SystemClock.elapsedRealtime() < deadline) {
            val tree = automation.rootInActiveWindow
            find(tree, pkg) { n ->
                val values = listOf(n.text?.toString().orEmpty(), n.contentDescription?.toString().orEmpty())
                values.any { if (contains) value in it else value == it }
            }?.let { return it }
            val systemAnr = find(tree, "android") {
                it.text?.toString() in listOf("Quickstep isn't responding", "Process system isn't responding")
            }
            if (systemAnr != null && systemWaits++ < 3) {
                find(tree, "android") { it.text?.toString() == "Wait" }?.let { click(it) }
                SystemClock.sleep(10_000)
                shell("am start -W -n $release/dev.mishakov.podcastprototype.MainActivity")
            } else SystemClock.sleep(300)
        }
        throw AssertionError("Missing UI $value; active=" + automation.rootInActiveWindow?.packageName)
    }

    private fun report(message: String) = instrument.sendStatus(2, android.os.Bundle().apply {
        putString("stream", "\n$message\n")
    })

    private fun proof(name: String) {
        val root = requireNotNull(instrument.targetContext.getExternalFilesDir(null))
        val dir = File(root, "public-updater-proof").apply { mkdirs() }
        val shot = requireNotNull(automation.takeScreenshot())
        File(dir, "$name.png").outputStream().use { assertTrue(shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        shot.recycle()
    }

    @Test fun realPublishedUpdaterChecksStableAndBetaAndVerifiesApk() {
        check(InstrumentationRegistry.getArguments().getString("publicUpdaterProbe") == "true")
        check(instrument.targetContext.packageName == "dev.mishakov.podcastprototype")
        check(shell("getprop ro.kernel.qemu").trim() == "1")
        check(shell("getprop ro.build.version.sdk").trim() == "35")
        check("uid=2000(shell)" in shell("id") && "Enforcing" in shell("getenforce"))
        val baseline = shell("dumpsys package $release")
        check("versionCode=19 " in baseline && "versionName=1.0.0" in baseline)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val readyDeadline = SystemClock.elapsedRealtime() + 30_000
            var debugReady = false
            while (!debugReady && SystemClock.elapsedRealtime() < readyDeadline) {
                scenario.onActivity { debugReady = it.ready }
                if (!debugReady) SystemClock.sleep(150)
            }
            assertTrue("Independent debug probe launcher did not become ready", debugReady)
            check("Status: ok" in shell("am start -W -n $release/dev.mishakov.podcastprototype.MainActivity"))
            click(label(release, "Настройки"))
            click(label(release, "Проверить обновления"))
            label(release, "Установлена последняя версия", timeout = 130_000)
            label(release, "Castflow 1.0.0 · Стабильный канал")
            proof("stable")
            report("PASS published 1.0.0 stable channel keeps 1.0.0")
            click(label(release, "Закрыть"))
            click(label(release, "Получать бета-версии"))
            label(release, "Доступно обновление 1.1.0-beta.1", contains = true, timeout = 130_000)
            label(release, "Castflow 1.0.0 · Бета-канал")
            proof("beta")
            report("PASS published 1.0.0 opt-in beta discovers 1.1.0-beta.1 via HTTPS")
            click(label(release, "Скачать APK"))
            label(release, "Версия 1.1.0-beta.1 проверена.", contains = true, timeout = 180_000)
            proof("verified")
            check("versionName=1.0.0" in shell("dumpsys package $release"))
            report("PASS existing app fetched public signed APK and validated bytes, package, signer and version before Android installation")
        }
    }
}