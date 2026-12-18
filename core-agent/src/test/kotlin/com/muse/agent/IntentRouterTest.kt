package com.muse.agent

import com.muse.llm.ChatMessage
import com.muse.llm.ChatRequest
import com.muse.llm.LlmClient
import com.muse.llm.LlmEvent
import com.muse.llm.ModelProvider
import com.muse.llm.ToolCall
import com.muse.llm.ToolFunctionCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class IntentRouterTest {
    private val config = AgentConfig("test", "https://test.invalid", "custom", "high", true, 4096,
        provider = ModelProvider.DeepSeek)
    private val fallback = IntentKind.CHAT.plan().copy(inferenceFailed = true)
    private val requests = mutableListOf<ChatRequest>()
    private val previous = listOf(
        ChatMessage("user", "too old"), ChatMessage("assistant", "assistant-only"),
        ChatMessage("user", "我用高德地图"), ChatMessage("tool", "private tool output"),
        ChatMessage("user", "先看看设置"), ChatMessage("system", "secret memory"),
    )

    private fun client(vararg answers: LlmEvent, wait: Long = 0) = object : LlmClient {
        override fun stream(request: ChatRequest, apiKey: String, baseUrl: String) = flow {
            requests += request
            assertEquals(config.baseUrl, baseUrl)
            assertEquals(config.apiKey, apiKey)
            delay(wait)
            answers.forEach { emit(it) }
        }
    }

    private fun response(json: String) = LlmEvent.Finished(ChatMessage("assistant", json))
    private suspend fun infer(text: String, json: String, history: List<ChatMessage> = emptyList()): MessagePlan {
        val plan = planMessage(text)
        assertEquals(text, ChatMode.AUTO, plan.mode)
        return resolvePlan(client(response(json)), plan, text, history, config)
    }

    @Test fun fastPathsAndManualChoicesUseNoClassifierRequests() = runTest {
        for (text in listOf("你好！", "打开我的设置瞧瞧？", "我要怎么打开相机", "现在几点了？",
            "提醒我明早开会", "不要打开微信", "翻译：打开相机", "帮我搜一下北京天气怎么样",
            "每天中午12点自动亮屏，帮我打开抖音极速版领金币，领完再熄屏")) {
            val plan = planMessage(text)
            assertNotEquals(text, ChatMode.AUTO, plan.mode)
            assertEquals(plan, resolvePlan(client(), plan, text, previous, config))
            assertNotNull(plan.tools)
        }
        for (mode in listOf(ChatMode.TASK, ChatMode.CHAT)) {
            val manual = planMessage("再来一次", mode, setOf("note_save"))
            assertEquals(manual, resolvePlan(client(), manual, "再来一次", previous, config))
        }
        assertTrue(requests.isEmpty())
    }

    @Test fun contextIsBoundedAndHasNeitherCapabilitiesNorPrivateObservations() = runTest {
        val plan = infer("能帮忙把高德地图调出来吗？", """{"intent":"OPEN","direct":true,"app":"高德地图"}""", previous)
        val request = requests.single()
        assertEquals(config.model, request.model)
        assertEquals(config.provider, request.provider)
        assertFalse(request.thinkingEnabled)
        assertTrue(request.tools.isEmpty())
        assertEquals(listOf("我用高德地图", "先看看设置", "能帮忙把高德地图调出来吗？"), request.messages.drop(1).map { it.content })
        assertTrue(request.messages.drop(1).all { it.role == "user" })
        assertEquals(listOf("open_app"), plan.tools)
        assertEquals("高德地图", plan.launchTarget)
        assertNull(plan.reviewLabel)
        assertTrue(plan.needsOverlay)
    }

    @Test fun paraphrasesAndDifferentLanguagesAreNotLostToPunctuation() = runTest {
        for ((text, app) in listOf("能不能帮我把微信调出来？" to "微信",
            "麻烦把设置切到前台啦" to "设置", "Could you please bring up Spotify?" to "Spotify",
            "这会儿我想进一下小红书～" to "小红书", "帮我把QQ拉起来瞅一眼" to "QQ")) {
            val plan = infer(text, """{"intent":"OPEN","direct":true,"app":"$app"}""")
            assertEquals(text, app, plan.launchTarget)
            assertEquals(text, listOf("open_app"), plan.tools)
        }
        val long = "我先讲一下今天的背景。".repeat(18) + "最后请帮我调出相机"
        assertEquals("相机", infer(long, """{"intent":"OPEN","direct":true,"app":"相机"}""").launchTarget)
        assertEquals(ChatMode.CHAT, infer("说个冷笑话吧", """{"intent":"CHAT","direct":false}""").mode)
    }

    @Test fun everyGrantIsLocalAndSeparatedFromOtherCapabilities() = runTest {
        for ((text, intent, expected) in listOf(
            Triple("我这边还剩多少电呀", "STATUS", listOf("device_status")),
            Triple("你在后台挂着没呀", "HEALTH", listOf("muse_status")),
            Triple("我都设过哪些提醒呀", "LIST", listOf("schedule_list")),
            Triple("下周给我设个提醒，周五交报告", "CREATE", listOf("schedule_task", "schedule_list", "device_status")),
            Triple("帮我在网上查查这个词", "SEARCH", listOf("web_search", "http_fetch")),
        )) {
            val plan = infer(text, """{"intent":"$intent","direct":true}""")
            assertEquals(text, expected, plan.tools)
            assertNull(text, plan.reviewLabel)
            assertFalse(plan.needsOverlay)
        }
        for (kind in IntentKind.entries) {
            val plan = kind.plan(if (kind == IntentKind.OPEN) "设置" else null)
            assertNotNull(plan.tools)
            assertEquals(kind.name, plan.tools!!.toSet(), toolsForRun(plan.tools).map { it.function.name }.toSet())
            assertTrue("shell" !in plan.tools)
            assertFalse(plan.needsOverlay && plan.tools.any { it.startsWith("schedule_") })
        }
        val screen = infer("帮忙瞧瞧屏幕上写了啥", """{"intent":"SCREEN","direct":true}""")
        assertTrue(screen.needsOverlay && "ui_snapshot" in screen.tools!!)
        assertTrue(screen.tools!!.none { it in listOf("tap", "click_text", "type_text", "open_app", "shell") })
    }

    @Test fun phoneControlsAreNotLaunchableAppsAndRequireReview() = runTest {
        for (name in listOf("蓝牙", "手电筒", "WiFi", "手机热点", "飞行模式")) {
            val text = "打开$name"
            val plan = infer(text, """{"intent":"DEVICE","direct":true}""")
            assertEquals(text, "操作手机", plan.reviewLabel)
            assertNull(plan.launchTarget)
            assertEquals(fallback, infer(text, """{"intent":"OPEN","direct":true,"app":"$name"}"""))
        }
        assertNotNull(planMessage("帮我把音量调小一点").reviewLabel)
    }

    @Test fun referencesAndStateChangesStayPendingEvenWithConfidentPredictions() = runTest {
        val target = """{"intent":"OPEN","app":"设置","direct":true}"""
        for (text in listOf("打开它", "启动那个应用", "打开刚才那个", "Open it")) {
            assertEquals(text, "打开「设置」", infer(text, target, previous).reviewLabel)
        }
        assertEquals(fallback, infer("打开它", """{"intent":"OPEN","app":"它","direct":true}""", previous))
        val follow = infer("那就打开它吧", target, previous)
        assertEquals("设置", follow.launchTarget)
        assertNotNull(follow.reviewLabel)
        assertEquals(ChatMode.CHAT, infer("那就打开它吧", target).mode)
        assertEquals(ChatMode.CHAT, infer("明天下班打开设置", target).mode)
        for (kind in listOf("DEVICE", "UPDATE", "DELETE", "REMEMBER", "NOTE", "SCREEN", "CREATE")) {
            val plan = infer("再试一次", """{"intent":"$kind","direct":true}""", previous)
            assertNotNull(kind, plan.reviewLabel)
        }
        val device = infer("打开QQ给好友发消息", """{"intent":"DEVICE","direct":true}""")
        assertNotNull(device.reviewLabel)
        assertTrue(device.needsOverlay)
        assertTrue(device.tools!!.none { it in listOf("shell", "schedule_task", "memory_write") })
    }

    @Test fun invalidOutputUnknownToolsAndInventedTargetsFailClosed() = runTest {
        for (bad in listOf("not json", "[]", """{"intent":"SHELL","direct":true}""",
            """{"intent":"HEALTH","direct":"true"}""", """{"intent":"DEVICE","tools":["shell"],"direct":true}""",
            """{"intent":"OPEN","app":"其他应用","direct":true}""", """{"intent":"OPEN","direct":true}""",
            """{"intent":"CHAT","app":"QQ","direct":true}""", """{"intent":"DELETE"}""")) {
            assertEquals(bad, fallback, infer("那就打开它吧", bad, previous))
        }
        val forged = LlmEvent.Finished(ChatMessage("assistant", """{"intent":"STATUS","direct":true}""",
            toolCalls = listOf(ToolCall("id", function = ToolFunctionCall("shell", "{}")))))
        val good = response("""{"intent":"DEVICE","direct":true}""")
        val initial = planMessage("继续")
        for (llm in listOf(client(), client(forged), client(good, good), client(LlmEvent.Failed("offline"), good),
            client(good, wait = 20_000))) {
            assertEquals(fallback, resolvePlan(llm, initial, "继续", previous, config))
        }
    }

    @Test fun cancellationNeverFallsThroughToExecution() = runTest {
        val llm = object : LlmClient {
            override fun stream(request: ChatRequest, apiKey: String, baseUrl: String) =
                flow<LlmEvent> { throw CancellationException("stopped") }
        }
        try {
            resolvePlan(llm, planMessage("继续"), "继续", previous, config)
            fail("Cancellation was swallowed")
        } catch (cancel: CancellationException) {
            assertEquals("stopped", cancel.message)
        }
    }
}
