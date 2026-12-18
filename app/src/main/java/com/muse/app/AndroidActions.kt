package com.muse.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.Settings
import android.util.Base64
import com.muse.agent.ScheduleChange
import com.muse.agent.ScheduleSpec
import com.muse.agent.ScreenImage
import com.muse.agent.ActionPort
import com.muse.agent.UrlBlocked
import com.muse.agent.UrlGuard
import com.muse.agent.compactUiDump
import com.muse.agent.formatOcrHits
import com.muse.agent.formatScheduleInstant
import com.muse.agent.formatSnapshot
import com.muse.agent.parseDumpBounds
import com.muse.agent.parseScheduleWhen
import com.muse.agent.scheduleRepeatLabel
import com.muse.memory.ScheduleEntity
import com.muse.memory.ScheduleStrategy
import com.muse.memory.ScheduleRepository
import com.muse.memory.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.min

class AndroidActions(
    context: Context,
    private val shizuku: ShizukuGateway,
    private val overlay: CotOverlay? = null,
    private val settings: SettingsStore? = null,
    private val schedules: ScheduleRepository? = null,
    private val alarms: ScheduleAlarms? = null,
) : ActionPort {
    private val app = context.applicationContext

    override suspend fun openUrl(url: String): String {
        val uri = try {
            UrlGuard.validate(url)
        } catch (e: UrlBlocked) {
            return "错误：${e.message}"
        }
        return launch(
            Intent(Intent.ACTION_VIEW, Uri.parse(uri.toString())),
            "已在浏览器打开 $uri",
        )
    }

    override suspend fun shareText(text: String): String {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        return launch(Intent.createChooser(send, "分享"), "已打开系统分享。")
    }

    override suspend fun openApp(name: String, inspect: Boolean): String {
        val needle = name.trim()
        if (needle.isEmpty()) return "错误：name 不能为空。"
        suspend fun open(intent: Intent, label: String): String {
            val result = launch(intent, if (inspect) "已打开 $label。" else "已请求打开$label。")
            return if (inspect) withFreshTree(result, 700) else result
        }
        if (needle in setOf("设置", "手机设置", "系统设置", "com.android.settings")) {
            return open(Intent(Settings.ACTION_SETTINGS), "系统设置")
        }
        val pm = app.packageManager
        if (needle.contains('.')) {
            pm.getLaunchIntentForPackage(needle)?.let {
                return open(it, needle)
            }
        }
        val matches = launcherMatches(pm, needle)
        if (!inspect) {
            // A partial package or label match is insufficient for a single-target request.
            val exact = matches.singleOrNull { (label, pkg) ->
                label.equals(needle, true) || pkg.equals(needle, true)
            } ?: return "错误：无法唯一匹配「$needle」，请提供完整应用名。"
            val intent = pm.getLaunchIntentForPackage(exact.second) ?: return "错误：无法启动 $needle。"
            return open(intent, exact.first)
        }
        if (matches.isEmpty()) {
            return "没有找到叫「$needle」的已安装 App。"
        }
        if (matches.size > 1 && matches.none { it.first.equals(needle, true) || it.second.equals(needle, true) }) {
            val list = matches.take(8).joinToString("\n") { "- ${it.first} (${it.second})" }
            return "匹配到多个 App，请用更精确的名字：\n$list"
        }
        val chosen = matches.firstOrNull {
            it.first.equals(needle, true) || it.second.equals(needle, true)
        } ?: matches.first()
        val intent = pm.getLaunchIntentForPackage(chosen.second)
            ?: return "错误：无法启动 ${chosen.first}。"
        return open(intent, chosen.first)
    }

    @Suppress("DEPRECATION")
    private fun launcherMatches(pm: PackageManager, needle: String): List<Pair<String, String>> {
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val fromLauncher = pm.queryIntentActivities(launch, PackageManager.MATCH_ALL).map { info ->
            info.loadLabel(pm).toString() to info.activityInfo.packageName
        }
        val fromInstalled = runCatching {
            pm.getInstalledApplications(0).mapNotNull { info ->
                val pkg = info.packageName
                val label = pm.getApplicationLabel(info).toString()
                if (pm.getLaunchIntentForPackage(pkg) == null) null else label to pkg
            }
        }.getOrDefault(emptyList())
        return (fromLauncher + fromInstalled)
            .distinctBy { it.second }
            .filter { (label, pkg) ->
                label.contains(needle, ignoreCase = true) || pkg.contains(needle, ignoreCase = true)
            }
    }

    override suspend fun shizukuStatus(): String = shizuku.statusLine()

    override suspend fun shell(command: String): String = shizuku.exec(command)

    override suspend fun uiDump(): String {
        val raw = shizuku.exec(MuseShellService.dumpCommand())
        if (raw.startsWith("错误：")) return raw
        val xmlStart = raw.indexOf("<hierarchy")
        val xml = if (xmlStart >= 0) raw.substring(xmlStart) else raw
        return compactUiDump(xml)
    }

    private suspend fun <T> withoutOverlay(delayMs: Long = 48L, action: suspend () -> T): T =
        if (overlay == null) action() else overlay.whileHidden(delayMs, action)

    override suspend fun tap(x: Int, y: Int): String =
        withoutOverlay { performTap(x, y) }

    private suspend fun performTap(x: Int, y: Int): String {
        a11y()?.let { return it.tap(x, y) }
        val raw = shizuku.exec("input tap $x $y")
        return withFreshTree(if (raw.startsWith("错误：")) raw else "已 tap ($x,$y)\n$raw")
    }

    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): String =
        withoutOverlay { performSwipe(x1, y1, x2, y2) }

    private suspend fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int): String {
        a11y()?.let { return it.swipe(x1, y1, x2, y2) }
        val raw = shizuku.exec("input swipe $x1 $y1 $x2 $y2 300")
        return withFreshTree(if (raw.startsWith("错误：")) raw else "已 swipe ($x1,$y1)->($x2,$y2)\n$raw")
    }

    override suspend fun type(text: String): String {
        if (text.isBlank()) return "错误：text 为空。"
        a11y()?.let {
            val viaTree = it.typeIntoFocused(text)
            if (!viaTree.startsWith("错误")) return viaTree
        }
        val ascii = text.all { it.code < 128 }
        val status = if (ascii) {
            val escaped = text.replace(" ", "%s").replace("'", "'\\''")
            shizuku.exec("input text '$escaped'")
        } else {
            val clip = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clip.setPrimaryClip(ClipData.newPlainText("muse", text))
            delay(200)
            shizuku.exec("input keyevent 279").let {
                if (it.startsWith("错误：")) it else "已粘贴中文/非 ASCII 文本。"
            }
        }
        return withFreshTree(status)
    }

    override suspend fun key(name: String): String {
        val key = name.trim().uppercase()
        a11y()?.let {
            when (key) {
                "BACK" -> return it.goBack()
                "HOME" -> return it.goHome()
            }
        }
        val code = when (key) {
            "BACK" -> 4
            "HOME" -> 3
            "ENTER", "RETURN" -> 66
            "RECENTS", "APP_SWITCH" -> 187
            "DELETE", "DEL" -> 67
            "PASTE" -> 279
            else -> name.toIntOrNull()
        } ?: return "错误：未知按键 $name。可用 BACK / HOME / ENTER / RECENTS / DELETE / PASTE。"
        return withFreshTree(shizuku.exec("input keyevent $code"))
    }

    override suspend fun uiStatus(): String = buildString {
        val live = MuseAccessibilityService.instance != null
        val enabled = MuseAccessibilityService.enabled(app)
        append("accessibility_enabled=").append(enabled)
        append('\n')
        append("accessibility_live=").append(live)
        append('\n')
        if (enabled && !live) append("hint=无障碍已开但服务未连上，请在系统设置里开关一次 Muse。\n")
        append(shizuku.statusLine())
    }

    override suspend fun uiSnapshot(): String {
        a11y()?.let { return it.snapshotText() }
        val dump = uiDump()
        return if (dump.startsWith("错误")) {
            "错误：无障碍未开启，Shizuku dump 也失败。$dump"
        } else {
            "source=shizuku\n$dump"
        }
    }

    override suspend fun findNodes(query: String): String {
        a11y()?.let { return it.find(query) }
        val dump = uiDump()
        val hits = dump.lines().filter { it.contains(query, ignoreCase = true) }
        return if (hits.isEmpty()) "没有匹配「$query」。" else hits.joinToString("\n")
    }

    override suspend fun clickNode(id: String): String =
        withoutOverlay { performClickNode(id) }

    private suspend fun performClickNode(id: String): String {
        a11y()?.let { return it.clickId(id) }
        return "错误：click_node 需要无障碍。设置里打开 Accessibility，或改用 click_text / tap。"
    }

    override suspend fun clickText(text: String): String =
        withoutOverlay { performClickText(text) }

    private suspend fun performClickText(text: String): String {
        a11y()?.let { return it.clickText(text) }
        val dump = uiDump()
        if (dump.startsWith("错误")) return dump
        val line = dump.lines().firstOrNull { it.contains(text, ignoreCase = true) }
            ?: return "错误：dump 里没有「$text」。"
        val point = parseDumpBounds(line) ?: return "错误：无法解析 bounds：$line"
        return performTap(point.first, point.second)
    }

    override suspend fun scroll(direction: String): String =
        withoutOverlay { performScroll(direction) }

    private suspend fun performScroll(direction: String): String {
        a11y()?.let { return it.scroll(direction) }
        return "错误：scroll 需要无障碍或改用 swipe。"
    }

    override suspend fun waitMs(ms: Int): String {
        delay(ms.toLong())
        return withFreshTree("已等待 ${ms}ms", 0)
    }

    override fun deviceHealth(): String {
        val state = (app as? MuseApplication)?.graph?.automation?.state?.value ?: GuardState()
        return AutomationHealth.read(app).report(state, shizuku.isReady())
    }

    override suspend fun waitFor(text: String, pkg: String, minNodes: Int, ms: Int): String {
        val deadline = System.currentTimeMillis() + ms.toLong()
        var last = ""
        val needText = text.isNotBlank()
        val needPkg = pkg.isNotBlank()
        val needNodes = minNodes > 0
        if (!needText && !needPkg && !needNodes) {
            delay(ms.toLong().coerceAtMost(4000))
            return withFreshTree("已等待 ${ms}ms", 0)
        }
        while (true) {
            val snap = a11y()?.snapshot()
            if (snap != null) {
                last = formatSnapshot(snap)
                val hay = buildString {
                    append(snap.pkg).append(' ').append(snap.title).append(' ')
                    snap.nodes.forEach { append(it.text).append(' ').append(it.desc).append(' ') }
                }
                val ok = (!needText || hay.contains(text, ignoreCase = true)) &&
                    (!needPkg || snap.pkg.contains(pkg, ignoreCase = true)) &&
                    (!needNodes || snap.nodes.size >= minNodes)
                if (ok) return "已等到。\n---\n$last"
            } else {
                last = uiSnapshot()
                val ok = (!needText || last.contains(text, ignoreCase = true)) &&
                    (!needPkg || last.contains(pkg, ignoreCase = true))
                if (ok && !needNodes) return "已等到。\n---\n$last"
            }
            if (System.currentTimeMillis() >= deadline) {
                return "超时未等到 text=$text pkg=$pkg min_nodes=$minNodes。\n---\n$last"
            }
            delay(300)
        }
    }

    override suspend fun seeScreen(): ScreenImage {
        return try {
            val shot = captureScreen() ?: return ScreenImage(
                "",
                "错误：截屏失败。打开无障碍（Android 11+）或连接 Shizuku。",
            )
            val jpeg = compressJpeg(shot.first)
            shot.first.recycle()
            if (jpeg.isEmpty()) return ScreenImage("", "错误：截屏编码失败。")
            val b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP)
            ScreenImage(
                b64,
                "已附上当前屏幕截图（source=${shot.second}）。看画面用这张图；要点控件再 ui_snapshot。",
            )
        } catch (t: Throwable) {
            ScreenImage("", "错误：截屏失败：${t.message ?: t::class.java.simpleName}")
        }
    }

    override suspend fun ocrScreen(): String {
        return try {
            val shot = captureScreen() ?: return "错误：截屏失败。打开无障碍（Android 11+）或连接 Shizuku。"
            val hits = ScreenOcr.read(shot.first)
            shot.first.recycle()
            formatOcrHits(hits, shot.second)
        } catch (t: Throwable) {
            "错误：OCR 失败：${t.message ?: t::class.java.simpleName}"
        }
    }

    override suspend fun floatWindow(state: String): String {
        val ov = overlay ?: return "错误：悬浮窗不可用。"
        if (!ov.canDraw()) return "错误：没有悬浮窗权限。去设置开启悬浮窗后再开。"
        val theme = settings?.current()?.theme ?: "claude"
        return when (state.trim().lowercase()) {
            "on", "true", "1", "show", "panel" -> {
                if (withContext(Dispatchers.Main.immediate) { ov.show(theme) }) "悬浮窗已展开。"
                else "错误：无法显示悬浮窗。"
            }
            "ball", "bubble", "min" -> {
                if (withContext(Dispatchers.Main.immediate) { ov.collapse(theme) }) "已收成小球。"
                else "错误：无法显示悬浮球。"
            }
            "off", "false", "0", "hide" -> {
                withContext(Dispatchers.Main.immediate) { ov.hide() }
                "小球已关闭。用户可在 Muse 里再打开，或你再 float_window on/ball。"
            }
            else -> "错误：state 用 on、ball 或 off。"
        }
    }

    suspend fun saveSchedule(
        id: String?, title: String, prompt: String, mode: String, time: String, repeat: String,
        options: ScheduleOptions = ScheduleOptions(defaultStrategy(mode)),
    ): String = scheduleWrite(id, ScheduleChange(
        title, prompt, mode, time, repeat, options.strategy.name,
        wakeScreen = options.wakeScreen && mode == "task" && options.strategy == ScheduleStrategy.NOW,
        keepScreenOn = options.keepScreenOn, restoreScreen = options.restoreScreen,
        notifyOnFinish = options.notifyOnFinish, retryOnFailure = options.retryOnFailure,
        waitMinutes = options.waitMinutes, enabled = options.enabled, catchUpMinutes = options.catchUpMinutes,
    ))

    override suspend fun scheduleWrite(id: String?, change: ScheduleChange): String {
        val store = schedules ?: return "错误：定时存储不可用。"
        val clock = alarms ?: return "错误：闹钟不可用。"
        val previous = if (id == null) null else store.get(id) ?: return "错误：任务已被删除。"
        val body = (change.prompt ?: previous?.prompt).orEmpty().trim()
        if (body.isEmpty()) return "错误：请填写任务内容。"
        val name = (change.title ?: previous?.title).orEmpty().trim().ifBlank { body.lineSequence().first().take(24) }
        val mode = change.mode?.lowercase() ?: previous?.mode ?: return "错误：请选择任务模式。"
        if (mode != "task" && mode != "chat") return "错误：不支持的任务模式。"
        val strategy = when (change.strategy?.lowercase()) {
            null -> when {
                change.wakeScreen == true -> ScheduleStrategy.NOW
                previous?.mode == mode -> previous.strategy
                else -> defaultStrategy(mode)
            }
            "remind" -> ScheduleStrategy.REMIND
            "unlock" -> ScheduleStrategy.UNLOCK
            "now" -> ScheduleStrategy.NOW
            else -> return "错误：不支持的执行策略。"
        }
        val reminder = strategy == ScheduleStrategy.REMIND
        val canWake = mode == "task" && strategy == ScheduleStrategy.NOW
        if (!canWake && change.wakeScreen == true) return "错误：自动亮屏需要操作手机和到点立即执行。"
        val wake = canWake && (change.wakeScreen ?: previous?.wakeScreen ?: false)
        val wait = change.waitMinutes ?: previous?.waitMinutes ?: 90
        if (wait !in listOf(15, 30, 90)) return "错误：等待时长仅支持 15、30 或 90 分钟。"
        val catchUp = change.catchUpMinutes ?: previous?.catchUpMinutes ?: -1
        if (catchUp !in listOf(-1, 0, 15, 30, 90)) return "错误：补跑设置无效。"
        val enabled = change.enabled ?: previous?.enabled ?: true
        val repeat = change.repeat ?: previous?.repeat ?: "once"
        val resuming = enabled && previous?.enabled == false
        val retime = previous == null || change.time != null || repeat != previous.repeat ||
            (resuming && repeat != "once")
        val spec = try {
            if (!retime) {
                // Preserve the exact date, seconds and pending unlock window on unrelated edits.
                ScheduleSpec(previous.nextAt, previous.hour, previous.minute, previous.repeat)
            } else {
                val time = change.time ?: previous?.let { LocalTime.of(it.hour, it.minute).toString() }.orEmpty()
                val whenText = if (previous?.repeat == "once" && repeat == "once" &&
                    previous.nextAt > System.currentTimeMillis() && Regex("""\d{1,2}[:：]\d{2}""").matches(time.trim())) {
                    val day = Instant.ofEpochMilli(previous.nextAt).atZone(ZoneId.systemDefault()).toLocalDate()
                    "$day ${time.trim()}"
                } else time
                parseScheduleWhen(whenText, repeat)
            }
        } catch (e: IllegalArgumentException) {
            return "错误：${e.message}"
        }
        if (resuming && spec.nextAt <= System.currentTimeMillis()) return "错误：该任务已过期，请先设置新的时间。"
        val waiting = enabled && !retime && previous?.waitingForUnlock == true &&
            previous.strategy == strategy && previous.mode == mode && previous.wakeScreen == wake
        val job = ScheduleEntity(
            id = id ?: newScheduleId(),
            title = name,
            prompt = body,
            mode = if (reminder) "chat" else mode,
            strategy = strategy,
            notifyOnFinish = reminder || (change.notifyOnFinish ?: previous?.notifyOnFinish ?: true),
            retryOnFailure = !reminder && (change.retryOnFailure ?: previous?.retryOnFailure ?: false),
            wakeScreen = wake,
            keepScreenOn = change.keepScreenOn ?: previous?.keepScreenOn ?: true,
            restoreScreen = change.restoreScreen ?: previous?.restoreScreen ?: true,
            waitMinutes = wait,
            catchUpMinutes = catchUp,
            repeat = spec.repeat,
            hour = spec.hour,
            minute = spec.minute,
            nextAt = spec.nextAt,
            enabled = enabled,
            waitingForUnlock = waiting,
            lastRunAt = previous?.lastRunAt ?: 0L,
            lastStatus = previous?.takeUnless { it.waitingForUnlock && !waiting }?.lastStatus.orEmpty(),
            lastSessionId = previous?.lastSessionId.orEmpty(),
            createdAt = previous?.createdAt ?: System.currentTimeMillis(),
        )
        if (previous == null) store.upsert(job)
        else if (!store.replaceIfCurrent(previous, job)) return "错误：任务已变更，请重试。"
        clock.set(job)
        val warnings = AutomationHealth.read(app).warnings(job)
        val advice = if (warnings.isEmpty()) "" else warnings.joinToString("；", prefix = " 自动检查：", postfix = "。")
        return "已写入定时 ${job.id}「$name」${scheduleRepeatLabel(spec.repeat)} ${formatScheduleInstant(spec.nextAt)} · ${job.executionLabel}。$advice\n${job.settingsJson()}"
    }

    private fun ScheduleEntity.settingsJson() = buildJsonObject {
        put("id", id)
        put("enabled", enabled)
        put("repeat", repeat)
        put("when", LocalTime.of(hour, minute).toString())
        put("next_at", Instant.ofEpochMilli(nextAt).atZone(ZoneId.systemDefault()).toString())
        put("mode", mode)
        put("strategy", strategy.name.lowercase())
        put("wake_screen", wakeScreen)
        put("keep_screen_on", keepScreenOn)
        put("restore_screen", restoreScreen)
        put("wait_minutes", waitMinutes)
        put("catch_up_minutes", catchUpMinutes)
        put("notify_on_finish", notifyOnFinish)
        put("retry_on_failure", retryOnFailure)
        put("waiting_for_unlock", waitingForUnlock)
        put("last_status", lastStatus)
        put("title", title)
        put("prompt", prompt)
    }

    override suspend fun scheduleList(): String {
        val store = schedules ?: return "错误：定时存储不可用。"
        val jobs = store.list()
        if (jobs.isEmpty()) return "定时清单是空的。"
        return jobs.joinToString("\n") { it.settingsJson().toString() }
    }

    override suspend fun scheduleCancel(id: String): String {
        val store = schedules ?: return "错误：定时存储不可用。"
        val clock = alarms
        val job = store.get(id.trim()) ?: return "错误：没有这条定时（$id）。"
        store.delete(job.id)
        clock?.cancel(job.id)
        return "已取消 ${job.id}「${job.title}」。"
    }

    private fun compressJpeg(src: Bitmap, maxSide: Int = 1280, quality: Int = 72): ByteArray {
        val scaled = if (src.width > maxSide || src.height > maxSide) {
            val ratio = min(maxSide.toFloat() / src.width, maxSide.toFloat() / src.height)
            Bitmap.createScaledBitmap(
                src,
                (src.width * ratio).toInt().coerceAtLeast(1),
                (src.height * ratio).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            src
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== src) scaled.recycle()
        return out.toByteArray()
    }

    private data class Shot(val first: Bitmap, val second: String)

    private suspend fun captureScreen(): Shot? =
        withoutOverlay(80) { performCaptureScreen() }

    private suspend fun performCaptureScreen(): Shot? {
        a11y()?.captureBitmap()?.let { return Shot(it, "a11y") }
        if (shizuku.isReady()) {
            val bytes = shizuku.screenshot()
            if (bytes != null && bytes.size > 64) {
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (bmp != null) return Shot(bmp, "shizuku")
            }
        }
        return null
    }

    private suspend fun withFreshTree(status: String, settleMs: Long = 180): String {
        if (status.startsWith("错误：")) return status
        if (settleMs > 0) delay(settleMs)
        val tree = runCatching { uiSnapshot() }.getOrDefault("(snapshot failed)")
        return "$status\n---\n$tree"
    }

    private fun a11y(): MuseAccessibilityService? = MuseAccessibilityService.instance

    private fun launch(intent: Intent, ok: String): String {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            app.startActivity(intent)
            ok
        } catch (t: Throwable) {
            "错误：${t.message ?: "无法启动"}"
        }
    }
}
