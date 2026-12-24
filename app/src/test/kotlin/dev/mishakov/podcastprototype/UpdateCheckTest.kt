// SPDX-License-Identifier: GPL-3.0-only
package dev.mishakov.podcastprototype

import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal const val CAST_TEST_RELEASES = "https://github.com/mishakov1c/cast-flow/releases"

internal class ReleaseConnection(
    url: URL,
    private val json: String,
    private val status: Int = 200,
    private val headers: Map<String, String> = emptyMap(),
    private val reportedLength: Long = -1,
) : HttpURLConnection(url) {
    var closed = false
        private set

    override fun getResponseCode() = status
    override fun getHeaderField(name: String?) = name?.let(headers::get)
    override fun getContentLengthLong() = reportedLength
    override fun getInputStream(): ByteArrayInputStream {
        check(status == 200) { "An error body was read" }
        return ByteArrayInputStream(json.toByteArray(Charsets.UTF_8))
    }
    override fun disconnect() { closed = true }
    override fun usingProxy() = false
    override fun connect() = Unit
}

internal fun releaseJson(
    version: String,
    name: String = "Castflow-$version.apk",
    url: String = "$CAST_TEST_RELEASES/download/v$version/$name",
    prerelease: Boolean = "-beta." in version,
    draft: Boolean = false,
    state: String = "uploaded",
    size: Long = 100,
): JSONObject = JSONObject().put("tag_name", "v$version").put("draft", draft)
    .put("prerelease", prerelease).put("html_url", "https://example.invalid/untrusted")
    .put("assets", JSONArray().put(JSONObject().put("name", name).put("browser_download_url", url)
        .put("state", state).put("size", size).put("digest", "sha256:" + "a".repeat(64))))

