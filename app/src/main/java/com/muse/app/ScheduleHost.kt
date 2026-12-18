package com.muse.app

import android.app.Application
import com.muse.agent.AgentConfig
import com.muse.agent.AgentEvent
import com.muse.agent.UiSafety
import com.muse.agent.formatScheduleInstant
import com.muse.agent.nextAfterRun
import com.muse.llm.ChatMessage
import com.muse.memory.ScheduleEntity
import com.muse.memory.ScheduleStrategy
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.UUID

data class ScheduleOptions(
    val strategy: ScheduleStrategy,
    val notifyOnFinish: Boolean = true,
    val retryOnFailure: Boolean = false,
    val wakeScreen: Boolean = false,
    val keepScreenOn: Boolean = true,
    val restoreScreen: Boolean = true,
    val waitMinutes: Int = 90,
    val enabled: Boolean? = null,
    val catchUpMinutes: Int? = null,
)

internal fun defaultStrategy(mode: String) =
    if (mode.equals("task", true)) ScheduleStrategy.UNLOCK else ScheduleStrategy.NOW

internal val ScheduleStrategy.label: String
    get() = when (this) {
        ScheduleStrategy.REMIND -> "仅提醒"
        ScheduleStrategy.UNLOCK -> "解锁后执行"
        ScheduleStrategy.NOW -> "到点立即执行"
    }

internal val ScheduleEntity.executionLabel: String
    get() = if (mode == "task" && strategy == ScheduleStrategy.NOW && wakeScreen) "到点自动亮屏" else strategy.label

internal val ScheduleEntity.graceMs: Long
    get() = if (strategy == ScheduleStrategy.UNLOCK || mode == "task") {
        waitMinutes.coerceIn(1, 90) * 60_000L
    } else 90 * 60_000L

// Late delivery and an already accepted unlock wait have different deadlines.
internal fun ScheduleEntity.deliveryWindow(defaultMinutes: Int): Long {
    if (waitingForUnlock) return graceMs
    val minutes = if (catchUpMinutes < 0) defaultMinutes else catchUpMinutes
    return minOf(graceMs, if (minutes == 0) LATE_MS else minutes * 60_000L)
}

internal val ScheduleEntity.checkAt: Long
    get() = when {
        waitingForUnlock -> nextAt + graceMs + 1
        lastStatus == "有任务在跑，顺延 3 分钟" -> maxOf(nextAt + LATE_MS + 1, lastRunAt + 180_000)
        else -> nextAt + LATE_MS + 1
    }

