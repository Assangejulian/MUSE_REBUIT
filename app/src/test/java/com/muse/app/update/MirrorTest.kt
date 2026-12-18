package com.muse.app.update

import java.io.IOException
import java.security.MessageDigest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MirrorTest {
    @get:Rule val folder = TemporaryFolder()
    private val bytes = "package".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun json(gitee: Boolean, version: String = "0.7.2"): String {
        val home = if (gitee) "https://gitee.com/moderlick/muse-updates"
            else "https://github.com/Assangejulian/MUSE_REBUIT"
        val name = "Muse-$version-debug.apk"
        val extra = if (gitee) "" else ""","digest":"sha256:$sha","size":7"""
        val body = if (gitee) """notes\n\nSHA-256: $sha""" else "notes"
        return """{"tag_name":"v$version","body":"$body","prerelease":false,
            "assets":[{"name":"code.zip"},{"name":"$name",
            "browser_download_url":"$home/releases/download/v$version/$name"$extra}]}"""
    }

    @Test fun acceptsRealMirrorLayoutAndRequiresTrustedContent() {
        val raw = json(true)
        val mirror = ReleaseSource.GITEE.parse(raw)!!
        assertEquals(sha, mirror.sha256)
        assertEquals("notes", mirror.notes)
        assertNull(ReleaseSource.GITEE.parse(raw.replace(sha, "")))
        assertNull(ReleaseSource.GITEE.parse(raw.replace("gitee.com", "example.org")))
        assertNull(ReleaseSource.GITEE.parse(raw.replace("false", "true")))
        assertNull(ReleaseSource.GITEE.parse(raw.replace("Muse-", "../Muse-")))
        assertNull(ReleaseSource.GITEE.parse("not JSON"))
        assertNull(ReleaseSource.GITHUB.parse(raw))
    }

    @Test fun staleAndConflictingSourcesCannotReplaceNewerBuilds() {
        val mirror = ReleaseSource.GITEE.parse(json(true))!!
        val github = ReleaseSource.GITHUB.parse(json(false))!!
        val old = ReleaseSource.GITEE.parse(json(true, "0.7.1"))!!
        assertEquals(github, newestRelease(listOf(old, github)))
        assertEquals(mirror.apkUrl, newestRelease(listOf(mirror, github))!!.apkUrl)
        assertEquals(github.apkUrl, newestRelease(listOf(mirror))!!.alternateUrl)
        assertEquals(7L, newestRelease(listOf(mirror, github))!!.apkSize)
        assertNull(newestRelease(listOf(mirror, github.copy(sha256 = "a".repeat(64)))))
        assertNull(newestRelease(emptyList()))
    }

    private fun fakeClient(failBoth: Boolean) = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val data = if (failBoth || request.url.host == "gitee.com") "bad".toByteArray() else bytes
        Response.Builder().request(request).code(200).message("OK").protocol(Protocol.HTTP_1_1)
            .body(data.toResponseBody("application/octet-stream".toMediaType())).build()
    }.build()

    @Test fun corruptedMirrorFallsBackAndUnverifiedBytesNeverReachInstaller() {
        val release = newestRelease(listOf(ReleaseSource.GITEE.parse(json(true))!!))!!
        val dir = folder.newFolder()
        assertThrows(IOException::class.java) { downloadVerified(release, fakeClient(true), dir) { _, _, _ -> } }
        assertTrue(dir.listFiles()!!.isEmpty())
        val sources = mutableListOf<String>()
        val file = downloadVerified(release, fakeClient(false), dir) { source, n, _ ->
            if (n == 0L) sources += source.apkUrl
        }
        assertEquals(listOf(release.apkUrl, release.alternateUrl), sources)
        assertTrue(file.readBytes().contentEquals(bytes))
        assertEquals(1, dir.listFiles()!!.size)
    }
}