internal fun releaseList(vararg releases: JSONObject): String =
    JSONArray().apply { releases.forEach { put(it) } }.toString()

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UpdateCheckTest {
    private fun fake(installed: String, vararg releases: JSONObject, includeBeta: Boolean = false) =
        UpdateCheck.checkGitHub(installed, includeBeta) { ReleaseConnection(it, releaseList(*releases)) }

    private fun staticFeed(vararg releases: JSONObject) = JSONObject()
        .put("schemaVersion", 1).put("repository", "mishakov1c/cast-flow")
        .put("releases", JSONArray(releaseList(*releases))).toString()

    @Test fun explicitChannelAppliesToCatalogAndFallbackRegardlessOfInstalledVersion() {
        val preview = releaseJson("0.4.0-beta.3")
        val stable = releaseJson("0.3.0")
        for (fallback in listOf(false, true)) {
            fun offered(installed: String, beta: Boolean, vararg releases: JSONObject): UpdateCheck.Result {
                val hosts = mutableListOf<String>()
                val result = UpdateCheck.check(installed, includeBeta = beta) { url ->
                    hosts.add(url.host)
                    if (url.toString() == UpdateCheck.STATIC)
                        ReleaseConnection(url, if (fallback) "{broken" else staticFeed(*releases))
                    else ReleaseConnection(url, releaseList(*releases))
                }
                val expected = listOf("raw.githubusercontent.com", "api.github.com")
                assertEquals(if (fallback) expected else expected.take(1), hosts)
                return result
            }
            val accepted = releaseJson("0.4.0-beta.4")
            val one = releaseJson("1.0.0")
            for (includeBeta in listOf(false, true)) {
                for (installed in listOf("0.3.0", "0.4.0-beta.4")) {
                    val update = offered(installed, includeBeta, accepted, one, stable) as UpdateCheck.Result.Available
                    assertEquals("1.0.0", update.apk?.version)
                }
                assertEquals(UpdateCheck.Result.Current("1.0.0", false),
                    offered("1.0.0", includeBeta, accepted, one))
            }
            for (installed in listOf("0.3.0", "0.4.0-beta.2")) {
                val selected = offered(installed, true, stable, preview) as UpdateCheck.Result.Available
                assertEquals("0.4.0-beta.3", selected.apk?.version)
                assertEquals(UpdateCheck.Result.Current("0.3.0", installed != "0.3.0"),
                    offered(installed, false, stable, preview))
                assertEquals(UpdateCheck.Result.NoRelease, offered(installed, false, preview))
                val next = offered(installed, false, preview, releaseJson("0.4.0")) as UpdateCheck.Result.Available
                assertEquals("0.4.0", next.version)
            }
        }
        assertEquals(UpdateCheck.Result.NoRelease, fake("0.4.0-beta.2", preview))
    }

    @Test fun stableOneCanOptIntoAc017AndLaterReturnToStable() {
        val stable = releaseJson("1.0.0")
        val candidate = releaseJson("1.1.0-beta.1")
        for (fallback in listOf(false, true)) {
            fun check(installed: String, beta: Boolean, vararg releases: JSONObject) =
                UpdateCheck.check(installed, includeBeta = beta) { url ->
                    if (url.toString() == UpdateCheck.STATIC)
                        ReleaseConnection(url, if (fallback) "{broken" else staticFeed(*releases))
                    else ReleaseConnection(url, releaseList(*releases))
                }
            assertEquals(UpdateCheck.Result.Current("1.0.0", false), check("1.0.0", false, stable, candidate))
            assertEquals("1.1.0-beta.1", (check("1.0.0", true, stable, candidate) as UpdateCheck.Result.Available).version)
            assertEquals(UpdateCheck.Result.Current("1.0.0", true), check("1.1.0-beta.1", false, stable, candidate))
            assertEquals(UpdateCheck.Result.Current("1.1.0-beta.1", false), check("1.1.0-beta.1", true, stable, candidate))
            assertEquals("1.1.0", (check("1.1.0-beta.1", false, candidate, releaseJson("1.1.0")) as UpdateCheck.Result.Available).version)
        }
    }

    @Test fun validStaticCatalogNeverSpendsGithubApiQuota() {
        val seen = mutableListOf<String>()
        val result = UpdateCheck.check("0.2.0-beta.4", includeBeta = true) { url ->
            seen.add(url.toString())
            if (url.toString() == UpdateCheck.STATIC)
                ReleaseConnection(url, staticFeed(releaseJson("0.2.0-beta.10"), releaseJson("0.2.0-beta.2")))
            else ReleaseConnection(url, "", status = 429)
        }
        assertEquals(listOf(UpdateCheck.STATIC), seen)
        assertEquals("0.2.0-beta.10", (result as UpdateCheck.Result.Available).version)
    }

    @Test fun acceptedBetaMovesToStableAndIgnoresLaterPreviewsAfterUpgrade() {
        fun check(installed: String, vararg releases: JSONObject) = UpdateCheck.check(installed) { url ->
            assertEquals(UpdateCheck.STATIC, url.toString())
            ReleaseConnection(url, staticFeed(*releases))
        }
        val stable = releaseJson("0.3.0")
        val beta = releaseJson("0.3.0-beta.2")
        val update = check("0.3.0-beta.2", beta, stable) as UpdateCheck.Result.Available
        assertEquals("0.3.0", update.version)
        assertEquals("$CAST_TEST_RELEASES/download/v0.3.0/Castflow-0.3.0.apk", requireNotNull(update.apk).url)
        assertEquals(update, fake("0.3.0-beta.2", stable, beta))
        val preview = releaseJson("0.4.0-beta.1")
        val current = UpdateCheck.Result.Current("0.3.0", false)
        assertEquals(current, check("0.3.0", preview, stable))
        assertEquals(current, fake("0.3.0", stable, preview))
        val next = check("0.3.0", preview, releaseJson("0.3.1")) as UpdateCheck.Result.Available
        assertEquals("0.3.1", next.version)
        assertNotNull(next.apk)
    }

    @Test fun stableUsesStaticStableChannelAndBrokenStaticFallsBack() {
        val current = UpdateCheck.check("0.2.0") { url ->
            assertEquals(UpdateCheck.STATIC, url.toString())
            ReleaseConnection(url, staticFeed(releaseJson("0.2.0"), releaseJson("0.3.0-beta.10")))
        }
        assertEquals(UpdateCheck.Result.Current("0.2.0", false), current)
        val seen = mutableListOf<String>()
        val limited = UpdateCheck.check("0.2.0-beta.4") { url ->
            seen.add(url.host)
            if (url.toString() == UpdateCheck.STATIC) ReleaseConnection(url, "{broken")
            else ReleaseConnection(url, "", status = 403, headers = mapOf("X-RateLimit-Remaining" to "0"))
        }
        assertEquals(listOf("raw.githubusercontent.com", "api.github.com"), seen)
        assertEquals(UpdateCheck.Result.Error(UpdateCheck.Reason.RATE_LIMIT), limited)
    }

    @Test fun betaNumbersAreComparedNumericallyEvenOutsideFirstPage() {
        val requests = mutableListOf<ReleaseConnection>()
        val result = UpdateCheck.checkGitHub("0.2.0-beta.2", includeBeta = true) { url ->
            assertEquals("https", url.protocol)
            assertEquals("api.github.com", url.host)
            assertEquals("/repos/mishakov1c/cast-flow/releases", url.path)
            assertEquals("per_page=30&page=${requests.size + 1}", url.query)
            val connection = if (requests.isEmpty()) {
                ReleaseConnection(url, releaseList(releaseJson("0.2.0-beta.3")),
                    headers = mapOf("Link" to "<https://example.invalid/not-used>; rel=\"next\", <https://example.invalid>; rel=\"last\""))
            } else ReleaseConnection(url, releaseList(releaseJson("0.2.0-beta.10")))
            connection.also { requests.add(it) }
        }
        assertEquals(2, requests.size)
        assertEquals(UpdateCheck.Result.Available("0.2.0-beta.10", "$CAST_TEST_RELEASES/tag/v0.2.0-beta.10",
            UpdateCheck.Apk("0.2.0-beta.10", "v0.2.0-beta.10",
                "$CAST_TEST_RELEASES/download/v0.2.0-beta.10/Castflow-0.2.0-beta.10.apk", 100, "a".repeat(64))), result)
        requests.forEach {
            assertTrue(it.closed)
            assertFalse(it.instanceFollowRedirects)
            assertFalse(it.useCaches)
            assertEquals("GET", it.requestMethod)
            assertEquals("Castflow", it.getRequestProperty("User-Agent"))
            assertNull(it.getRequestProperty("Authorization"))
            assertNotNull(it.getRequestProperty("X-GitHub-Api-Version"))
        }
    }

    @Test fun betaCanMoveToStableWhileStableDoesNotOfferBetas() {
        val stable = releaseJson("0.2.0")
        val newerBeta = releaseJson("0.3.0-beta.1")
        assertEquals("0.2.0", (fake("0.2.0-beta.10", stable) as UpdateCheck.Result.Available).version)
        assertEquals(UpdateCheck.Result.Current("0.2.0", false), fake("0.2.0", newerBeta, stable))
        assertEquals(UpdateCheck.Result.NoRelease, fake("0.2.0", newerBeta))
        assertEquals(UpdateCheck.Result.Current("0.2.0", true), fake("0.2.1", stable))
    }

    @Test fun draftInconsistentAndUnrecognizedTagsDoNotBecomeUpdates() {
        val installed = "0.2.0-beta.2"
        assertEquals(UpdateCheck.Result.Current(installed, false), fake(installed,
            releaseJson(installed), releaseJson("1.0.0", draft = true),
            releaseJson("2.0.0-beta.1", prerelease = false), releaseJson("3.0.0", prerelease = true),
            releaseJson("4.0.0-rc.1"), releaseJson("0.1.1-kotlin-test"), includeBeta = true))
        assertEquals(UpdateCheck.Result.Error(UpdateCheck.Reason.UNSUPPORTED_VERSION),
            UpdateCheck.checkGitHub("0.1.1-kotlin-test") { error("No network for an unsupported installed version") })
    }

    @Test fun onlyTheExactUploadedOfficialApkCanBeOpenedDirectly() {
        val version = "0.2.0-beta.10"
        val correct = "$CAST_TEST_RELEASES/download/v$version/Castflow-$version.apk"
        for (invalid in listOf(
            releaseJson(version, url = "https://example.invalid/Castflow-$version.apk"),
            releaseJson(version, url = "$correct?source=untrusted"),
            releaseJson(version, name = "Castflow-$version-debug.apk"),
            releaseJson(version, name = "Castflow-$version.zip"),
            releaseJson(version).apply { getJSONArray("assets").getJSONObject(0).remove("digest") },
            releaseJson(version).apply { getJSONArray("assets").getJSONObject(0).put("digest", "sha256:123") },
            releaseJson(version, size = 0),
            releaseJson(version, state = "new"),
        )) {
            val result = fake("0.2.0-beta.2", invalid, releaseJson("0.2.0-beta.3"), includeBeta = true)
            assertEquals(UpdateCheck.Result.Available(version, "$CAST_TEST_RELEASES/tag/v$version", null), result)
        }
        val legacy = releaseJson("0.2.0-beta.1", name = "AwesomeCast-0.2.0-beta.1.apk")
        val original = fake("0.1.9", legacy)
        assertEquals(UpdateCheck.Result.NoRelease, original)
        val prior = fake("0.1.9-beta.1", legacy, includeBeta = true) as UpdateCheck.Result.Available
        assertEquals("$CAST_TEST_RELEASES/download/v0.2.0-beta.1/AwesomeCast-0.2.0-beta.1.apk", prior.apk?.url)
    }

    @Test fun offlineTimeoutQuotaAndOtherHttpErrorsAreDistinct() {
        val installed = "0.2.0-beta.2"
        assertEquals(UpdateCheck.Result.Error(UpdateCheck.Reason.NETWORK),
            UpdateCheck.checkGitHub(installed) { throw UnknownHostException("synthetic") })
        assertEquals(UpdateCheck.Result.Error(UpdateCheck.Reason.TIMEOUT),
            UpdateCheck.checkGitHub(installed) { throw SocketTimeoutException("synthetic") })
        for ((code, headers, expected) in listOf(
            Triple(403, mapOf("X-RateLimit-Remaining" to "0"), UpdateCheck.Reason.RATE_LIMIT),
            Triple(403, mapOf("Retry-After" to "60"), UpdateCheck.Reason.RATE_LIMIT),
            Triple(429, emptyMap(), UpdateCheck.Reason.RATE_LIMIT),
            Triple(403, emptyMap(), UpdateCheck.Reason.HTTP),
            Triple(302, mapOf("Location" to "https://example.invalid"), UpdateCheck.Reason.HTTP),
            Triple(500, emptyMap(), UpdateCheck.Reason.HTTP),
        )) {
            lateinit var conn: ReleaseConnection
            val result = UpdateCheck.checkGitHub(installed) { ReleaseConnection(it, "ignored", code, headers).also { c -> conn = c } }
            assertEquals(UpdateCheck.Result.Error(expected), result)
            assertTrue(conn.closed)
        }
    }

    @Test fun rejectsIncompleteAndOversizedListsWithoutClaimingCurrent() {
        val installed = "0.2.0-beta.2"
        val bad = UpdateCheck.Result.Error(UpdateCheck.Reason.RESPONSE)
        for (response in listOf("{}", "[", "[5]", "[] {}", "[]\u0000{}", "[" + " ".repeat(520 * 1024) + "]")) {
            assertEquals(bad, UpdateCheck.checkGitHub(installed) { ReleaseConnection(it, response) })
        }
        assertEquals(bad, UpdateCheck.checkGitHub(installed) { ReleaseConnection(it, "[]", reportedLength = 1_000_000) })
        var pages = 0
        assertEquals(bad, UpdateCheck.checkGitHub(installed) { url ->
            pages++
            ReleaseConnection(url, releaseList(releaseJson(installed)), headers =
                mapOf("Link" to "<https://api.github.com/example>; rel=\"next\""))
        })
        assertEquals(4, pages)
    }
}