class ScheduleHost(
    private val app: Application,
    private val graph: AppGraph,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mutex = Mutex()

    private val guard = graph.automation
    private val ScheduleEntity.window get() = deliveryWindow(guard.state.value.catchUpMinutes)
    private fun ScheduleEntity.log(text: String) = guard.record(text, id, nextAt)

    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    // A broadcast only updates the local queue or posts a reminder.
    // Model work is handed to a service and rechecks the schedule on arrival.
    fun receiveAlarm(id: String) = scope.launch {
        if (id.startsWith(PROBE_PREFIX)) {
            if (guard.receiveProbe(id)) AgentService.runSchedule(app, id)
        } else {
            runJob(id, dispatchOnly = true, receivedAlarm = true)
        }
    }

    fun fire(id: String, done: () -> Unit = {}) = scope.launch {
        if (!inFlight.add(id)) return@launch
        try {
            if (id.startsWith(PROBE_PREFIX)) guard.runProbe(id, mutex) else runJob(id)
        } finally {
            inFlight.remove(id)
        }
    }.also { it.invokeOnCompletion { done() } }

    fun onUnlock() = scope.launch {
        if (!app.screenReady()) return@launch
        graph.schedules.listEnabled().filter { it.waitingForUnlock }.forEach { job ->
            if (graph.schedules.get(job.id) == job) graph.alarms.set(job)
        }
    }

    private suspend fun replace(old: ScheduleEntity, new: ScheduleEntity): Boolean {
        if (!graph.schedules.replaceIfCurrent(old, new)) return false
        graph.alarms.set(new)
        return true
    }

    suspend fun recoverOverdue(resident: Boolean) {
        val now = System.currentTimeMillis()
        for (job in graph.schedules.listEnabled()) {
            if (job.nextAt <= 0 || now < job.checkAt || job.id in inFlight) continue
            if (graph.schedules.get(job.id) != job) continue
            job.log(if (resident) "常驻监测发现逾期任务" else "返回应用时发现逾期任务")
            if (resident) runJob(job.id, dispatchOnly = true) else graph.alarms.set(job)
        }
    }

    // After extended downtime, only the most recent eligible occurrence can be recovered.
    private suspend fun latestDue(job: ScheduleEntity, now: Long): ScheduleEntity? {
        if (job.repeat == "once" || now - job.nextAt <= job.window) return job
        val start = Instant.ofEpochMilli(now - job.window - 1)
            .atZone(ZoneId.systemDefault())
        val latest = nextAfterRun(job.repeat, job.hour, job.minute, start) ?: return job
        if (latest > now || latest <= job.nextAt || latest <= job.lastRunAt) return job
        val recent = job.copy(nextAt = latest, waitingForUnlock = false)
        if (!graph.schedules.replaceIfCurrent(job, recent)) return null
        recent.log("已跳过过期轮次，仅检查最近一次")
        return recent
    }

    suspend fun resync(clockChanged: Boolean = false) {
        val now = System.currentTimeMillis()
        val jobs = graph.schedules.list()
        jobs.forEach { saved ->
            val job = if (saved.lastStatus == "执行中" && !mutex.isLocked) {
                val interrupted = saved.copy(lastStatus = "执行中断")
                if (!graph.schedules.replaceIfCurrent(saved, interrupted)) return@forEach
                saved.log("上次执行中断，未重复操作")
                interrupted
            } else saved
            if (!job.enabled) {
                graph.alarms.cancel(job.id)
                return@forEach
            }
            if (clockChanged && job.repeat != "once" && !job.waitingForUnlock) {
                val next = nextAfterRun(job.repeat, job.hour, job.minute)
                if (next != null) replace(job, job.copy(nextAt = next))
            } else {
                val due = latestDue(job, now) ?: return@forEach
                if (due.nextAt in 1 until now - due.window) {
                    expire(due, now)
                } else {
                    if (now >= due.checkAt) due.log("恢复逾期闹钟，等待调度")
                    graph.alarms.set(due)
                }
            }
        }
    }

    private fun after(job: ScheduleEntity, now: Long, status: String): ScheduleEntity {
        val next = nextAfterRun(job.repeat, job.hour, job.minute)
        return job.copy(enabled = next != null, nextAt = next ?: job.nextAt, waitingForUnlock = false,
            lastRunAt = now, lastStatus = status, lastSessionId = "")
    }

    private suspend fun expire(job: ScheduleEntity, now: Long) {
        val status = when {
            job.waitingForUnlock -> "等待解锁超时，已跳过"
            job.window == LATE_MS -> "已关闭补跑，跳过本次"
            else -> "错过（超过 ${job.window / 60_000L} 分钟）"
        }
        if (replace(job, after(job, now, status))) job.log(status)
    }

    private suspend fun waitForUser(job: ScheduleEntity, status: String = "等待解锁") {
        if (job.waitingForUnlock) {
            graph.alarms.set(job)
        } else {
            if (replace(job, job.copy(waitingForUnlock = true, lastStatus = status,
                lastSessionId = "", lastRunAt = System.currentTimeMillis()))) job.log(status)
        }
    }

    private suspend fun runJob(id: String, dispatchOnly: Boolean = false, receivedAlarm: Boolean = false) {
        val saved = graph.schedules.get(id) ?: return
        if (!saved.enabled) return
        val now = System.currentTimeMillis()
        val job = latestDue(saved, now) ?: return
        if (job.nextAt > now) {
            graph.alarms.set(job)
            return
        }
        if (receivedAlarm && !job.waitingForUnlock) job.log("已收到系统闹钟")
        if (now - job.nextAt > job.window) {
            expire(job, now)
            return
        }
        if (job.strategy == ScheduleStrategy.REMIND) {
            // No model, device controls, or task mutex are needed for local reminders.
            val sent = after(job, now, "已提醒")
            if (!replace(job, sent)) return
            if (!AgentService.notifyResult(app, job.id, job.title, job.prompt)) {
                graph.schedules.replaceIfCurrent(sent, sent.copy(lastStatus = "未开启通知，提醒未送达"))
                job.log("提醒通知未送达")
            } else job.log(if (now - job.nextAt > LATE_MS) "已补发提醒" else "已发送提醒")
            return
        }
        val plan = job.screenPlan(app.displayState())
        when (plan) {
            ScreenPlan.WAIT -> return waitForUser(job)
            ScreenPlan.SKIP -> {
                val skipped = after(job, now, "屏幕关闭，已跳过")
                if (replace(job, skipped)) {
                    job.log(skipped.lastStatus)
                    if (job.notifyOnFinish) AgentService.notifyResult(app, job.id, job.title, skipped.lastStatus)
                }
                return
            }
            ScreenPlan.RUN, ScreenPlan.WAKE -> Unit
        }
        if (dispatchOnly) {
            AgentService.runSchedule(app, id)
            return
        }
        if (!mutex.tryLock()) {
            val deferred = job.copy(lastStatus = "有任务在跑，顺延 3 分钟",
                lastSessionId = "", lastRunAt = now)
            if (graph.schedules.replaceIfCurrent(job, deferred)) {
                job.log(deferred.lastStatus)
                graph.alarms.set(deferred, now + 3 * 60_000)
            }
            return
        }
        var restore: ScreenRestore? = null
        var cancelled = false
        val claimed = after(job, now, "执行中")
        try {
            val settings = graph.settings.current()
            if (plan == ScreenPlan.WAKE && settings.keyForModel().isNotBlank()) {
                if (graph.schedules.get(id) != job) return
                job.log("正在请求自动亮屏")
                val ready = withContext(Dispatchers.Main.immediate) {
                    val request = WakeRequest()
                    if (!request.launch(app)) return@withContext false
                    restore = ScreenRestore.begin(request, job.restoreScreen)
                    true
                }
                if (!ready || !app.screenReady()) {
                    return waitForUser(job, "未能自动亮屏，等待解锁")
                }
                job.log("屏幕已就绪")
            }
            if (System.currentTimeMillis() - job.nextAt > job.window) {
                return expire(job, System.currentTimeMillis())
            }
            if (job.mode == "task" && settings.keyForModel().isNotBlank() && !app.screenReady()) {
                return waitForUser(job)
            }
            // Recheck the entire record after waking. Edits and deletions win.
            if (!replace(job, claimed)) return
            job.log(when {
                job.waitingForUnlock -> "已解锁，开始执行"
                now - job.nextAt > LATE_MS -> "开始补跑"
                else -> "开始执行"
            })
            if (settings.keyForModel().isBlank()) {
                finish(claimed, "没有 API Key")
                return
            }
            val session = graph.sessions.newSession()
            val task = job.mode == "task"
            val userText = buildString {
                append("【定时任务 ")
                append(job.title)
                append("】")
                append(if (task) "现在执行，完成后停止。" else "请直接给出本次回复。")
                append("\n\n")
                append(job.prompt)
            }
            graph.sessions.saveMessage(session.id, ChatMessage(role = "user", content = userText))
            graph.sessions.rename(session.id, "定时 · ${job.title}".take(24))
            if (task && MuseAccessibilityService.instance == null) job.log("无障碍服务未连接")
            if (task) UiSafety.load(graph.blocklist.read())
            val control = if (task) TaskControl(app as MuseApplication, keepScreenOn = job.keepScreenOn) else null
            val owner = currentCoroutineContext().job
            var status = if (task) "失败：模型未调用操作工具" else "已执行"
            try {
                withContext(Dispatchers.Main.immediate) { control?.start(settings) { owner.cancel() } }
                graph.agent.run(
                    history = emptyList(),
                    userText = userText,
                    config = AgentConfig(
                        apiKey = settings.keyForModel(),
                        baseUrl = settings.baseUrl,
                        model = settings.model,
                        reasoningEffort = settings.reasoningEffort,
                        thinkingEnabled = settings.thinkingEnabled,
                        maxTokens = settings.maxTokens,
                        toolNames = if (task) null else emptyList(),
                        healthText = if (task) graph.actions.deviceHealth() else null,
                        paused = control?.paused,
                        beforeTool = control?.let { it::requireScreen },
                        retryOnFailure = job.retryOnFailure,
                        provider = settings.resolvedProvider(),
                    ),
                ).collect { event ->
                    if (control != null) withContext(Dispatchers.Main.immediate) { control.accept(event) }
                    when (event) {
                        is AgentEvent.Failed -> {
                            job.log("模型请求或响应失败")
                            status = "失败：${event.message}"
                        }
                        is AgentEvent.ToolFinished -> if (event.name != "finish") {
                            if (event.ok) {
                                status = "已执行"
                            } else {
                                job.log("工具执行失败")
                                status = "失败：工具执行失败"
                            }
                        }
                        is AgentEvent.TurnMessage ->
                            graph.sessions.saveMessage(session.id, event.message)
                        else -> Unit
                    }
                }
                finish(claimed, status, session.id)
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    graph.sessions.closeInterruptedTurn(session.id)
                    val stopped = if (control?.screenInterrupted == true) "屏幕关闭或锁定，已停止" else "已停止"
                    finish(claimed, stopped, session.id)
                }
                throw cancel
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) { control?.finish() }
            }
        } catch (cancel: CancellationException) {
            cancelled = true
            throw cancel
        } catch (t: Throwable) {
            finish(claimed, "失败：${t.message ?: t::class.java.simpleName}")
        } finally {
            try {
                if (restore != null) withContext(NonCancellable + Dispatchers.Main.immediate) {
                    job.log(if (restore?.finish(!cancelled) == true) "已请求恢复熄屏" else "未主动熄屏")
                }
            } finally {
                mutex.unlock()
            }
        }
    }

    private suspend fun finish(claimed: ScheduleEntity, status: String, sessionId: String = "") {
        val current = graph.schedules.get(claimed.id) ?: return
        if (current.lastStatus != "执行中" || current.lastRunAt != claimed.lastRunAt) return
        val saved = graph.schedules.replaceIfCurrent(current, current.copy(
            lastRunAt = System.currentTimeMillis(), lastStatus = status, lastSessionId = sessionId,
        ))
        if (saved) {
            guard.record(if (status.startsWith("失败")) "执行失败" else status, claimed.id)
            if (claimed.notifyOnFinish && !AgentService.notifyResult(app, claimed.id, claimed.title, status)) {
                guard.record("完成通知未送达", claimed.id)
            }
        }
    }

}

fun newScheduleId(): String = "s" + UUID.randomUUID().toString().replace("-", "").take(8)
