// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import android.content.pm.PackageInfo
import android.content.pm.Signature
import java.io.File
import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27])
@Suppress("DEPRECATION")
class ApkUpdateTest {
    private val hash = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
    private val url = "$CAST_TEST_RELEASES/download/v0.3.0/Castflow-0.3.0.apk"
    private val apk = UpdateCheck.Apk("0.3.0", "v0.3.0", url, 3, hash)
    private fun info(name: String, code: Int) = PackageInfo().apply {
        packageName = ApkUpdate.PACKAGE
        versionName = name
        versionCode = code
        signatures = arrayOf(Signature(byteArrayOf(1, 2)))
    }

    @Test fun onlyAnExactNewerSignedPackagePasses() {
        val old = info("0.2.0-beta.8", 10)
        ApkUpdate.verifyIdentity(old, info("0.3.0", 11), apk)
        for (wrong in listOf(info("0.3.0", 9), info("0.3.0", 10), info("0.3.1", 11),
            info("0.3.0", 11).apply { packageName = "other" },
            info("0.3.0", 11).apply { signatures = null },
            info("0.3.0", 11).apply { signatures = arrayOf(Signature(byteArrayOf(4))) })) {
            assertThrows(IllegalArgumentException::class.java) { ApkUpdate.verifyIdentity(old, wrong, apk) }
        }
        assertFalse(UpdateCheck.isUpgrade("0.3.0", "0.4.0-beta.1"))
        assertFalse(UpdateCheck.isUpgrade("0.3.0", "0.3.0"))
        assertFalse(UpdateCheck.isUpgrade("0.3.1", "0.3.0"))
    }

    private fun candidate(version: String) = UpdateCheck.Apk(version, "v$version",
        "$CAST_TEST_RELEASES/download/v$version/Castflow-$version.apk", 3, hash)

    @Test fun betaNeedsExplicitPermissionAndNeverOverridesSignatureOrVersionGuards() {
        val beta = candidate("0.4.0-beta.3")
        val incoming = info(beta.version, 17)
        for (old in listOf(info("0.3.0", 14), info("0.4.0-beta.2", 16))) {
            assertThrows(IllegalArgumentException::class.java) { ApkUpdate.verifyIdentity(old, incoming, beta) }
            ApkUpdate.verifyIdentity(old, incoming, beta, includeBeta = true)
            assertThrows(IllegalArgumentException::class.java) {
                ApkUpdate.verifyIdentity(old, info(beta.version, 17).apply { signatures = null }, beta, true)
            }
            assertThrows(IllegalArgumentException::class.java) {
                ApkUpdate.verifyIdentity(old, info(beta.version, 14), beta, true)
            }
        }
        assertFalse(UpdateCheck.isUpgrade("0.4.0-beta.2", "0.3.0", includeBeta = true))
        assertTrue(UpdateCheck.isUpgrade("0.4.0-beta.2", "0.4.0"))
    }

    @Test fun optOutBlocksStaleDownloadsBeforeConnectAndBeforeRedirect() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = UpdatePreferences(app)
        val beta = candidate("1.2.2-beta.2")
        assertFalse(preferences.includeBeta)
        assertThrows(IllegalArgumentException::class.java) {
            ApkUpdate.download(app, beta, {}) { error("Stale APK request reached the network") }
        }
        preferences.includeBeta = true
        var calls = 0
        assertThrows(IllegalArgumentException::class.java) {
            ApkUpdate.download(app, beta, {}) {
                calls++
                preferences.includeBeta = false
                ReleaseConnection(it, "", 302, mapOf("Location" to "https://release-assets.githubusercontent.com/file"))
            }
        }
        assertEquals(1, calls)
        assertTrue(ApkUpdate.directory(app).listFiles().orEmpty().isEmpty())
    }

    @Test fun rejectsTruncationOversizeCorruptionAndWrongChecksum() {
        for (body in listOf("ab", "abcd", "abd")) {
            assertThrows(IllegalArgumentException::class.java) {
                ApkUpdate.verifyBytes(body.byteInputStream(), apk) { _, _ -> }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ApkUpdate.verifyBytes("abc".byteInputStream(), apk.copy(sha256 = "0".repeat(64))) { _, _ -> }
        }
    }

    @Test fun rejectsUntrustedRedirectsBeforeConnecting() {
        val file = File.createTempFile("test", ".apk")
        try {
            for (target in listOf("http://github.com/a", "https://github.com.evil.invalid/a",
                "https://a@github.com/a", "https://github.com:444/a")) {
                assertThrows(IllegalArgumentException::class.java) {
                    ApkUpdate.fetch(apk, file, {}) {
                        assertEquals(url, it.toString())
                        ReleaseConnection(it, "", 302, mapOf("Location" to target))
                    }
                }
            }
        } finally { file.delete() }
    }

    @Test fun cancelledAndInvalidFilesNeverBecomeInstallable() {
        val app = RuntimeEnvironment.getApplication()
        try {
            assertThrows(InterruptedIOException::class.java) {
                ApkUpdate.download(app, candidate("1.2.2"), { Thread.currentThread().interrupt() }) { ReleaseConnection(it, "abc") }
            }
        } finally { Thread.interrupted() }
        assertTrue(ApkUpdate.directory(app).listFiles().orEmpty().isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            ApkUpdate.download(app, candidate("1.2.2"), {}) { ReleaseConnection(it, "abd") }
        }
        assertTrue(ApkUpdate.directory(app).listFiles().orEmpty().isEmpty())
    }

    @Test fun retryCanFollowAnOfficialAssetRedirectAndFinish() {
        val file = File.createTempFile("test", ".apk")
        val progress = mutableListOf<Int>()
        try {
            ApkUpdate.fetch(apk, file, { progress.add(it) }) {
                if (it.host == "github.com") ReleaseConnection(it, "", 302,
                    mapOf("Location" to "https://release-assets.githubusercontent.com/file"))
                else ReleaseConnection(it, "abc")
            }
            assertEquals("abc", file.readText())
            assertEquals(100, progress.last())
        } finally { file.delete() }
    }
}
