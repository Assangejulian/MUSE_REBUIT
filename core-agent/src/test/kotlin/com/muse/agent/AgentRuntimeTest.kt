package com.muse.agent

import com.muse.llm.ChatMessage
import com.muse.llm.ChatRequest
import com.muse.llm.LlmClient
import com.muse.llm.LlmEvent
import com.muse.llm.ToolCall
import com.muse.llm.ToolFunctionCall
import com.muse.agent.ScreenImage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptedLlm(
    private val scripts: MutableList<(List<ChatMessage>) -> ChatMessage>,
) : LlmClient {
    val seen = mutableListOf<List<ChatMessage>>()
    val offered = mutableListOf<List<String>>()

    override fun stream(request: ChatRequest, apiKey: String, baseUrl: String): Flow<LlmEvent> = flow {
        seen += request.messages
        offered.add(request.tools.orEmpty().map { it.function.name })
        val next = scripts.removeFirst()
        val message = next(request.messages)
        message.reasoningContent?.takeIf { it.isNotEmpty() }?.let {
            emit(LlmEvent.ReasoningDelta(it))
        }
        message.content?.takeIf { it.isNotEmpty() }?.let {
            emit(LlmEvent.ContentDelta(it))
        }
        emit(LlmEvent.Finished(message))
    }
}

class FakePorts : MemoryPort, NotePort, DevicePort, HttpPort, SearchPort, ActionPort {
    var memory = ""
    override suspend fun read(): String = memory
    override suspend fun write(op: String, text: String): String {
        memory = if (op == "replace") text else listOf(memory, text).filter { it.isNotBlank() }.joinToString("\n")
        return "ok"
    }
    override suspend fun save(title: String, body: String): String = "saved $title"
    override suspend fun status(): String = """{"battery":80}"""
    override suspend fun fetch(url: String): String = "fetched $url"
    override suspend fun search(query: String): String = "search:$query"
    override suspend fun openUrl(url: String): String = "open:$url"
    override suspend fun shareText(text: String): String = "share:$text"
    override suspend fun openApp(name: String, inspect: Boolean): String = "app:$name"
    override suspend fun shizukuStatus(): String = "shizuku=fake"
    override suspend fun shell(command: String): String = "shell:$command"
    override suspend fun uiDump(): String = "* 设置  [0,0][100,100]"
    override suspend fun tap(x: Int, y: Int): String = "tap $x $y"
    override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): String = "swipe"
    override suspend fun type(text: String): String = "type $text"
    override suspend fun key(name: String): String = "key $name"
    override suspend fun uiStatus(): String = "a11y=fake"
    override suspend fun uiSnapshot(): String = "* n1 OK [button] (100,200)"
    override suspend fun findNodes(query: String): String = "n1 $query"
    override suspend fun clickNode(id: String): String = "click $id"
    override suspend fun clickText(text: String): String = "clickText $text"
    override suspend fun scroll(direction: String): String = "scroll $direction"
    override suspend fun waitMs(ms: Int): String = "wait $ms"
    override suspend fun ocrScreen(): String = "ocr:ok"
    override suspend fun seeScreen(): ScreenImage = ScreenImage("", "see:ok")
    override suspend fun floatWindow(state: String): String = "float:$state"
    val writes = mutableListOf<Pair<String?, ScheduleChange>>()
    override suspend fun scheduleWrite(id: String?, change: ScheduleChange): String {
        writes += id to change
        return "saved"
    }
    override suspend fun scheduleList(): String = "(empty)"
    override suspend fun scheduleCancel(id: String): String = "cancel:$id"
    override suspend fun waitFor(text: String, pkg: String, minNodes: Int, ms: Int): String = "wait_for"
    var checks = 0
    override fun deviceHealth(): String {
        checks++
        return "health=ok"
    }
}

class AgentRuntimeTest {
    private val config = AgentConfig(
        apiKey = "test",
        baseUrl = "https://api.deepseek.com",
        model = "deepseek-v4-flash",
        reasoningEffort = "high",
        thinkingEnabled = true,
        maxTokens = 1024,
    )

