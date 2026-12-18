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

class ScheduleHost(
    private val app: Application,
    private val graph: AppGraph,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mutex = Mutex()

    private val inFlight = ConcurrentHashMap.newKeySet<String>()

    // A broadcast only updates the local queue or posts a reminder.
    // Model work is handed to a service and rechecks the schedule on arrival.
    fun receiveAlarm(id: String) = scope.launch {
        runJob(id, dispatchOnly = true)
    }

    fun fire(id: String, done: () -> Unit = {}) = scope.launch {
        if (!inFlight.add(id)) return@launch
        try {
            runJob(id)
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

    suspend fun resync(clockChanged: Boolean = false) {
        val now = System.currentTimeMillis()
        val jobs = graph.schedules.list()
        jobs.forEach { saved ->
            val job = if (saved.lastStatus == "执行中" && !mutex.isLocked) {
                val interrupted = saved.copy(lastStatus = "执行中断")
                if (!graph.schedules.replaceIfCurrent(saved, interrupted)) return@forEach
                interrupted
            } else saved
            if (!job.enabled) {
                graph.alarms.cancel(job.id)
                return@forEach
            }
            if (clockChanged && job.repeat != "once" && !job.waitingForUnlock) {
                val next = nextAfterRun(job.repeat, job.hour, job.minute)
                if (next != null) replace(job, job.copy(nextAt = next))
            } else if (job.nextAt in 1 until now - job.graceMs) {
                expire(job, now)
            } else {
                graph.alarms.set(job)
            }
        }
    }

    private fun after(job: ScheduleEntity, now: Long, status: String): ScheduleEntity {
        val next = nextAfterRun(job.repeat, job.hour, job.minute)
        return job.copy(enabled = next != null, nextAt = next ?: job.nextAt, waitingForUnlock = false,
            lastRunAt = now, lastStatus = status, lastSessionId = "")
    }

    private suspend fun expire(job: ScheduleEntity, now: Long) {
        val status = if (job.waitingForUnlock) "等待解锁超时，已跳过" else "错过（超过 ${job.graceMs / 60_000L} 分钟）"
        replace(job, after(job, now, status))
    }

    private suspend fun waitForUser(job: ScheduleEntity, status: String = "等待解锁") {
        if (job.waitingForUnlock) {
            graph.alarms.set(job)
        } else {
            replace(job, job.copy(waitingForUnlock = true, lastStatus = status,
                lastSessionId = "", lastRunAt = System.currentTimeMillis()))
        }
    }

    private suspend fun runJob(id: String, dispatchOnly: Boolean = false) {
        val job = graph.schedules.get(id) ?: return
        if (!job.enabled) return
        val now = System.currentTimeMillis()
        if (job.nextAt > now) {
            graph.alarms.set(job)
            return
        }
        if (now - job.nextAt > job.graceMs) {
            expire(job, now)
            return
        }
        if (job.strategy == ScheduleStrategy.REMIND) {
            // No model, device controls, or task mutex are needed for local reminders.
            val sent = after(job, now, "已提醒")
            if (!replace(job, sent)) return
            if (!AgentService.notifyResult(app, job.id, job.title, job.prompt)) {
                graph.schedules.replaceIfCurrent(sent, sent.copy(lastStatus = "未开启通知，提醒未送达"))
            }
            return
        }
        val plan = job.screenPlan(app.displayState())
        when (plan) {
            ScreenPlan.WAIT -> return waitForUser(job)
            ScreenPlan.SKIP -> {
                val skipped = after(job, now, "屏幕关闭，已跳过")
                if (replace(job, skipped) && job.notifyOnFinish) {
                    AgentService.notifyResult(app, job.id, job.title, skipped.lastStatus)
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
            if (graph.schedules.replaceIfCurrent(job, deferred)) graph.alarms.set(deferred, now + 3 * 60_000)
            return
        }
        var restore: ScreenRestore? = null
        var cancelled = false
        val claimed = after(job, now, "执行中")
        try {
            val settings = graph.settings.current()
            if (plan == ScreenPlan.WAKE && settings.keyForModel().isNotBlank()) {
                if (graph.schedules.get(id) != job) return
                val ready = withContext(Dispatchers.Main.immediate) {
                    val request = WakeRequest()
                    if (!request.launch(app)) return@withContext false
                    restore = ScreenRestore.begin(request, job.restoreScreen)
                    true
                }
                if (!ready || !app.screenReady()) {
                    return waitForUser(job, "未能自动亮屏，等待解锁")
                }
            }
            if (System.currentTimeMillis() - job.nextAt > job.graceMs) {
                return expire(job, System.currentTimeMillis())
            }
            if (job.mode == "task" && settings.keyForModel().isNotBlank() && !app.screenReady()) {
                return waitForUser(job)
            }
            // Recheck the entire record after waking. Edits and deletions win.
            if (!replace(job, claimed)) return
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
            if (task) UiSafety.load(graph.blocklist.read())
            val control = if (task) TaskControl(app as MuseApplication, keepScreenOn = job.keepScreenOn) else null
            val owner = currentCoroutineContext().job
            var status = "已执行"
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
                        is AgentEvent.Failed -> status = "失败：${event.message}"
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
                    restore?.finish(!cancelled)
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
        if (saved && claimed.notifyOnFinish) {
            AgentService.notifyResult(app, claimed.id, claimed.title, status)
        }
    }

}

fun newScheduleId(): String = "s" + UUID.randomUUID().toString().replace("-", "").take(8)
