package com.muse.app

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.muse.agent.ChatMode
import com.muse.agent.MessagePlan
import com.muse.agent.planMessage
import com.muse.agent.resolvePlan
import com.muse.agent.ScheduleChange
import com.muse.agent.AgentConfig
import com.muse.agent.AgentEvent
import com.muse.agent.UiSafety
import com.muse.app.update.UpdateState
import com.muse.llm.ChatMessage
import com.muse.llm.MODEL_FLASH
import com.muse.llm.MODEL_PRO
import com.muse.llm.ModelProvider
import com.muse.llm.catalogOption
import com.muse.memory.MuseSettings
import com.muse.memory.ScheduleEntity
import com.muse.memory.SessionEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

data class UiTool(
    val name: String,
    val args: String,
    val result: String = "",
    val done: Boolean = false,
    val ok: Boolean = true,
)

// Only a successful tool result persisted by the runtime can attach a live job.
private val scheduleResult = Regex("""^已写入定时 (s[0-9a-f]{8})「""")
internal val UiTool.savedScheduleId: String?
    get() = if (done && ok && (name == "schedule_task" || name == "schedule_update")) {
        scheduleResult.find(result)?.groupValues?.get(1)
    } else null

data class UiMessage(
    val id: String,
    val role: String,
    val content: String,
    val thinking: String = "",
    val tools: List<UiTool> = emptyList(),
    val streaming: Boolean = false,
    val error: Boolean = false,
)

data class ScheduleReceipt(
    val title: String,
    val status: String,
    val sessionId: String,
    val at: Long,
)

data class ChatUiState(
    val ready: Boolean = false,
    val hasKey: Boolean = false,
    val session: SessionEntity? = null,
    val sessions: List<SessionEntity> = emptyList(),
    val messages: List<UiMessage> = emptyList(),
    val input: String = "",
    val running: Boolean = false,
    val mode: ChatMode = ChatMode.AUTO,
    val progress: TaskProgress? = null,
    val suggestion: String? = null,
    val reviewing: Boolean = false,
    val reviewPlan: MessagePlan? = null,
    val runningMode: ChatMode? = null,
    val error: String? = null,
    val settings: MuseSettings = MuseSettings(),
    val update: UpdateState = UpdateState.Idle,
    val updateNotice: String? = null,
    val updateHint: String? = null,
    val shizukuLine: String = "",
    val a11yLine: String = "",
    val overlayReady: Boolean = false,
    val extraTools: Set<String> = emptySet(),
    val schedules: List<ScheduleEntity> = emptyList(),
    val schedulesLoaded: Boolean = false,
    val exactAlarm: Boolean = true,
    val scheduleWarnings: Map<String, List<String>> = emptyMap(),
    val scheduleReceipt: ScheduleReceipt? = null,
)

class ChatViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = (application as MuseApplication).graph
    private val _state = MutableStateFlow(ChatUiState())
    val state: StateFlow<ChatUiState> = _state.asStateFlow()
    private var runJob: Job? = null
    private var sessionId: String? = null
    private var sessionJob: Job? = null
    private var control: TaskControl? = null
    // Keep explicit choices with their chat, never inherit a scheduled run's permissions.
    private data class Draft(val input: String, val mode: ChatMode, val extraTools: Set<String>)
    private val drafts = mutableMapOf<String, Draft>()

    init {
        viewModelScope.launch {
            graph.settings.settings.collect { settings ->
                val has = settings.hasAnyKey()
                _state.update { it.copy(settings = settings, hasKey = has) }
            }
        }
        viewModelScope.launch {
            graph.sessions.observeSessions().collect { list ->
                _state.update { it.copy(sessions = list) }
            }
        }
        viewModelScope.launch { openSession(null) }
        viewModelScope.launch {
            graph.updates.state.collect { update ->
                val notice = (update as? UpdateState.Available)?.let { "发现新版本 ${it.release.version}" }
                _state.update { it.copy(update = update, updateNotice = notice) }
            }
        }
        viewModelScope.launch { graph.updates.check() }
        refreshShizuku()
        viewModelScope.launch { UiSafety.load(graph.blocklist.read()) }
        viewModelScope.launch {
            graph.schedules.observe().collect { list ->
                val health = AutomationHealth.read(getApplication())
                _state.update {
                    it.copy(
                        schedules = list,
                        schedulesLoaded = true,
                        exactAlarm = health.exact,
                        scheduleWarnings = list.associate { job -> job.id to health.warnings(job) },
                        scheduleReceipt = receiptOf(list),
                    )
                }
            }
        }
    }

    fun refreshAutomation() {
        val health = AutomationHealth.read(getApplication())
        _state.update { state ->
            state.copy(exactAlarm = health.exact,
                scheduleWarnings = state.schedules.associate { job -> job.id to health.warnings(job) })
        }
    }

    suspend fun saveSchedule(
        id: String?, title: String, prompt: String, mode: String, time: String, repeat: String,
        options: ScheduleOptions,
    ): String = graph.actions.saveSchedule(id, title, prompt, mode, time, repeat, options)

    fun setScheduleEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            graph.actions.scheduleWrite(id, ScheduleChange(enabled = enabled))
        }
    }

    fun deleteSchedule(id: String) {
        viewModelScope.launch {
            graph.actions.scheduleCancel(id)
        }
    }

    fun refreshShizuku() {
        val a11yOn = MuseAccessibilityService.enabled(getApplication())
        val a11yLive = MuseAccessibilityService.instance != null
        _state.update {
            it.copy(
                shizukuLine = graph.shizuku.statusLine().replace("\n", " · "),
                a11yLine = when {
                    a11yLive -> "已连接"
                    a11yOn -> "已授权，等待连接"
                    else -> "未开启"
                },
                overlayReady = graph.overlay.canDraw(),
            )
        }
    }

    fun requestShizuku(): String {
        val msg = graph.shizuku.requestPermission()
        refreshShizuku()
        return msg
    }

    fun checkUpdate() {
        viewModelScope.launch { graph.updates.check() }
    }

    fun downloadUpdate() {
        viewModelScope.launch { graph.updates.download() }
    }

    fun installUpdate(context: Context) {
        val hint = graph.updates.install(context)
        _state.update { it.copy(updateHint = hint) }
    }

    fun updateRepoLabel(): String = graph.updates.repoLabel

    fun currentVersion(): String = graph.updates.currentVersion

    fun openSession(id: String?) = switchSession(id, create = false)

    fun newSession() = switchSession(null, create = true)

    private fun switchSession(id: String?, create: Boolean) {
        if (_state.value.running) {
            _state.update { it.copy(error = "请先停止当前任务。") }
            return
        }
        sessionJob?.cancel()
        sessionJob = viewModelScope.launch {
            val session = if (create) graph.sessions.newSession() else graph.sessions.getOrCreateSession(id)
            val stored = graph.sessions.listMessages(session.id)
            sessionId?.let { previous ->
                val state = _state.value
                if (state.input.isNotBlank() || state.mode != ChatMode.AUTO) {
                    drafts[previous] = Draft(state.input, state.mode, state.extraTools)
                }
            }
            val draft = drafts.remove(session.id)
            sessionId = session.id
            _state.update {
                it.copy(
                    ready = true,
                    session = session,
                    messages = foldMessagesForUi(stored),
                    input = draft?.input.orEmpty(),
                    error = null,
                    suggestion = null,
                    reviewing = false,
                    reviewPlan = null,
                    mode = draft?.mode ?: ChatMode.AUTO,
                    extraTools = draft?.extraTools.orEmpty(),
                )
            }
        }
    }

    fun onInput(value: String) {
        _state.update {
            if (value == it.input) it else it.copy(input = value, suggestion = null,
                reviewing = false, reviewPlan = null, error = null)
        }
    }

    fun saveOnboarding(apiKey: String, model: String, baseUrl: String) {
        graph.settings.update {
            it.copy(
                apiKey = apiKey.trim(),
                model = model,
                baseUrl = baseUrl.trim().ifBlank { it.baseUrl },
            )
        }
    }

    fun updateSettings(transform: (MuseSettings) -> MuseSettings) {
        graph.settings.update(transform)
    }

    suspend fun readMemory(): String = graph.memoryFiles.read()

    fun saveMemory(text: String) {
        viewModelScope.launch {
            graph.memoryFiles.write("replace", text)
        }
    }

    suspend fun readBlocklist(): String = graph.blocklist.read()

    fun saveBlocklist(text: String) {
        viewModelScope.launch {
            graph.blocklist.write(text)
            UiSafety.load(text)
        }
    }

    fun toggleModel() {
        selectModel(
            if (graph.settings.current().model == MODEL_PRO) MODEL_FLASH else MODEL_PRO,
        )
    }

    fun selectModel(id: String, provider: ModelProvider? = null) {
        graph.settings.update { cur ->
            val hit = catalogOption(id)
            if (hit != null) cur.withModel(hit.id)
            else cur.withCustomModel(id, provider ?: cur.resolvedProvider())
        }
    }

    fun setMode(mode: ChatMode) {
        _state.update {
            it.copy(mode = mode, reviewing = false, suggestion = null, reviewPlan = null,
                extraTools = if (mode == ChatMode.CHAT) it.extraTools else emptySet())
        }
    }

    fun reviewTask() {
        _state.update {
            val request = it.suggestion ?: return@update it
            if (it.input.isNotBlank() || it.reviewPlan == null) it else it.copy(input = request, reviewing = true, suggestion = null)
        }
    }

    fun showBall() {
        if (!graph.overlay.collapse(graph.settings.current().theme)) {
            _state.update { it.copy(error = "请在设置中允许显示悬浮窗。") }
        }
    }

    fun hideBall() {
        graph.overlay.hide()
    }

    fun toggleExtraTool(name: String) {
        _state.update { state ->
            val next = state.extraTools.toMutableSet()
            if (!next.add(name)) next.remove(name)
            state.copy(extraTools = next)
        }
    }

    fun deleteSession(id: String) {
        if (id == sessionId && _state.value.running) {
            _state.update { it.copy(error = "停止当前任务后再删除对话。") }
            return
        }
        drafts.remove(id)
        viewModelScope.launch {
            graph.sessions.deleteSession(id)
            if (sessionId == id) {
                sessionId = null
                openSession(null)
            }
        }
    }

    fun importMemory(text: String, replace: Boolean) {
        viewModelScope.launch {
            val body = text.trim()
            if (body.isEmpty()) return@launch
            graph.memoryFiles.write(if (replace) "replace" else "append", body)
        }
    }

    fun send() {
        val draft = _state.value
        val text = draft.input.trim()
        val sid = sessionId ?: return
        if (text.isEmpty() || draft.running || sessionJob?.isActive == true) return
        val settings = graph.settings.current()
        if (settings.keyForModel().isBlank()) {
            _state.update { it.copy(error = "请先在设置里填写 ${settings.resolvedProvider().label} 的 API Key。") }
            return
        }
        if (!graph.scheduleHost.mutex.tryLock()) {
            _state.update { it.copy(error = "定时任务正在运行，稍后再发。") }
            return
        }
        val preview = draft.reviewPlan?.takeIf { draft.reviewing }?.copy(reviewLabel = null)
            ?: planMessage(text, draft.mode, draft.extraTools)
        _state.update {
            it.copy(input = "", error = null, running = true, suggestion = null, reviewing = false,
                reviewPlan = null, runningMode = preview.mode)
        }
        runJob = viewModelScope.launch {
            var task: TaskControl? = null
            val assistantId = UUID.randomUUID().toString()
            var usedTool = false
            try {
                val history = graph.sessions.listMessages(sid)
                val userMsg = ChatMessage(role = "user", content = text)
                graph.sessions.saveMessage(sid, userMsg)
                _state.update {
                    it.copy(session = it.session?.copy(title = text.replace('\n', ' ').take(18)),
                        messages = it.messages + userMsg.toUi() + UiMessage(
                        id = assistantId, role = "assistant", content = "", streaming = true,
                    ))
                }
                val config = AgentConfig(
                    apiKey = settings.keyForModel(), baseUrl = settings.baseUrl, model = settings.model,
                    reasoningEffort = settings.reasoningEffort, thinkingEnabled = settings.thinkingEnabled,
                    maxTokens = settings.maxTokens, provider = settings.resolvedProvider(), toolNames = emptyList(),
                )
                val plan = resolvePlan(graph.llm, preview, text, history, config)
                if (plan.reviewLabel != null) {
                    val notice = "请确认是否要" + plan.reviewLabel + "。"
                    graph.sessions.saveMessage(sid, ChatMessage(role = "assistant", content = notice))
                    patchAssistant(assistantId) { it.copy(content = notice) }
                    _state.update {
                        if (it.input.isBlank() && it.mode == ChatMode.AUTO) it.copy(suggestion = text, reviewPlan = plan) else it
                    }
                    return@launch
                }
                _state.update {
                    val hint = if (plan.inferenceFailed && it.input.isBlank()) "自动判断未完成，本轮仅聊天。" else it.error
                    it.copy(runningMode = plan.mode, error = hint)
                }
                if (plan.needsOverlay) {
                    task = TaskControl(getApplication()) { progress -> _state.update { it.copy(progress = progress) } }
                    control = task
                    _state.update { it.copy(progress = TaskProgress()) }
                    task.start(settings, ::stop)
                }
                graph.agent.run(
                    history = history,
                    userText = text,
                    config = config.copy(
                        toolNames = plan.tools,
                        launchTarget = plan.launchTarget,
                        healthText = if (task == null || plan.launchTarget != null) null else graph.actions.deviceHealth(),
                        paused = task?.paused,
                        beforeTool = task?.let { it::requireScreen },
                    ),
                ).collect { event ->
                    task?.accept(event)
                    when (event) {
                        is AgentEvent.ThinkingDelta -> patchAssistant(assistantId) {
                            it.copy(thinking = it.thinking + event.text)
                        }
                        is AgentEvent.ContentDelta -> patchAssistant(assistantId) {
                            it.copy(content = it.content + event.text)
                        }
                        is AgentEvent.ToolStarted -> {
                            if (event.name != "finish") usedTool = true
                            patchAssistant(assistantId) {
                                it.copy(tools = it.tools + UiTool(event.name, event.args))
                            }
                        }
                        is AgentEvent.ToolFinished -> patchAssistant(assistantId) {
                            val tools = it.tools.toMutableList()
                            val idx = tools.indexOfLast { tool -> tool.name == event.name && !tool.done }
                            if (idx >= 0) {
                                tools[idx] = tools[idx].copy(
                                    result = event.result,
                                    done = true,
                                    ok = event.ok,
                                )
                            }
                            it.copy(tools = tools)
                        }
                        is AgentEvent.TurnMessage -> {
                            graph.sessions.saveMessage(sid, event.message)
                        }
                        is AgentEvent.Failed -> patchAssistant(assistantId) {
                            it.copy(error = true, content = event.message)
                        }
                        is AgentEvent.Completed -> {
                            patchAssistant(assistantId) {
                                val answer = event.assistant.content.orEmpty()
                                it.copy(content = if (plan.launchTarget != null) answer else it.content.ifBlank { answer })
                            }
                            // A manual task can also be a plain question. Warn only for clear commands.
                            if (task != null && !usedTool && (draft.mode == ChatMode.AUTO || planMessage(text).needsOverlay)) {
                                _state.update { if (it.input.isBlank()) it.copy(error = "已提供工具，模型未执行操作。") else it }
                            }
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                patchAssistant(assistantId) { message ->
                    message.copy(
                        content = if (task?.screenInterrupted == true) "屏幕已关闭或锁定，已停止操作。" else message.content.ifBlank { "已停止。" },
                        tools = message.tools.map { if (it.done) it else it.copy(done = true, ok = false, result = "已停止。") },
                    )
                }
                withContext(NonCancellable) { graph.sessions.closeInterruptedTurn(sid) }
                throw cancel
            } catch (failure: Exception) {
                _state.update { it.copy(error = failure.message ?: "发送失败", input = it.input.ifEmpty { text }) }
            } finally {
                control = null
                try {
                    task?.finish()
                } finally {
                    graph.scheduleHost.mutex.unlock()
                }
                _state.update { it.copy(running = false, progress = null, runningMode = null) }
                patchAssistant(assistantId) { it.copy(streaming = false) }
            }
        }
    }

    fun togglePause() {
        control?.toggle()
    }

    fun stop() {
        runJob?.cancel()
    }

    private fun patchAssistant(id: String, transform: (UiMessage) -> UiMessage) {
        _state.update { state ->
            state.copy(
                messages = state.messages.map { if (it.id == id) transform(it) else it },
            )
        }
    }
}

private fun receiptOf(jobs: List<ScheduleEntity>): ScheduleReceipt? {
    return jobs
        .filter { it.lastRunAt > 0 || it.lastStatus.isNotBlank() }
        .maxByOrNull { it.lastRunAt }
        ?.let {
            ScheduleReceipt(
                title = it.title,
                status = it.lastStatus.ifBlank { "已记录" },
                sessionId = it.lastSessionId,
                at = it.lastRunAt,
            )
        }
}

internal fun foldMessagesForUi(messages: List<ChatMessage>): List<UiMessage> {
    val out = ArrayList<UiMessage>()
    var pending: UiMessage? = null
    for (msg in messages) {
        when (msg.role) {
            "system" -> Unit
            "user" -> {
                pending?.let { out += it }
                pending = null
                out += msg.toUi()
            }
            "assistant" -> {
                val ui = msg.toUi()
                pending = if (pending == null) {
                    ui
                } else {
                    pending.copy(
                        thinking = listOf(pending.thinking, ui.thinking).filter { it.isNotBlank() }.joinToString("\n"),
                        content = ui.content.ifBlank { pending.content },
                        tools = pending.tools + ui.tools,
                        error = pending.error || ui.content.contains("上限") || ui.content.contains("已停止"),
                    )
                }
            }
            "tool" -> {
                val current = pending ?: continue
                val tools = current.tools.toMutableList()
                val idx = tools.indexOfLast { it.name == msg.name && it.result.isEmpty() }
                if (idx >= 0) {
                    tools[idx] = tools[idx].copy(result = msg.content.orEmpty(), done = true,
                        ok = !msg.content.orEmpty().startsWith("错误："))
                } else {
                    tools += UiTool(msg.name.orEmpty(), "", msg.content.orEmpty(), done = true)
                }
                pending = current.copy(tools = tools)
            }
        }
    }
    pending?.let { out += it }
    return out
}

private fun ChatMessage.toUi(): UiMessage {
    val (visible, tagged) = com.muse.llm.splitThoughtMarkup(content.orEmpty())
    val think = listOf(reasoningContent.orEmpty(), tagged)
        .filter { com.muse.llm.isDisplayableThought(it) }
        .joinToString("\n")
    return UiMessage(
        id = UUID.randomUUID().toString(),
        role = role,
        content = visible,
        thinking = think,
        tools = toolCalls.orEmpty().map { UiTool(it.function.name, it.function.arguments, done = true) },
    )
}