    @Test
    fun previewKeepsQuestionsQuotedCommandsAndUncertainRequestsSafe() {
        for (text in listOf("怎么打开微信？", "请解释打开蓝牙的风险", "不要打开相机", "帮我写封邮件",
            "How do I open Settings?", "打开相机后会怎么样", "翻译：打开蓝牙", "打开地图可以吗")) {
            assertEquals(text, ChatMode.CHAT, planMessage(text).mode)
        }
        for (text in listOf("打开相机", "帮我打开微信", "请帮我把音量调低", "提醒我明早开会", "截屏", "open settings")) {
            assertEquals(text, ChatMode.TASK, planMessage(text).mode)
        }
        for (text in listOf("继续", "再来一次", "打开「相机」", "打开相机然后拍照", "看下这个")) {
            assertEquals(text, ChatMode.AUTO, planMessage(text).mode)
        }
        assertEquals(ChatMode.CHAT, planMessage("打开微信", ChatMode.CHAT).mode)
        assertEquals(ChatMode.TASK, planMessage("继续", ChatMode.TASK).mode)
    }

    private fun responseWith(vararg names: String) = ChatMessage(role = "assistant", content = "",
        toolCalls = names.mapIndexed { index, name ->
            ToolCall("id$index", function = ToolFunctionCall(name, """{"op":"append","text":"changed"}"""))
        })

