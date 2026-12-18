package com.muse.app

import android.app.KeyguardManager
import android.os.Looper
import android.os.PowerManager
import androidx.lifecycle.viewModelScope
import com.muse.agent.ChatMode
import com.muse.llm.MuseJson
import com.muse.memory.ScheduleEntity
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = MuseApplication::class)
class ScheduledChatTest {
    private val app = RuntimeEnvironment.getApplication() as MuseApplication
    private val graph = app.graph
    private val offers = CopyOnWriteArrayList<Set<String>>()
    private lateinit var vm: ChatViewModel
    private val finish = """{"tool_calls":[{"id":"end","function":{"name":"finish","arguments":"{}"}}]}"""
    @Volatile private var fixedReply: String? = null
    private val state get() = vm.state.value

    @Before @Suppress("DEPRECATION")
    fun prepare() {
        shadowOf(app.getSystemService(PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(KeyguardManager::class.java)).apply {
            setIsDeviceLocked(false)
            setKeyguardLocked(false)
        }
        // Inspect the final JSON sent by the real client. No external network or API key.
        val offline = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("OK")
            if (req.method == "GET") return@addInterceptor response.code(404).body("".toResponseBody()).build()
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            val json = MuseJson.parseToJsonElement(body).jsonObject
            val tools = json["tools"]?.jsonArray.orEmpty().map {
                it.jsonObject.getValue("function").jsonObject.getValue("name").jsonPrimitive.content
            }.toSet()
            offers.add(tools)
            val last = json.getValue("messages").jsonArray.last().jsonObject
            val text = last.getValue("content").jsonPrimitive.content
            val delta = fixedReply ?: when {
                last["name"]?.jsonPrimitive?.content == "ui_status" -> finish
                last.getValue("role").jsonPrimitive.content == "tool" -> """{"content":"done"}"""
                text.startsWith("【定时任务") ->
                    """{"tool_calls":[{"id":"check","function":{"name":"ui_status","arguments":"{}"}}]}"""
                tools == setOf("muse_status") ->
                    """{"tool_calls":[{"id":"health","function":{"name":"muse_status","arguments":"{}"}}]}"""
                "open_app" in tools -> """{"tool_calls":[{"id":"app","function":{"name":"open_app","arguments":"{\"name\":\"计算器\"}"}}]}"""
                else -> """{"content":"当前无法使用手机工具"}"""
            }
            val stream = "data: {\"choices\":[{\"delta\":$delta}]}\n\ndata: [DONE]\n\n"
            response.code(200).body(stream.toResponseBody()).build()
        }.build()
        ReflectionHelpers.setField(graph.llm, "http", offline)
        ReflectionHelpers.setField(graph.updates, "lookup", offline)
        graph.settings.update { it.copy(apiKey = "test", baseUrl = "https://test.invalid") }
        vm = ChatViewModel(app)
        await { state.ready }
    }

    @After fun close() {
        if (::vm.isInitialized) vm.viewModelScope.cancel()
        graph.db.close()
    }

    private fun await(until: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (until()) return
            Thread.sleep(5)
        } while (System.nanoTime() < end)
        error("Timed out: ${state.error}, ${state.messages.lastOrNull()}")
    }

    private fun scheduledResult(expected: String = "已执行", mode: String = "task"): String {
        val now = System.currentTimeMillis()
        val job = ScheduleEntity("s123", "定时", "检查", mode, "once", 8, 30,
            now - 1000, true, 0, "", "", now - 60000, notifyOnFinish = false)
        runBlocking { graph.schedules.upsert(job) }
        val run = graph.scheduleHost.fire(job.id)
        await { run.isCompleted }
        assertFalse(graph.scheduleHost.mutex.isLocked)
        val done = runBlocking { graph.schedules.get(job.id)!! }
        assertEquals(expected, done.lastStatus)
        assertEquals(mode == "task", "open_app" in offers.first())
        return done.lastSessionId.also { assertTrue(it.isNotBlank()) }
    }

    private fun send(text: String, expectedError: String? = null): Set<String> {
        val index = offers.size
        vm.onInput(text)
        vm.send()
        await { !state.running }
        assertEquals(expectedError, state.error)
        assertTrue(state.messages.last().toString(), offers.size > index)
        return offers[index]
    }

    @Test fun afterFinishDirectCommandsWorkInOriginalScheduledAndNewChats() {
        val original = state.session!!.id
        val result = scheduledResult()
        assertEquals(original, state.session!!.id)
        fun checkCommand() {
            assertTrue("open_app" in send("打开计算器"))
            assertEquals("open_app", state.messages.last().tools.single().name)
        }
        checkCommand()
        vm.openSession(result)
        await { state.session?.id == result }
        checkCommand()
        vm.newSession()
        await { state.session?.id != result }
        checkCommand()
    }

    @Test fun checkingLockedScreenEligibilityDoesNotDisableTheNextAction() {
        val result = scheduledResult()
        vm.openSession(result)
        await { state.session?.id == result }
        val question = "看看能不能给手机设置调整，让我们能在手机熄屏后打开手机输入锁屏密码执行任务"
        assertEquals(setOf("muse_status"), send(question))
        val check = state.messages.last().tools.single()
        assertEquals("muse_status", check.name)
        assertTrue("secure_lock=" in check.result)
        assertTrue("open_app" in send("打开计算器"))
        vm.newSession()
        await { state.session?.id != result }
        assertEquals(setOf("muse_status"), send(question))
        assertTrue("open_app" in send("打开计算器"))
    }

    @Test fun textAloneNeverConfirmsDeviceExecutionOrCausesAnAutomaticRetry() {
        fixedReply = """{"content":"当前无法使用手机工具"}"""
        scheduledResult("失败：模型未调用操作工具")
        assertTrue("open_app" in send("打开计算器", "已提供工具，模型未执行操作。"))
        assertEquals(2, offers.size)
        assertTrue(send("你好").isEmpty())
        assertEquals(null, state.error)
    }

    @Test fun finishOnlyDoesNotCountAsADoneAction() {
        fixedReply = finish
        scheduledResult("失败：模型未调用操作工具")
        assertTrue("open_app" in send("打开计算器", "已提供工具，模型未执行操作。"))
    }

    @Test fun scheduledReplyDoesNotRestrictTheFollowingTurn() {
        fixedReply = """{"content":"done"}"""
        val result = scheduledResult(mode = "chat")
        assertTrue(offers.single().isEmpty())
        fixedReply = null
        vm.openSession(result)
        await { state.session?.id == result }
        assertTrue("open_app" in send("打开计算器"))
    }

    @Test fun returningFromReceiptKeepsEachChatsManualModesAndTools() {
        val original = state.session!!.id
        vm.setMode(ChatMode.TASK)
        val result = scheduledResult()
        vm.openSession(result)
        await { state.session?.id == result }
        assertEquals(ChatMode.AUTO, state.mode)
        vm.setMode(ChatMode.CHAT)
        vm.toggleExtraTool("memory_read")
        vm.openSession(original)
        await { state.session?.id == original }
        assertEquals(ChatMode.TASK, state.mode)
        assertTrue("open_app" in send("再试一下"))
        vm.openSession(result)
        await { state.session?.id == result }
        assertEquals(ChatMode.CHAT, state.mode)
        assertEquals(setOf("memory_read"), send("打开计算器"))
    }
}
