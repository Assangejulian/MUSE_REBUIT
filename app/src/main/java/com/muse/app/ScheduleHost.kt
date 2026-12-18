package com.muse.app

import android.app.Application
import com.muse.agent.AgentConfig
import com.muse.agent.AgentEvent
import com.muse.agent.UiSafety
import com.muse.agent.formatScheduleInstant
import com.muse.agent.nextAfterRun
import com.muse.llm.ChatMessage
import com.muse.memory.ScheduleEntity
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

class ScheduleHost(
    private val app: Application,
    private val graph: AppGraph,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val mutex = Mutex()

    fun fire(id: String, done: () -> Unit = {}) = scope.launch {
        runJob(id)
    }.also { it.invokeOnCompletion { done() } }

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
            if (clockChanged && job.repeat != "once") {
                val next = nextAfterRun(job.repeat, job.hour, job.minute)
                if (next != null) replace(job, job.copy(nextAt = next))
            } else if (job.nextAt in 1 until now - GRACE_MS) {
                val next = nextAfterRun(job.repeat, job.hour, job.minute)
                val stamp = System.currentTimeMillis()
                val updated = if (next == null) {
                    job.copy(enabled = false, lastRunAt = stamp, lastStatus = "错过（$GRACE_LABEL 内未执行）", lastSessionId = "")
                } else {
                    job.copy(nextAt = next, lastRunAt = stamp, lastStatus = "错过，已改到 ${formatScheduleInstant(next)}", lastSessionId = "")
                }
                replace(job, updated)
            } else {
                graph.alarms.set(job)
            }
        }
    }

    private suspend fun runJob(id: String) {
        val job = graph.schedules.get(id) ?: return
        if (!job.enabled) return
        val now = System.currentTimeMillis()
        if (job.nextAt > now) {
            graph.alarms.set(job)
            return
        }
        if (now - job.nextAt > GRACE_MS) {
            val next = nextAfterRun(job.repeat, job.hour, job.minute)
            val stamp = System.currentTimeMillis()
            val updated = if (next == null) {
                job.copy(enabled = false, lastRunAt = stamp, lastStatus = "错过（太晚）", lastSessionId = "")
            } else {
                job.copy(nextAt = next, lastRunAt = stamp, lastStatus = "错过，已改到 ${formatScheduleInstant(next)}", lastSessionId = "")
            }
            replace(job, updated)
            return
        }
        if (!mutex.tryLock()) {
            val deferred = job.copy(nextAt = now + 3 * 60_000, lastStatus = "有任务在跑，顺延 3 分钟", lastSessionId = "", lastRunAt = now)
            replace(job, deferred)
            return
        }
        // Claim this occurrence before invoking the model. Duplicate broadcasts
        // will see a disabled one-shot or the next occurrence.
        val next = nextAfterRun(job.repeat, job.hour, job.minute)
        val claimed = job.copy(enabled = next != null, nextAt = next ?: job.nextAt,
            lastRunAt = now, lastStatus = "执行中", lastSessionId = "")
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
                    finish(claimed, "已停止", session.id)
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
        if (saved) {
            try {
                AgentService.notifyResult(app, claimed.id, claimed.title, status)
            } catch (_: SecurityException) {
                // Permission was revoked while posting. The result remains in the task list.
            }
        }
    }

    companion object {
        private const val GRACE_MS = 90 * 60 * 1000L
        private const val GRACE_LABEL = "90 分钟"
    }
}

fun newScheduleId(): String = "s" + UUID.randomUUID().toString().replace("-", "").take(8)