    @Test fun screenGuardChecksEachCallEvenInABatch() = runTest {
        val llm = ScriptedLlm(mutableListOf({ responseWith("device_status", "memory_write") }))
        val ports = FakePorts()
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
        var calls = 0
        val blocked = runCatching {
            runtime.run(emptyList(), "test", config.copy(beforeTool = {
                if (++calls == 2) throw kotlinx.coroutines.CancellationException("locked")
            })).toList()
        }
        assertTrue(blocked.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertEquals(2, calls)
        assertEquals("", ports.memory)
    }

    @Test fun onlyTheFirstUnstartedRequestCanRetry() = runTest {
        suspend fun attempts(first: List<LlmEvent>, retry: Boolean = true): Int {
            var count = 0
            val llm = object : LlmClient {
                override fun stream(request: ChatRequest, apiKey: String, baseUrl: String): Flow<LlmEvent> = flow {
                    if (++count == 1) first.forEach { emit(it) } else emit(LlmEvent.Failed("temporary", 503))
                }
            }
            val ports = FakePorts()
            AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
                .run(emptyList(), "test", config.copy(retryOnFailure = retry)).toList()
            return count
        }
        val offline = LlmEvent.Failed("offline", retryable = true)
        assertEquals(2, attempts(listOf(offline)))
        assertEquals(1, attempts(listOf(offline), retry = false))
        assertEquals(1, attempts(listOf(LlmEvent.Failed("invalid", 401))))
        assertEquals(1, attempts(listOf(LlmEvent.ContentDelta("partial"), offline)))
        assertEquals(2, attempts(listOf(LlmEvent.Finished(responseWith("memory_write")))))
    }

    @Test
    fun simpleRequestsStayInMuseAndUseOnlyTheNeededTools() {
        assertEquals(listOf("device_status"), planMessage("我的手机电量还剩多少？").tools)
        assertEquals(listOf("device_status"), planMessage("现在几点了？").tools)
        assertEquals(listOf("memory_write"), planMessage("记住我的偏好").tools)
        assertEquals(listOf("note_save"), planMessage("帮我保存笔记明天开会").tools)
        assertFalse(planMessage("帮我搜索附近的景点").needsOverlay)
        assertTrue(planMessage("打开相机").needsOverlay)
        assertEquals(listOf("memory_read"), planMessage("打开相机", ChatMode.CHAT, setOf("memory_read")).tools)
        assertTrue(planMessage("禁止打开相机").tools.orEmpty().isEmpty())
    }

    @Test fun explicitAutomationChecksNeverOfferDeviceControl() {
        for (text in listOf("检查一下 Muse 的运行环境", "我现在能不能自动亮屏？", "常驻模式还在运行吗？",
            "帮我检查一下精确闹钟权限", "Muse 开机自启成功了吗", "无障碍服务有没有连接", "重启后有没有自动恢复常驻？")) {
            val plan = planMessage(text)
            assertEquals(text, listOf("muse_status"), plan.tools)
            assertFalse(plan.needsOverlay)
        }
        for (text in listOf("你能做什么？", "Muse 有哪些功能", "不要检查运行环境", "常驻模式耗电怎么样？", "翻译：检查后台权限")) {
            assertEquals(text, ChatMode.CHAT, planMessage(text).mode)
            assertTrue(planMessage(text).tools.orEmpty().isEmpty())
        }
        assertTrue(planMessage("检查自动化权限", ChatMode.CHAT).tools.orEmpty().isEmpty())
        assertFalse("muse_status" in planMessage("每天中午12点自动亮屏打开相机").tools.orEmpty())
    }

    @Test fun conversationalLaunchRequestsDoNotTurnQuestionsIntoActions() {
        for (text in listOf("打开我的设置瞧瞧？", "打开我的设置瞧瞧?", "请帮我打开系统设置看看？",
            "打开手机设置？", "打开设置", "打开相机看一下？", "帮我打开QQ瞅瞅？")) {
            val plan = planMessage(text)
            assertEquals(text, listOf("open_app"), plan.tools)
            assertTrue(text, plan.needsOverlay)
            assertEquals(text, emptyList<String>(), planMessage(text, ChatMode.CHAT).tools)
        }
        for (text in listOf("能不能打开手机设置？", "打开相机然后拍照？", "打开设置再发消息？",
            "打开「设置」瞧瞧？", "打开相机拍照？")) {
            assertEquals(text, ChatMode.AUTO, planMessage(text).mode)
            assertTrue(planMessage(text).tools.orEmpty().isEmpty())
        }
        for (text in listOf("打开地图可以吗", "怎么打开设置？", "打开我的设置安全吗？",
            "不要打开我的设置瞧瞧？", "打开设置会怎样？", "打开设置为什么失败？",
            "打开相机了吗？", "翻译：打开我的设置瞧瞧？",
            "打开设置后会怎样？", "打开设置看看有没有风险？")) {
            assertEquals(text, ChatMode.CHAT, planMessage(text).mode)
        }
    }

    @Test fun launchScopeRejectsWrongTargetsExtraCallsAndMixedBatches() = runTest {
        val text = "打开我的设置瞧瞧？"
        val plan = planMessage(text)
        assertEquals("设置", plan.launchTarget)
        fun open(name: String) = ToolCall("id", function = ToolFunctionCall("open_app", """{"name":"$name"}"""))
        for (calls in listOf(listOf(open("其他应用")), listOf(open("设置"), open("设置")),
            listOf(open("设置"), ToolCall("tap", function = ToolFunctionCall("tap", "{}"))))) {
            val ports = FakePorts()
            val llm = ScriptedLlm(mutableListOf({ ChatMessage(role = "assistant", toolCalls = calls) }))
            val events = AgentRuntime(llm, ports, ports, ports, ports, ports, ports).run(emptyList(), text,
                config.copy(toolNames = plan.tools, launchTarget = plan.launchTarget)).toList()
            assertEquals(listOf("open_app"), llm.offered.single())
            assertTrue(events.last() is AgentEvent.Failed)
            assertTrue(events.none { it is AgentEvent.ToolStarted || it is AgentEvent.TurnMessage })
        }
    }

    @Test fun wakeFeasibilityIsReadOnlyAndDoesNotCaptureUnrelatedChat() {
        assertEquals(ChatMode.AUTO, planMessage("打开QQ给好友发消息").mode)
        for (text in listOf(
            "看看能不能给手机设置调整，让我们能在手机熄屏后打开手机输入锁屏密码执行任务",
            "看看我手机息屏了能不能自动亮屏跑任务？", "有锁屏密码能自动解锁执行任务吗？",
            "帮我看看能否调整系统设置，熄屏后自动唤醒手机执行定时任务",
        )) {
            assertEquals(text, listOf("muse_status"), planMessage(text).tools)
            assertFalse(planMessage(text).needsOverlay)
            assertEquals(emptyList<String>(), planMessage(text, ChatMode.CHAT).tools)
        }
        for (text in listOf("如何修改锁屏密码？", "熄屏后能不能听歌", "不要检查熄屏后能不能自动执行任务",
            "翻译：看看熄屏后能不能执行任务", "自动亮屏耗电吗？", "帮我写一个熄屏后能否自动亮屏的例子")) {
            assertEquals(text, emptyList<String>(), planMessage(text).tools)
        }
    }

    @Test fun appKnowledgeAndStatusRespectPerTurnScope() = runTest {
        val ports = FakePorts()
        val llm = ScriptedLlm(MutableList(4) { { ChatMessage(role = "assistant", content = "done") } })
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
        for (text in listOf("你能做什么？", "检查自动化权限", "每天中午12点自动亮屏打开相机", "你好")) {
            runtime.run(emptyList(), text, config.copy(toolNames = planMessage(text).tools)).toList()
        }
        assertEquals(2, ports.checks)
        assertEquals(4, llm.seen.size)
        llm.seen.forEachIndexed { index, messages ->
            assertTrue(messages.first().content.orEmpty().contains("自动化运行保障"))
            assertEquals(index == 1 || index == 2, messages.any { it.role == "system" && "health=ok" in it.content.orEmpty() })
        }
        assertTrue(llm.offered.first().isEmpty())
        assertEquals(listOf("muse_status"), llm.offered[1])
        assertTrue(llm.offered.last().isEmpty())
    }

    @Test fun readOnlyCheckCannotEscalateToOpeningAnApp() = runTest {
        val ports = FakePorts()
        val llm = ScriptedLlm(mutableListOf({ responseWith("muse_status") }, { responseWith("open_app") }))
        val events = AgentRuntime(llm, ports, ports, ports, ports, ports, ports).run(emptyList(),
            "检查后台权限", config.copy(toolNames = listOf("muse_status"))).toList()
        assertEquals(listOf("muse_status"), events.filterIsInstance<AgentEvent.ToolStarted>().map { it.name })
        assertEquals("health=ok", events.filterIsInstance<AgentEvent.ToolFinished>().single().result)
        assertTrue(events.last() is AgentEvent.Failed)
    }

    @Test fun autoScheduleCommandsOnlyOfferRelevantTools() {
        val create = listOf("schedule_task", "schedule_list", "device_status")
        assertEquals(create, planMessage("每天中午12点自动亮屏，帮我打开抖音极速版领金币，领完再熄屏").tools)
        assertEquals(create, planMessage("每天中午 12 点自动亮屏，帮我打开抖音极速版领金币，领完再熄屏。有密码就等我解锁，最多等 30 分钟，完成后通知我").tools)
        assertEquals(create, planMessage("每天中午12点打开相机，失败后重试一次，完成后不要通知").tools)
        for (text in listOf("暂停领金币任务", "帮我把领金币定时任务改到12:30", "恢复定时任务「领金币」", "修改定时任务，失败重试")) {
            assertEquals(text, listOf("schedule_list", "schedule_update"), planMessage(text).tools)
        }
        assertEquals(listOf("schedule_list", "schedule_cancel"), planMessage("删除领金币定时任务").tools)
        assertEquals(listOf("schedule_list"), planMessage("查看我的定时任务").tools)
        for (text in listOf("怎么暂停领金币任务", "不要删除定时任务", "暂停定时任务可以吗", "每天12点不要打开相机", "每天12点不要提醒我", "取消暂停定时任务", "删除定时任务失败了")) {
            assertEquals(text, ChatMode.CHAT, planMessage(text).mode)
        }
    }

    @Test fun scheduleDefinitionsExposeEverySettingForCreationAndEditing() {
        val fields = setOf("title", "prompt", "when", "repeat", "mode", "strategy", "notify_on_finish",
            "retry_on_failure", "wake_screen", "keep_screen_on", "restore_screen", "wait_minutes", "enabled", "catch_up_minutes")
        val schemas = museToolDefinitions().associate { it.function.name to it.function.parameters }
        val create = schemas.getValue("schedule_task")
        val update = schemas.getValue("schedule_update")
        assertEquals(fields, create.properties.keys)
        assertEquals(fields + "id", update.properties.keys)
        assertEquals(listOf("id"), update.required)
        assertEquals(create.properties, update.properties.filterKeys { it != "id" })
    }

    @Test fun scheduleToolsCarryExplicitFalseAndPreserveOmittedFields() = runTest {
        val ports = FakePorts()
        fun call(name: String, json: String) = ChatMessage(role = "assistant",
            toolCalls = listOf(ToolCall(id = "call", function = ToolFunctionCall(name, json))))
        val llm = ScriptedLlm(mutableListOf(
            { call("schedule_task", """{"title":"a","prompt":"b","when":"12:00","mode":"task","repeat":"daily","strategy":"now","wake_screen":true,"restore_screen":false,"keep_screen_on":false,"notify_on_finish":false,"retry_on_failure":true,"wait_minutes":30,"enabled":false}""") },
            { call("schedule_update", """{"id":"s12345678","enabled":true,"catch_up_minutes":0}""") },
            { call("schedule_update", """{"enabled":false}""") },
            { call("schedule_update", """{"id":"s12345678","wait_minutes":60}""") },
            { call("schedule_update", """{"id":"s12345678","wake_screen":"maybe"}""") },
            { ChatMessage(role = "assistant", content = "done") },
        ))
        val events = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
            .run(emptyList(), "schedule", config.copy(toolNames = listOf("schedule_task", "schedule_update"))).toList()
        assertEquals(3, events.filterIsInstance<AgentEvent.ToolFinished>().count { !it.ok })
        assertEquals(2, ports.writes.size)
        assertEquals(null to ScheduleChange("a", "b", "task", "12:00", "daily", "now",
            wakeScreen = true, keepScreenOn = false, restoreScreen = false, waitMinutes = 30,
            notifyOnFinish = false, retryOnFailure = true, enabled = false), ports.writes.first())
        assertEquals("s12345678" to ScheduleChange(enabled = true, catchUpMinutes = 0), ports.writes.last())
        assertTrue(llm.seen.first().first().content.orEmpty().contains("wake_screen=true"))
    }

    @Test
    fun rejectsUnlistedToolsBeforeAnyActionInTheBatch() = runTest {
        for (scope in listOf(emptyList(), listOf("memory_write"))) {
            val ports = FakePorts()
            val llm = ScriptedLlm(mutableListOf({ responseWith("memory_write", "open_app") }))
            val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
            val events = runtime.run(emptyList(), "hi", config.copy(toolNames = scope)).toList()
            assertEquals(scope, llm.offered.single())
            assertTrue(events.last() is AgentEvent.Failed)
            assertTrue(events.none { it is AgentEvent.ToolStarted || it is AgentEvent.TurnMessage })
            assertEquals("", ports.memory)
        }
    }

    @Test
    fun pauseDuringInferenceBlocksTheNextToolUntilResume() = runTest {
        val ports = FakePorts()
        val pause = kotlinx.coroutines.flow.MutableStateFlow(false)
        val llm = ScriptedLlm(mutableListOf({
            pause.value = true
            responseWith("memory_write")
        }, { ChatMessage(role = "assistant", content = "done") }))
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
        runtime.run(emptyList(), "save", config.copy(paused = pause)).collect { event ->
            if (event is AgentEvent.TurnMessage && event.message.toolCalls != null) {
                assertTrue(pause.value)
                assertEquals("", ports.memory)
                pause.value = false
            }
        }
        assertEquals("changed", ports.memory)
    }

    @Test
    fun toolThenAnswerEchoesReasoning() = runTest {
        val ports = FakePorts()
        val llm = ScriptedLlm(
            mutableListOf(
                {
                    ChatMessage(
                        role = "assistant",
                        content = "",
                        reasoningContent = "先查电量",
                        toolCalls = listOf(
                            ToolCall("call_1", function = ToolFunctionCall("device_status", "{}")),
                        ),
                    )
                },
                { incoming ->
                    val lastAssistant = incoming.last { it.role == "assistant" }
                    assertEquals("先查电量", lastAssistant.reasoningContent)
                    assertTrue(lastAssistant.toolCalls != null)
                    ChatMessage(role = "assistant", content = "电量大约 80%。")
                },
            ),
        )
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
        val events = runtime.run(emptyList(), "电量多少", config).toList()
        assertTrue(events.any { it is AgentEvent.ToolStarted && it.name == "device_status" })
        val done = events.last() as AgentEvent.Completed
        assertEquals("电量大约 80%。", done.assistant.content)
    }

    @Test
    fun toolCapPersistsAssistantAndToolTurns() = runTest {
        val ports = FakePorts()
        val llm = ScriptedLlm(
            mutableListOf(
                {
                    ChatMessage(
                        role = "assistant",
                        reasoningContent = "先打开应用",
                        toolCalls = listOf(
                            ToolCall("c1", function = ToolFunctionCall("open_app", """{"name":"x"}""")),
                        ),
                    )
                },
            ),
        )
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports, maxRounds = 1)
        val events = runtime.run(emptyList(), "打开应用", config).toList()
        val turns = events.filterIsInstance<AgentEvent.TurnMessage>().map { it.message }
        assertTrue(turns.any { it.role == "assistant" && it.toolCalls != null })
        assertTrue(turns.any { it.role == "tool" && it.name == "open_app" })
        assertTrue(turns.any { it.role == "assistant" && it.content.orEmpty().contains("上限") })
        assertTrue(events.last() is AgentEvent.Failed)
    }

