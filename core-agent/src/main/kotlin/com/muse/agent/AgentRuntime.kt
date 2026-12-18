package com.muse.agent

import com.muse.llm.ChatMessage
import com.muse.llm.ChatRequest
import com.muse.llm.LlmClient
import com.muse.llm.LlmEvent
import com.muse.llm.MuseJson
import com.muse.llm.ToolCall
import com.muse.llm.ModelProvider
import com.muse.llm.modelSupportsVision
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

data class AgentConfig(
    val apiKey: String,
    val baseUrl: String,
    val model: String,
    val reasoningEffort: String,
    val thinkingEnabled: Boolean,
    val maxTokens: Int,
    val toolNames: List<String>? = null,
    val healthText: String? = null,
    val provider: ModelProvider? = null,
    val paused: StateFlow<Boolean>? = null,
    val beforeTool: (() -> Unit)? = null,
    val retryOnFailure: Boolean = false,
    val launchTarget: String? = null,
)

sealed class AgentEvent {
    data class ThinkingDelta(val text: String) : AgentEvent()
    data class ContentDelta(val text: String) : AgentEvent()
    data class ToolStarted(val name: String, val args: String) : AgentEvent()
    data class ToolFinished(val name: String, val result: String, val ok: Boolean) : AgentEvent()
    data class TurnMessage(val message: ChatMessage) : AgentEvent()
    data class Failed(val message: String) : AgentEvent()
    data class Completed(val assistant: ChatMessage) : AgentEvent()
}

