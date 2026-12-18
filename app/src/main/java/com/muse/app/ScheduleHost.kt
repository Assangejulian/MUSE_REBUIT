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
)

internal fun defaultStrategy(mode: String) =
    if (mode.equals("task", true)) ScheduleStrategy.UNLOCK else ScheduleStrategy.NOW

internal val ScheduleStrategy.label: String
    get() = when (this) {
        ScheduleStrategy.REMIND -> "仅提醒"
        ScheduleStrategy.UNLOCK -> "解锁后执行"
        ScheduleStrategy.NOW -> "到点立即执行"
    }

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
            } else if (job.nextAt in 1 until now - GRACE_MS) {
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
        val status = if (job.waitingForUnlock) "等待解锁超时，已跳过" else "错过（超过 90 分钟）"
        replace(job, after(job, now, status))
    }

    private suspend fun runJob(id: String, dispatchOnly: Boolean = false) {
        val job = graph.schedules.get(id) ?: return
        if (!job.enabled) return
        val now = System.currentTimeMillis()
        if (job.nextAt > now) {
            graph.alarms.set(job)
            return
        }
        if (now - job.nextAt > GRACE_MS) {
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
        if (!app.screenReady()) {
            if (job.strategy == ScheduleStrategy.UNLOCK) {
                if (job.waitingForUnlock) {
                    graph.alarms.set(job)
                } else {
                    replace(job, job.copy(waitingForUnlock = true, lastStatus = "等待解锁",
                        lastSessionId = "", lastRunAt = now))
                }
                return
            }
            if (job.mode == "task") {
                val skipped = after(job, now, "屏幕关闭或锁定，已跳过")
                if (replace(job, skipped) && job.notifyOnFinish) {
                    AgentService.notifyResult(app, job.id, job.title, skipped.lastStatus)
                }
                return
            }
        }
        if (dispatchOnly) {
            AgentService.runSchedule(app, id)
            return
        }
        if (!mutex.tryLock()) {
            val deferred = job.copy(waitingForUnlock = false, lastStatus = "有任务在跑，顺延 3 分钟",
                lastSessionId = "", lastRunAt = now)
            if (graph.schedules.replaceIfCurrent(job, deferred)) graph.alarms.set(deferred, now + 3 * 60_000)
            return
        }
        // Claim this occurrence before invoking the model.
        val claimed = after(job, now, "执行中")
        try {
            if (!replace(job, claimed)) return
            val settings = graph.settings.current()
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
            val control = if (task) TaskControl(app as MuseApplication) else null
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
            throw cancel
        } catch (t: Throwable) {
            finish(claimed, "失败：${t.message ?: t::class.java.simpleName}")
        } finally {
            mutex.unlock()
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

    companion object {
        internal const val GRACE_MS = 90 * 60 * 1000L
    }
}

fun newScheduleId(): String = "s" + UUID.randomUUID().toString().replace("-", "").take(8)