    @Test
    fun followUpSeesPriorToolTrace() = runTest {
        val ports = FakePorts()
        val prior = listOf(
            ChatMessage(role = "user", content = "打开应用"),
            ChatMessage(
                role = "assistant",
                reasoningContent = "先开应用",
                toolCalls = listOf(
                    ToolCall("c1", function = ToolFunctionCall("open_app", """{"name":"x"}""")),
                ),
            ),
            ChatMessage(role = "tool", content = "已打开 app.example", toolCallId = "c1", name = "open_app"),
            ChatMessage(role = "assistant", content = "本轮 Tool 次数已达上限（16）。"),
        )
        val llm = ScriptedLlm(
            mutableListOf({ incoming ->
                assertTrue(incoming.any { it.role == "tool" && it.content?.contains("app.example") == true })
                assertTrue(incoming.any { it.reasoningContent == "先开应用" })
                ChatMessage(role = "assistant", content = "上次已经打开了。")
            }),
        )
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
        val events = runtime.run(prior, "刚才卡在哪", config).toList()
        val done = events.last() as AgentEvent.Completed
        assertEquals("上次已经打开了。", done.assistant.content)
    }

    @Test
    fun stopsRepeatingSameTool() = runTest {
        val ports = FakePorts()
        val llm = ScriptedLlm(
            MutableList(4) {
                {
                    ChatMessage(
                        role = "assistant",
                        reasoningContent = "再试一次",
                        toolCalls = listOf(
                            ToolCall("c$it", function = ToolFunctionCall("device_status", "{}")),
                        ),
                    )
                }
            },
        )
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports)
        val events = runtime.run(emptyList(), "电量", config).toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertTrue(finished.any { it.result.contains("3 次") })
    }

    @Test
    fun observeToolsAreNotRepeatBlocked() = runTest {
        val ports = FakePorts()
        val llm = ScriptedLlm(
            mutableListOf(
                {
                    ChatMessage(
                        role = "assistant",
                        toolCalls = listOf(ToolCall("s0", function = ToolFunctionCall("ui_snapshot", "{}"))),
                    )
                },
                {
                    ChatMessage(
                        role = "assistant",
                        toolCalls = listOf(ToolCall("s1", function = ToolFunctionCall("ui_snapshot", "{}"))),
                    )
                },
                {
                    ChatMessage(
                        role = "assistant",
                        toolCalls = listOf(ToolCall("s2", function = ToolFunctionCall("ui_snapshot", "{}"))),
                    )
                },
                {
                    ChatMessage(
                        role = "assistant",
                        toolCalls = listOf(ToolCall("s3", function = ToolFunctionCall("ui_snapshot", "{}"))),
                    )
                },
                { ChatMessage(role = "assistant", content = "看到了") },
            ),
        )
        val runtime = AgentRuntime(llm, ports, ports, ports, ports, ports, ports, maxRounds = 8)
        val events = runtime.run(emptyList(), "看屏幕", config).toList()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>()
        assertTrue(finished.none { it.result.contains("3 次") })
        assertEquals(4, finished.count { it.name == "ui_snapshot" })
    }

    @Test
    fun htmlToTextStripsTags() {
        val text = htmlToText("<html><head><style>p{}</style></head><body><h1>Hi</h1><p>A&nbsp;B</p></body></html>")
        assertEquals("Hi\n A B", text)
    }

    @Test
    fun parsesDuckDuckGoResults() {
        val html = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fdeepseek.com">DeepSeek</a>
            <a class="result__snippet" href="x">Official V4 Pro is out</a>
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Farxiv.org%2Fabs%2F1">Paper</a>
            <a class="result__snippet" href="x">Million-token context</a>
        """.trimIndent()
        val hits = parseDuckDuckGoHtml(html, 5)
        assertEquals(2, hits.size)
        assertEquals("https://deepseek.com", hits[0].url)
        assertEquals("DeepSeek", hits[0].title)
        assertTrue(hits[0].snippet.contains("V4"))
    }

    @Test
    fun chatModeSendsNoTools() {
        assertTrue(toolsForRun(emptyList()).isEmpty())
        assertEquals(museToolDefinitions().size, toolsForRun(null).size)
        assertEquals(listOf("web_search"), toolsForRun(listOf("web_search")).map { it.function.name })
    }

    @Test
    fun searchToolIsRegistered() {
        val names = museToolDefinitions().map { it.function.name }
        assertTrue(names.contains("web_search"))
        assertTrue(names.contains("open_app"))
        assertTrue(names.contains("ui_dump"))
        assertTrue(names.contains("tap"))
        assertTrue(names.contains("shell"))
        assertTrue(names.contains("ui_snapshot"))
        assertTrue(names.contains("ocr_screen"))
        assertTrue(names.contains("float_window"))
        assertTrue(names.contains("schedule_task"))
        assertTrue(names.contains("schedule_list"))
        assertTrue(names.contains("schedule_cancel"))
        assertTrue(names.contains("wait_for"))
        assertTrue(names.contains("click_node"))
        assertTrue(names.contains("click_text"))
    }

    @Test
    fun uiSafetyUsesCallerPatternsOnly() {
        val snap = UiSnapshot(
            pkg = "app.example",
            title = "Confirm",
            source = "a11y",
            nodes = listOf(
                UiNode("n1", "Pay now", "", "", "Button", true, false, false, false, true, 1, 1, 0, 0, 2, 2),
            ),
        )
        assertEquals(null, UiSafety.blockReason(snap, emptyList()))
        assertTrue(UiSafety.blockReason(snap, listOf("Pay now"))!!.contains("Pay now"))
    }

    @Test
    fun formatSnapshotRanksClickable() {
        val snap = UiSnapshot(
            "pkg", "title", "a11y",
            listOf(
                UiNode("n1", "说明文字", "", "", "TextView", false, false, false, false, true, 1, 1, 0, 0, 2, 2),
                UiNode("n2", "Continue", "", "", "Button", true, false, false, false, true, 10, 10, 0, 0, 20, 20),
            ),
        )
        val text = formatSnapshot(snap)
        assertTrue(text.indexOf("n2") < text.indexOf("n1"))
        assertTrue(findInSnapshot(snap, "Continue").single().id == "n2")
    }

    @Test
    fun shellPolicyBlocksDanger() {
        assertTrue(ShellPolicy.denyReason("rm -rf /") != null)
        assertTrue(ShellPolicy.denyReason("pm uninstall com.android.settings") != null)
        assertTrue(ShellPolicy.denyReason("curl http://x") != null)
        assertEquals(null, ShellPolicy.denyReason("dumpsys activity top"))
        assertEquals(null, ShellPolicy.denyReason("input tap 100 200"))
        assertEquals(null, ShellPolicy.denyReason("uiautomator dump /data/local/tmp/x.xml"))
        assertEquals(
            null,
            ShellPolicy.denyReason("uiautomator dump /data/local/tmp/muse_ui.xml; cat /data/local/tmp/muse_ui.xml"),
        )
        assertTrue(ShellPolicy.denyReason("uiautomator dump /x >/dev/null 2>&1") != null)
    }

    @Test
    fun formatOcrKeepsCenters() {
        val text = formatOcrHits(
            listOf(OcrHit("热搜", 120, 340), OcrHit("登录", 540, 80)),
            "a11y",
        )
        assertTrue(text.contains("热搜 (120,340)"))
        assertTrue(text.contains("source=a11y"))
    }

    @Test
    fun sameScreenComparesPkgTitleAndLabels() {
        val node = UiNode("n1", "热搜", "", "", "TextView", true, false, false, false, true, 1, 1, 0, 0, 2, 2)
        val a = UiSnapshot("app.example", "Home", "a11y", listOf(node))
        val b = a.copy()
        val c = a.copy(title = "Search")
        assertTrue(sameScreen(a, b))
        assertTrue(!sameScreen(a, c))
    }

    @Test
    fun compactDumpKeepsClickable() {
        val xml = """
            <hierarchy>
              <node text="设置" clickable="true" bounds="[10,20][80,60]" class="android.widget.TextView"/>
              <node text="" clickable="false" bounds="[0,0][1,1]" class="android.view.View"/>
            </hierarchy>
        """.trimIndent()
        val compact = compactUiDump(xml)
        assertTrue(compact.contains("设置"))
        assertTrue(compact.contains("*"))
    }

    @Test
    fun blocksSearchResultPages() {
        assertTrue(isSearchResultsPage("https://www.google.com/search?q=muse"))
        assertTrue(isSearchResultsPage("https://www.baidu.com/s?wd=muse"))
        assertFalse(isSearchResultsPage("https://deepseek.com/blog"))
    }

    @Test
    fun urlGuardBlocksPrivate() {
        try {
            UrlGuard.validate("http://example.com")
            throw AssertionError("expected block")
        } catch (e: UrlBlocked) {
            assertTrue(e.message!!.contains("https"))
        }
        try {
            UrlGuard.validate("https://localhost/secret")
            throw AssertionError("expected block")
        } catch (e: UrlBlocked) {
            assertTrue(e.message!!.contains("localhost"))
        }
        try {
            UrlGuard.validate("https://192.168.1.1/admin")
            throw AssertionError("expected block")
        } catch (e: UrlBlocked) {
            assertTrue(e.message!!.contains("私网"))
        }
        UrlGuard.validate("https://www.baidu.com")
        UrlGuard.validate("https://www.jiqizhixin.com/articles/1")
    }

    @Test
    fun parsesBingAndBaidu() {
        val bing = parseBingHtml(
            """<h2><a href="https://deepseek.com/blog">DeepSeek V4</a></h2>
               <h2><a href="https://www.bing.com/ck/a">junk</a></h2>""",
            5,
        )
        assertEquals(1, bing.size)
        assertEquals("https://deepseek.com/blog", bing[0].url)
        val baidu = parseBaiduHtml(
            """<div class="result" mu="https://www.jiqizhixin.com/articles/v4"><h3><a>机器之心</a></h3></div>""",
            5,
        )
        assertEquals("https://www.jiqizhixin.com/articles/v4", baidu[0].url)
        assertEquals("机器之心", baidu[0].title)
    }
}