class AgentRuntime(
    private val llm: LlmClient,
    private val memory: MemoryPort,
    private val notes: NotePort,
    private val device: DevicePort,
    private val http: HttpPort,
    private val search: SearchPort,
    private val actions: ActionPort,
    private val maxRounds: Int = MAX_TOOL_ROUNDS,
) {
    fun run(
        history: List<ChatMessage>,
        userText: String,
        config: AgentConfig,
    ): Flow<AgentEvent> = flow {
        val memoryText = runCatching { memory.read() }.getOrDefault("")
        val messages = ArrayList<ChatMessage>()
        val tools = if (config.launchTarget != null && config.toolNames == listOf("open_app")) {
            listOf(openAppTool(config.launchTarget))
        } else toolsForRun(config.toolNames)
        val allowed = tools.map { it.function.name }.toSet()
        val prompt = when {
            tools.isEmpty() -> "You are Muse. Never request or reveal API keys. Answer in the user's language. This is a conversation. No actions or tools are available."
            config.launchTarget != null ->
                "You are Muse. The user wants to open the app specified by the open_app schema. Use that tool once now. 设置 means Android system settings. Report only the launch result in the user's language. Do not claim to read or change settings. Never request or reveal API keys."
            config.toolNames != null && allowed.any { it.startsWith("schedule_") } ->
                "You are Muse. Use only the available tools. Reply in the user's language. Never request or reveal API keys.\n$SCHEDULE_PROMPT"
            config.toolNames != null && "ui_snapshot" in allowed ->
                "You are Muse. Work only on the user's current phone request. Use ui_snapshot first to inspect, OCR if needed. Only use the tools available now. Stop on a blocklist refusal. Never ask for passwords or API keys. Confirm results from fresh evidence in the user's language."
            config.toolNames != null -> "You are Muse. Use only the available tools when needed. Answer in the user's language. Never request or reveal API keys. Stop if the user's blocklist refuses an action."
            else -> SYSTEM_PROMPT
        }
        val inspect = allowed == setOf("muse_status") || "schedule_task" in allowed || "schedule_update" in allowed
        val health = config.healthText ?: if (inspect) runCatching { actions.deviceHealth() }.getOrNull() else null
        val guidance = buildString {
            appendLine(prompt)
            append(MUSE_CAPABILITIES)
            if (!health.isNullOrBlank() || asksAboutAutomation(userText)) append("\n$AUTOMATION_GUIDE")
            if ("see_screen" in allowed && !modelSupportsVision(config.model, config.provider)) {
                append("\nThis model does not receive images. Use OCR or accessibility text if offered.")
            }
        }
        messages += ChatMessage(role = "system", content = guidance)
        messages += ChatMessage(
            role = "system",
            content = if (memoryText.isBlank()) {
                "[memory.md]\n(empty)"
            } else {
                "[memory.md]\n$memoryText"
            },
        )
        if (!health.isNullOrBlank()) {
            messages += ChatMessage(role = "system", content = "[device_health]\n$health")
        }
        messages += history.filter { it.role != "system" }
        messages += ChatMessage(role = "user", content = userText)

        val repeats = LinkedHashMap<String, Int>()
        var lastAssistant = ChatMessage(role = "assistant", content = "")
        lastSeeScreenImage = null
        var finishedByTool = false
        val out = this

        suspend fun persist(msg: ChatMessage) {
            out.emit(AgentEvent.TurnMessage(msg))
        }

        suspend fun fail(reason: String) {
            val last = messages.lastOrNull()
            if (last?.role == "tool" || last?.toolCalls != null) {
                val closer = ChatMessage(role = "assistant", content = reason)
                messages += closer
                persist(closer)
            }
            out.emit(AgentEvent.Failed(reason))
        }

        try {
            repeat(maxRounds) { round ->
                config.paused?.first { !it }
                val request = ChatRequest(
                    model = config.model,
                    messages = messages,
                    tools = tools,
                    maxTokens = config.maxTokens,
                    reasoningEffort = config.reasoningEffort,
                    thinkingEnabled = config.thinkingEnabled,
                    provider = config.provider,
                )
                var failed: LlmEvent.Failed? = null
                var finished: ChatMessage? = null
                var streamed = false
                suspend fun requestTurn() {
                    llm.stream(request, config.apiKey, config.baseUrl).collect { event ->
                        if (event !is LlmEvent.Failed) streamed = true
                        when (event) {
                            is LlmEvent.ReasoningDelta -> emit(AgentEvent.ThinkingDelta(event.text))
                            is LlmEvent.ContentDelta -> emit(AgentEvent.ContentDelta(event.text))
                            is LlmEvent.Failed -> failed = event
                            is LlmEvent.Finished -> finished = event.message
                        }
                    }
                }
                requestTurn()
                // Never replay device actions or retry a partially streamed answer.
                if (config.retryOnFailure && round == 0 && !streamed && failed?.retryable == true) {
                    kotlinx.coroutines.delay(2_000)
                    config.paused?.first { !it }
                    failed = null
                    requestTurn()
                }
                failed?.let {
                    fail(it.message)
                    return@flow
                }
                val assistant = finished ?: run {
                    fail("模型没有返回完整消息。")
                    return@flow
                }
                lastAssistant = assistant
                val calls = assistant.toolCalls.orEmpty()
                if (calls.isEmpty()) {
                    persist(assistant)
                    emit(AgentEvent.Completed(assistant))
                    return@flow
                }
                // Validate the whole batch before the first action or history write.
                if (calls.any { it.function.name !in allowed }) {
                    fail("本轮包含未授权的工具，已拦截。")
                    return@flow
                }
                if (allowed == setOf("keyevent") && (calls.size != 1 || round != 0 ||
                    parseArgs(calls[0].function.arguments).string("name").uppercase() !in setOf("HOME", "BACK"))) {
                    fail("本轮只能返回桌面或上一页。")
                    return@flow
                }
                // Enforce the requested target locally even if the provider ignores the schema.
                if (config.launchTarget != null && (calls.size != 1 || calls[0].function.name != "open_app" ||
                    parseArgs(calls[0].function.arguments).string("name") != config.launchTarget)) {
                    fail("本轮只能打开指定应用一次。")
                    return@flow
                }
                messages += assistant
                persist(assistant)
                for (call in calls) {
                    config.paused?.first { !it }
                    val name = call.function.name
                    val key = "$name|${call.function.arguments}"
                    val count = if (name in OBSERVE_TOOLS) {
                        0
                    } else {
                        ((repeats[key] ?: 0) + 1).also { repeats[key] = it }
                    }
                    emit(AgentEvent.ToolStarted(name, call.function.arguments))
                    config.paused?.first { !it }
                    val result = if (count >= 3) {
                        "同一个 Tool 用相同参数调用了 3 次。请停止重复，换策略或直接回答用户。"
                    } else {
                        config.beforeTool?.invoke()
                        execute(call, inspectApp = config.launchTarget == null)
                    }
                    val clipped = clip(result)
                    val ok = !clipped.startsWith("错误：") && count < 3
                    emit(AgentEvent.ToolFinished(call.function.name, clipped, ok))
                    val image = lastSeeScreenImage.also { lastSeeScreenImage = null }
                        ?.takeIf { modelSupportsVision(config.model, config.provider) }
                    val toolMsg = ChatMessage(
                        role = "tool",
                        content = clipped,
                        toolCallId = call.id,
                        name = call.function.name,
                        imageJpegBase64 = image,
                    )
                    messages += toolMsg
                    persist(toolMsg)
                    if (config.launchTarget != null) {
                        // Report the local result without requesting another action or invented instructions.
                        val receipt = ChatMessage(role = "assistant", content = clipped)
                        persist(receipt)
                        emit(AgentEvent.Completed(receipt))
                        return@flow
                    }
                    if (call.function.name == "finish") {
                        finishedByTool = true
                    }
                }
                if (finishedByTool) {
                    emit(AgentEvent.Completed(assistant))
                    return@flow
                }
                if (round == maxRounds - 1) {
                    fail("本轮 Tool 次数已达上限（$maxRounds）。")
                    return@flow
                }
            }
            persist(lastAssistant)
            emit(AgentEvent.Completed(lastAssistant))
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            fail(t.message ?: "Agent 循环失败。")
        }
    }.flowOn(Dispatchers.IO)

    private var lastSeeScreenImage: String? = null

    private suspend fun execute(call: ToolCall, inspectApp: Boolean): String {
        val args = parseArgs(call.function.arguments)
        return try {
            withContext(Dispatchers.IO) {
                withTimeout(TOOL_TIMEOUT_MS) {
                when (call.function.name) {
                    "muse_status" -> actions.deviceHealth()
                    "device_status" -> device.status()
                    "memory_read" -> {
                        val text = memory.read()
                        if (text.isBlank()) "(memory.md 为空)" else text
                    }
                    "memory_write" -> {
                        val op = args.string("op").ifBlank { "append" }
                        val text = args.string("text")
                        if (text.isBlank()) "错误：text 不能为空。" else memory.write(op, text)
                    }
                    "note_save" -> notes.save(args.string("title"), args.string("body"))
                    "web_search" -> {
                        val query = args.string("query")
                        if (query.isBlank()) "错误：query 不能为空。" else search.search(query)
                    }
                    "http_fetch" -> {
                        val url = args.string("url")
                        if (url.isBlank()) "错误：url 不能为空。" else http.fetch(url)
                    }
                    "open_url" -> {
                        val url = args.string("url")
                        if (url.isBlank()) "错误：url 不能为空。" else actions.openUrl(url)
                    }
                    "share_text" -> {
                        val text = args.string("text")
                        if (text.isBlank()) "错误：text 不能为空。" else actions.shareText(text)
                    }
                    "open_app" -> {
                        val name = args.string("name")
                        if (name.isBlank()) "错误：name 不能为空。" else actions.openApp(name, inspectApp)
                    }
                    "ui_status" -> actions.uiStatus()
                    "ui_snapshot" -> actions.uiSnapshot()
                    "ocr_screen" -> actions.ocrScreen()
                    "see_screen" -> {
                        val shot = actions.seeScreen()
                        if (shot.jpegBase64.isNotBlank()) lastSeeScreenImage = shot.jpegBase64
                        shot.note
                    }
                    "schedule_task", "schedule_update" -> {
                        val update = call.function.name == "schedule_update"
                        val id = args.string("id").trim()
                        require(!update || id.isNotEmpty()) { "修改定时任务需要提供 id。" }
                        require(update || "id" !in args) { "修改已有任务请使用 schedule_update。" }
                        val change = args.scheduleChange()
                        require(change != ScheduleChange()) { "请指定要修改的设置。" }
                        actions.scheduleWrite(id.takeIf { update }, change)
                    }
                    "schedule_list" -> actions.scheduleList()
                    "schedule_cancel" -> {
                        val id = args.string("id")
                        if (id.isBlank()) "错误：id 不能为空。" else actions.scheduleCancel(id)
                    }
                    "float_window" -> {
                        val state = args.string("state").ifBlank { args.string("on") }
                        actions.floatWindow(state)
                    }
                    "find_nodes" -> {
                        val query = args.string("query")
                        if (query.isBlank()) "错误：query 不能为空。" else actions.findNodes(query)
                    }
                    "click_node" -> {
                        val id = args.string("id")
                        if (id.isBlank()) "错误：id 不能为空。" else actions.clickNode(id)
                    }
                    "click_text" -> {
                        val text = args.string("text")
                        if (text.isBlank()) "错误：text 不能为空。" else actions.clickText(text)
                    }
                    "scroll" -> actions.scroll(args.string("direction").ifBlank { "down" })
                    "wait_for" -> actions.waitFor(
                        text = args.string("text"),
                        pkg = args.string("pkg"),
                        minNodes = args.int("min_nodes") ?: 0,
                        ms = (args.int("ms") ?: 4000).coerceIn(300, 15_000),
                    )
                    "wait" -> actions.waitMs((args.int("ms") ?: 800).coerceIn(200, 4000))
                    "shizuku_status" -> actions.shizukuStatus()
                    "ui_dump" -> actions.uiDump()
                    "tap" -> {
                        val x = args.int("x")
                        val y = args.int("y")
                        if (x == null || y == null) "错误：tap 需要 x 和 y。" else actions.tap(x, y)
                    }
                    "swipe" -> {
                        val x1 = args.int("x1")
                        val y1 = args.int("y1")
                        val x2 = args.int("x2")
                        val y2 = args.int("y2")
                        if (x1 == null || y1 == null || x2 == null || y2 == null) {
                            "错误：swipe 需要 x1 y1 x2 y2。"
                        } else {
                            actions.swipe(x1, y1, x2, y2)
                        }
                    }
                    "type_text" -> {
                        val text = args.string("text")
                        if (text.isBlank()) "错误：text 不能为空。" else actions.type(text)
                    }
                    "keyevent" -> {
                        val name = args.string("name")
                        if (name.isBlank()) "错误：name 不能为空。" else actions.key(name)
                    }
                    "shell" -> {
                        val command = args.string("command")
                        if (command.isBlank()) "错误：command 不能为空。" else actions.shell(command)
                    }
                    "finish" -> "任务已结束：${args.string("summary")}"
                    else -> "错误：未知 Tool ${call.function.name}"
                }
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (t: Throwable) {
            "错误：${t.message ?: t::class.java.simpleName}"
        }
    }
}

private fun parseArgs(raw: String): JsonObject {
    if (raw.isBlank()) return JsonObject(emptyMap())
    return runCatching {
        MuseJson.parseToJsonElement(raw) as? JsonObject ?: JsonObject(emptyMap())
    }.getOrDefault(JsonObject(emptyMap()))
}

private fun JsonObject.string(key: String): String =
    this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

private fun JsonObject.int(key: String): Int? {
    val primitive = this[key]?.jsonPrimitive ?: return null
    return primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
}

private fun JsonObject.scheduleChange(): ScheduleChange {
    fun field(name: String) = if (name in this) {
        requireNotNull(get(name)?.jsonPrimitive?.contentOrNull) { "$name 不能为空。" }
    } else null
    fun flag(name: String) = field(name)?.let {
        requireNotNull(it.lowercase().toBooleanStrictOrNull()) { "$name 必须为 true 或 false。" }
    }
    return ScheduleChange(
        title = field("title"), prompt = field("prompt"), mode = field("mode"),
        time = field("when"), repeat = field("repeat"), strategy = field("strategy"),
        wakeScreen = flag("wake_screen"), keepScreenOn = flag("keep_screen_on"),
        restoreScreen = flag("restore_screen"), notifyOnFinish = flag("notify_on_finish"),
        retryOnFailure = flag("retry_on_failure"), enabled = flag("enabled"),
        catchUpMinutes = field("catch_up_minutes")?.let {
            requireNotNull(it.toIntOrNull()?.takeIf { n -> n in listOf(-1, 0, 15, 30, 90) }) { "补跑设置无效。" }
        },
        waitMinutes = field("wait_minutes")?.let {
            requireNotNull(it.toIntOrNull()?.takeIf { n -> n in listOf(15, 30, 90) }) { "等待时长仅支持 15、30 或 90 分钟。" }
        },
    )
}

private fun clip(text: String): String =
    if (text.length <= TOOL_OUTPUT_LIMIT) text else text.take(TOOL_OUTPUT_LIMIT) + "\n…(已截断)"
