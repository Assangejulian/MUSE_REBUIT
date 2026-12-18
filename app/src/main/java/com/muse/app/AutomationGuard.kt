package com.muse.app

import android.content.Context
import android.content.Intent
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val PROBE_PREFIX = "probe-"
internal const val LATE_MS = 120_000L

@Serializable
internal data class RunEvent(val at: Long, val text: String, val id: String = "", val due: Long = 0)

@Serializable
internal data class Probe(
    val id: String = "",
    val due: Long = 0L,
    val stage: String = "",
    val result: String = "",
    val background: Boolean = false,
) {
    val pending get() = stage.isNotEmpty()
}

internal data class GuardState(
    val probe: Probe = Probe(),
    val residentEnabled: Boolean = false,
    val residentRunning: Boolean = false,
    val catchUpMinutes: Int = 90,
    val events: List<RunEvent> = emptyList(),
)

// The saved diagnostic history contains only local status labels, ids and times.
// Resolve task titles from the live database. Never persist prompts, network errors or credentials here.
internal class AutomationGuard(private val app: Context, private val alarms: ScheduleAlarms) {
    private val prefs = app.getSharedPreferences("automation", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(GuardState(
        probe = runCatching { Json.decodeFromString<Probe>(prefs.getString("probe", null).orEmpty()) }.getOrDefault(Probe()),
        residentEnabled = prefs.getBoolean("resident", false),
        catchUpMinutes = prefs.getInt("catchUp", 90),
        events = runCatching { Json.decodeFromString<List<RunEvent>>(prefs.getString("events", null).orEmpty()) }
            .getOrDefault(emptyList()),
    ))
    val state = current.asStateFlow()
    @Volatile var visible = false

    @Synchronized fun record(text: String, id: String = "", due: Long = 0L) {
        val event = RunEvent(System.currentTimeMillis(), text, id.takeUnless { it.startsWith(PROBE_PREFIX) }.orEmpty(), due)
        val events = listOf(event) + current.value.events.take(99)
        prefs.edit().putString("events", Json.encodeToString(events)).apply()
        current.value = current.value.copy(events = events)
    }

    @Synchronized fun clearHistory() {
        prefs.edit().remove("events").apply()
        current.value = current.value.copy(events = emptyList())
    }

    @Synchronized fun setCatchUp(minutes: Int) {
        require(minutes in listOf(0, 15, 30, 90))
        prefs.edit().putInt("catchUp", minutes).apply()
        current.value = current.value.copy(catchUpMinutes = minutes)
    }

    @Synchronized fun setResident(enabled: Boolean) {
        prefs.edit().putBoolean("resident", enabled).apply()
        current.value = current.value.copy(residentEnabled = enabled)
        if (enabled) restoreResident() else {
            app.stopService(Intent(app, AutomationService::class.java))
            residentRunning(false)
        }
    }

    @Synchronized fun restoreResident() {
        if (!current.value.residentEnabled || current.value.residentRunning) return
        try {
            app.startForegroundService(Intent(app, AutomationService::class.java))
        } catch (_: RuntimeException) {
            record("系统未允许启动常驻服务")
        }
    }

    @Synchronized fun residentRunning(value: Boolean) {
        if (current.value.residentRunning == value) return
        current.value = current.value.copy(residentRunning = value)
        record(if (value) "常驻监测已启动" else "常驻监测已停止")
    }

    private fun saveProbe(probe: Probe) {
        prefs.edit().putString("probe", Json.encodeToString(probe)).apply()
        current.value = current.value.copy(probe = probe)
    }

    @Synchronized fun startProbe() {
        if (current.value.probe.pending) return
        val probe = Probe(PROBE_PREFIX + UUID.randomUUID(), System.currentTimeMillis() + 60_000, "armed")
        saveProbe(probe)
        try {
            alarms.setProbe(probe.id, probe.due)
            record("已预约后台自检", due = probe.due)
        } catch (_: RuntimeException) {
            complete(probe.id, "自检闹钟注册失败")
        }
    }

    @Synchronized fun cancelProbe() {
        val probe = current.value.probe
        if (probe.stage != "armed") return
        complete(probe.id, "自检已取消")
        alarms.cancel(probe.id)
    }

    @Synchronized fun interruptProbe() {
        val probe = current.value.probe
        if (probe.pending) complete(probe.id, "自检因重启或更新中断，请重新测试")
    }

    @Synchronized fun checkProbe(now: Long = System.currentTimeMillis()) {
        val probe = current.value.probe
        if (!probe.pending || now <= probe.due + LATE_MS) return
        val message = when (probe.stage) {
            "armed" -> "自检超时，未收到闹钟"
            "received" -> "已收到闹钟，后台执行未启动"
            else -> "自检中断，未收到完成结果"
        }
        complete(probe.id, message)
        alarms.cancel(probe.id)
    }

    @Synchronized fun receiveProbe(id: String, now: Long = System.currentTimeMillis()): Boolean {
        checkProbe(now)
        val probe = current.value.probe
        if (probe.id != id || probe.stage != "armed" || now < probe.due) return false
        saveProbe(probe.copy(stage = "received", background = !visible))
        record(if (visible) "前台收到自检闹钟" else "后台收到自检闹钟", due = probe.due)
        return true
    }

    @Synchronized private fun claimProbe(id: String): Probe? {
        checkProbe()
        val probe = current.value.probe
        if (probe.id != id || probe.stage != "received") return null
        saveProbe(probe.copy(stage = "running"))
        return probe
    }

    @Synchronized private fun complete(id: String, result: String): Boolean {
        val probe = current.value.probe
        if (probe.id != id || !probe.pending) return false
        saveProbe(probe.copy(stage = "", result = result))
        record(result, due = probe.due)
        return true
    }

    suspend fun runProbe(id: String, mutex: Mutex) {
        val probe = claimProbe(id) ?: return
        val result = try {
            when {
                !probe.background || visible -> "自检时 Muse 在前台，请退到后台重试"
                !mutex.tryLock() -> "后台启动成功，任务繁忙，未测试亮屏"
                else -> try {
                    withContext(Dispatchers.Main.immediate) { testWake() }
                } finally {
                    mutex.unlock()
                }
            }
        } catch (cancel: CancellationException) {
            complete(id, "自检已停止")
            throw cancel
        } catch (_: Exception) {
            "后台启动成功，亮屏测试异常"
        }
        if (complete(id, result)) AgentService.notifyResult(app, id, "后台自检", result)
    }

    private suspend fun testWake(): String {
        val before = app.displayState()
        if (before.interactive) return "后台启动成功，屏幕已亮，未验证唤醒"
        if (before.secure) return "后台启动成功，安全锁需要本人解锁"
        val request = WakeRequest()
        if (!request.launch(app) || !request.startedDark || !app.screenReady()) {
            return "后台启动成功，未能自动亮屏"
        }
        val restore = ScreenRestore.begin(request, true)
        var restored = false
        try {
            delay(2_000)
        } finally {
            restored = restore?.finish(true) == true
        }
        return if (restored) "后台启动及亮屏成功，已请求恢复熄屏" else "后台启动及亮屏成功，未主动熄屏"
    }
}
