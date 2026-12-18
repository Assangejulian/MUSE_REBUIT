package com.muse.app.update

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.muse.app.BuildConfig
import com.muse.llm.MuseJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class RemoteRelease(
    val tag: String,
    val version: String,
    val notes: String,
    val htmlUrl: String,
    val apkName: String,
    val apkUrl: String,
    val apkSize: Long,
    val sha256: String?,
    val alternateUrl: String? = null,
)

sealed class UpdateState {
    data object Idle : UpdateState()
    data object Checking : UpdateState()
    data class UpToDate(val current: String, val detail: String? = null) : UpdateState()
    data class Available(val release: RemoteRelease) : UpdateState()
    data class Downloading(val release: RemoteRelease, val received: Long, val total: Long) : UpdateState()
    data class Ready(val release: RemoteRelease, val file: File) : UpdateState()
    data class Failed(val message: String) : UpdateState()
}

class UpdateManager(
    context: Context,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build(),
) {
    private val app = context.applicationContext
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    val currentVersion: String = BuildConfig.VERSION_NAME
    val repoLabel = "Gitee · GitHub"
    private val gate = Mutex()
    private val lookup = http.newBuilder().callTimeout(7, TimeUnit.SECONDS).followSslRedirects(false).build()
    private val transfer = http.newBuilder()
        .callTimeout(5, TimeUnit.MINUTES)
        .readTimeout(40, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()

    private fun fetch(source: ReleaseSource): RemoteRelease? {
        val request = Request.Builder()
            .url(source.latest)
            .header("User-Agent", "Muse/$currentVersion")
            .header("Accept", "application/json")
            .build()
        return lookup.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            source.parse(response.body?.string().orEmpty())
        }
    }

    suspend fun check() = withContext(Dispatchers.IO) {
        if (!gate.tryLock()) return@withContext
        try {
            _state.value = UpdateState.Checking
            val releases = ReleaseSource.entries.map { source ->
                async {
                    try {
                        fetch(source)
                    } catch (_: IOException) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
            val release = newestRelease(releases)
            _state.value = when {
                releases.isEmpty() -> UpdateState.Failed("暂时无法从 Gitee 或 GitHub 获取更新，请稍后再试。")
                release == null -> UpdateState.Failed("两个来源的安装包校验值不一致，已暂停更新。")
                isNewerVersion(release.version, currentVersion) -> UpdateState.Available(release)
                else -> UpdateState.UpToDate(currentVersion, "已是最新版本（$currentVersion）。")
            }
        } finally {
            gate.unlock()
        }
    }

    suspend fun download() = withContext(Dispatchers.IO) {
        if (!gate.tryLock()) return@withContext
        try {
            val release = (_state.value as? UpdateState.Available)?.release ?: return@withContext
            val dir = File(app.cacheDir, "updates").apply { mkdirs() }
            _state.value = UpdateState.Downloading(release, 0, release.apkSize)
            val apk = downloadVerified(release, transfer, dir) { source, received, total ->
                _state.value = UpdateState.Downloading(source, received, total)
            }
            _state.value = UpdateState.Ready(release, apk)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: IOException) {
            _state.value = UpdateState.Failed(failure.message ?: "无法下载安装包，请重新检查更新。")
        } finally {
            gate.unlock()
        }
    }

    fun install(context: Context): String? {
        val ready = _state.value as? UpdateState.Ready ?: return "还没有下载完成的 APK。"
        if (!app.packageManager.canRequestPackageInstalls()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${app.packageName}"),
            )
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            return "请允许 Muse 安装未知应用，然后再点安装。"
        }
        val uri = FileProvider.getUriForFile(
            app,
            "${app.packageName}.fileprovider",
            ready.file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context !is Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        return null
    }
}

fun parseLatestRelease(raw: String): RemoteRelease? = runCatching { parseRelease(raw) }.getOrNull()

private fun parseRelease(raw: String): RemoteRelease? {
    val root = runCatching { MuseJson.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        ?: return null
    if (listOf("draft", "prerelease").any { root[it]?.jsonPrimitive?.contentOrNull == "true" }) return null
    val tag = root["tag_name"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (!Regex("v?[0-9]{1,6}([.][0-9]{1,6}){2}").matches(tag)) return null
    val assets = root["assets"] as? JsonArray ?: JsonArray(emptyList())
    val apk = pickApkAsset(assets) ?: return null
    val notes = root["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
    val digest = apk["digest"]?.jsonPrimitive?.contentOrNull
        ?.removePrefix("sha256:")
        ?.removePrefix("SHA256:")
        ?.trim()
        ?.ifBlank { null }
        ?: Regex("(?im)^sha-?256[：: ]+([a-f0-9]{64})[ ]*$").find(notes)?.groupValues?.get(1)
    return RemoteRelease(
        tag = tag,
        version = normalizeVersion(tag),
        notes = notes.substringBefore("SHA-256").trim(),
        htmlUrl = root["html_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        apkName = apk["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        apkUrl = apk["browser_download_url"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        apkSize = apk["size"]?.jsonPrimitive?.longOrNull ?: 0L,
        sha256 = digest,
    )
}

internal fun pickApkAsset(assets: JsonArray): JsonObject? {
    val apks = assets.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
        .filter { it["name"]?.jsonPrimitive?.contentOrNull?.endsWith(".apk", true) == true }
    return apks.firstOrNull { it["name"]?.jsonPrimitive?.contentOrNull?.contains("release", true) == true }
        ?: apks.firstOrNull()
}

internal enum class ReleaseSource(val latest: String, private val prefix: String) {
    GITEE("https://gitee.com/api/v5/repos/${BuildConfig.GITEE_REPO}/releases/latest",
        "https://gitee.com/${BuildConfig.GITEE_REPO}"),
    GITHUB("https://api.github.com/repos/${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}/releases/latest",
        "https://github.com/${BuildConfig.GITHUB_OWNER}/${BuildConfig.GITHUB_REPO}");

    fun url(release: RemoteRelease) = "$prefix/releases/download/${release.tag}/${release.apkName}"

    fun parse(raw: String): RemoteRelease? {
        val release = parseLatestRelease(raw) ?: return null
        if (release.apkName !in listOf("Muse-${release.version}-debug.apk", "Muse-${release.version}-release.apk")) return null
        if (release.apkUrl != url(release) || !Regex("[a-fA-F0-9]{64}").matches(release.sha256.orEmpty())) return null
        return release
    }
}

// Entries arrive in source priority order. Never fall back to an older APK.
internal fun newestRelease(releases: List<RemoteRelease>): RemoteRelease? {
    val best = releases.reduceOrNull { a, b -> if (isNewerVersion(b.version, a.version)) b else a } ?: return null
    val matching = releases.filter { it.version == best.version }
    if (matching.any { !it.sha256.equals(best.sha256, ignoreCase = true) }) return null
    val alternate = if (releases.size == 1) {
        ReleaseSource.entries.map { it.url(best) }.firstOrNull { it != best.apkUrl }
    } else matching.firstOrNull { it.apkUrl != best.apkUrl }?.apkUrl
    return best.copy(apkSize = matching.maxOf { it.apkSize }, alternateUrl = alternate)
}

internal fun downloadVerified(
    release: RemoteRelease,
    http: OkHttpClient,
    dir: File,
    progress: (RemoteRelease, Long, Long) -> Unit,
): File {
    val target = File(dir, release.apkName)
    val partial = File.createTempFile("Muse-", ".part", dir)
    try {
        var failure: IOException? = null
        for (url in listOfNotNull(release.apkUrl, release.alternateUrl).distinct()) {
            val source = release.copy(apkUrl = url)
            progress(source, 0, release.apkSize)
            val request = Request.Builder().url(url)
                .header("User-Agent", "Muse/${BuildConfig.VERSION_NAME}")
                .header("Accept", "application/octet-stream")
                .build()
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("下载失败（HTTP ${response.code}）。")
                    val body = response.body ?: throw IOException("下载为空。")
                    val total = body.contentLength().takeIf { it > 0 } ?: release.apkSize
                    var received = 0L
                    partial.outputStream().buffered().use { out ->
                        val input = body.byteStream()
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            received += n
                            if (received > 256L * 1024 * 1024) throw IOException("安装包过大。")
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            progress(source, received, total)
                        }
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (!hash.equals(release.sha256, ignoreCase = true)) throw IOException("安装包 SHA-256 校验失败。")
                if (!partial.renameTo(target)) throw IOException("无法保存安装包。")
                return target
            } catch (e: IOException) {
                failure = e
            }
        }
        throw failure ?: IOException("没有可用的下载地址。")
    } finally {
        partial.delete()
    }
}
