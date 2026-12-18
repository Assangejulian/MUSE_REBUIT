package com.muse.app

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.muse.agent.ChatMode
import com.muse.app.ui.AutomationScreen
import com.muse.app.ui.ChatScreen
import com.muse.app.ui.ScheduleScreen
import com.muse.memory.ScheduleEntity
import com.muse.app.ui.SettingsScreen
import com.muse.app.update.UpdateState
import com.muse.design.MuseTheme
import com.muse.design.MuseThemeMode
import com.muse.memory.MuseSettings
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = Application::class, qualifiers = "zh-rCN-w384dp-h854dp-port-notnight-xhdpi")
class MuseUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun draw(name: String, view: View) {
        val directory = System.getenv("MUSE_CAPTURES")?.let(::File) ?: return
        directory.mkdirs()
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        compose.activityRule.scenario.onActivity { draw(name, it.window.decorView) }
    }

    @Test fun newDeviceTasksDefaultToUnlockAndRemindersHideModelControls() {
        var saved: ScheduleOptions? = null
        compose.setContent {
            MuseTheme(mode = MuseThemeMode.ClaudeLight) {
                ScheduleScreen(emptyList(), true, {}, {}, onSave = { _, _, _, _, _, _, options ->
                    saved = options
                    "OK"
                }, onOpenResult = {}, onToggle = { _, _ -> }, onDelete = {})
            }
        }
        compose.onNodeWithText("新建").performClick()
        compose.onNodeWithText("到点立即执行").assertIsSelected()
        compose.onNodeWithText("操作手机").performClick()
        compose.onNodeWithText("解锁后执行").assertIsSelected()
        compose.onAllNodes(hasSetTextAction())[1].performTextInput("打开相机")
        capture("schedule-unlock")
        compose.onNodeWithText("到点立即执行").performScrollTo().performClick()
        compose.onNodeWithText("完成后恢复原屏幕状态").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("最长等待解锁").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("30 分钟").performScrollTo().performClick()
        capture("schedule-wake")
        compose.onNodeWithText("到点自动亮屏").performScrollTo().performClick()
        compose.onNodeWithText("完成后恢复原屏幕状态").assertDoesNotExist()
        compose.onNodeWithText("仅提醒").performScrollTo().performClick()
        compose.onNodeWithText("操作手机").assertDoesNotExist()
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
        assertEquals(com.muse.memory.ScheduleStrategy.REMIND, saved?.strategy)
    }

    @Test fun editingWakeOptionsPersistsChoices() {
        val sample = ScheduleEntity("wake", "检查", "打开计算器", "task", "daily",
            12, 0, 1800000000000, true, 0, "", "", 1797553800000,
            strategy = com.muse.memory.ScheduleStrategy.NOW, wakeScreen = true)
        var saved: ScheduleOptions? = null
        compose.setContent {
            MuseTheme(mode = MuseThemeMode.ClaudeDark) {
                ScheduleScreen(listOf(sample), true, {}, {}, onSave = { _, _, _, _, _, _, options ->
                    saved = options
                    "OK"
                }, onOpenResult = {}, onToggle = { _, _ -> }, onDelete = {})
            }
        }
        compose.onNodeWithText("检查").performClick()
        compose.onNodeWithText("执行时保持亮屏").performScrollTo().performClick()
        compose.onNodeWithText("完成后恢复原屏幕状态").performScrollTo().performClick()
        compose.onNodeWithText("15 分钟").performScrollTo().performClick()
        compose.onNodeWithText("错过任务时").performScrollTo().performClick()
        compose.onNodeWithText("不补跑").performClick()
        capture("schedule-wake-dark")
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
        val result = checkNotNull(saved)
        assertTrue(result.wakeScreen)
        assertFalse(result.restoreScreen || result.keepScreenOn)
        assertEquals(15, result.waitMinutes)
        assertEquals(0, result.catchUpMinutes)
    }

    @Test fun automationPageRunsAndCancelsProbeAndManagesLocalHistory() {
        val app = compose.activity.application
        val guard = AutomationGuard(app, ScheduleAlarms(app))
        val theme = mutableStateOf(MuseThemeMode.ClaudeLight)
        guard.onBoot()
        compose.setContent {
            MuseTheme(mode = theme.value) { AutomationScreen(guard, emptyList()) {} }
        }
        compose.onNodeWithText("自动化运行保障").assertIsDisplayed()
        compose.onNodeWithText("开始 1 分钟自检").assertIsDisplayed()
        compose.onNodeWithText("本次已收到开机广播").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("开始 1 分钟自检").performScrollTo()
        capture("automation-light")
        compose.onNodeWithText("开始 1 分钟自检").performClick()
        compose.onNodeWithText("取消自检").assertIsDisplayed()
        assertTrue(guard.state.value.probe.pending)
        compose.runOnIdle { theme.value = MuseThemeMode.ClaudeDark }
        capture("automation-dark")
        compose.onNodeWithText("取消自检").performClick()
        compose.onNodeWithText("再测一次").assertIsDisplayed()
        assertFalse(guard.state.value.probe.pending)
        compose.onNodeWithText("错过任务时").performClick()
        compose.onNodeWithText("15 分钟内补跑").performClick()
        assertEquals(15, guard.state.value.catchUpMinutes)
        compose.onNodeWithText("常驻模式").performClick()
        assertTrue(guard.state.value.residentEnabled)
        compose.onNodeWithText("常驻模式").performClick()
        assertFalse(guard.state.value.residentEnabled)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("全部记录", substring = true))
        compose.onNodeWithText("全部记录", substring = true).performClick()
        compose.onNodeWithText("自检已取消").assertIsDisplayed()
        capture("automation-log")
        compose.onNodeWithText("清空").performClick()
        assertTrue(guard.state.value.events.isNotEmpty())
        compose.onNodeWithText("清空记录").performClick()
        compose.onNodeWithText("暂无记录").assertIsDisplayed()
    }

    @Test fun scheduledTasksCanBeEditedAndResultsOpened() {
        val sample = ScheduleEntity("abc", "早间简报", "列出今天的三个重点", "chat", "weekdays",
            8, 30, 1800000000000, true, 1797553800000, "已执行", "thread1", 1797553800000)
        var saved = ""
        var opened = ""
        var deleted = ""
        val theme = mutableStateOf(MuseThemeMode.ClaudeLight)
        compose.setContent {
            MuseTheme(mode = theme.value) {
                ScheduleScreen(
                    listOf(sample, sample.copy(id = "def", title = "打开相机", mode = "task",
                        repeat = "daily", hour = 17, enabled = false, lastRunAt = 0, lastStatus = "", lastSessionId = "")),
                    true, {}, {}, onSave = { id, _, _, mode, time, repeat, options ->
                        saved = "$id $mode $time $repeat ${options.strategy}"
                        "OK"
                    }, onOpenResult = { opened = it }, onToggle = { _, _ -> }, onDelete = { deleted = it },
                )
            }
        }
        compose.onNodeWithText("08:30").assertIsDisplayed()
        capture("schedules")
        compose.onNodeWithText("查看结果").performClick()
        assertEquals("thread1", opened)
        compose.onNodeWithText("早间简报").performClick()
        compose.onNodeWithText("编辑定时任务").assertIsDisplayed()
        compose.runOnIdle { theme.value = MuseThemeMode.ClaudeDark }
        compose.onNodeWithText("解锁后执行").performClick()
        capture("schedule-editor")
        compose.onNodeWithText("每天").performClick()
        compose.onNodeWithText("保存").performClick()
        compose.waitForIdle()
        assertEquals("abc chat 08:30 daily UNLOCK", saved)
        compose.onNodeWithText("新建").performClick()
        compose.onNodeWithText("一次").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("早间简报").performClick()
        compose.onNodeWithText("删除任务").performScrollTo().performClick()
        assertEquals("", deleted)
        compose.onNodeWithText("删除").performClick()
        compose.waitForIdle()
        assertEquals("abc", deleted)
    }

    @Test fun chatCardUpdatesAndDeletesTheSavedJob() {
        val sample = ScheduleEntity("s12345678", "抖音极速版领金币", "打开抖音极速版，领取金币。", "task", "daily",
            12, 0, 1800000000000, true, 0, "", "", 1797553800000,
            strategy = com.muse.memory.ScheduleStrategy.NOW, wakeScreen = true, waitMinutes = 30)
        val result = UiTool("schedule_task", "{}", "已写入定时 ${sample.id}「${sample.title}」每天 12:00", done = true)
        val state = mutableStateOf(ChatUiState(schedules = listOf(sample), schedulesLoaded = true, messages = listOf(
            UiMessage("u", "user", "每天中午12点自动亮屏，帮我打开抖音极速版领金币，领完再熄屏"),
            UiMessage("a", "assistant", "已设置。遇到安全锁时，我会等你解锁。", tools = listOf(result)),
        )))
        val theme = mutableStateOf(MuseThemeMode.ClaudeLight)
        compose.setContent {
            MuseTheme(mode = theme.value) {
                ChatScreen(
                    state = state.value, onInput = {}, onSend = { error("No chat request expected") },
                    onStop = {}, onNewSession = {}, onOpenSessions = {}, onOpenSettings = {}, onToggleModel = {},
                    onSaveSchedule = { id, title, _, _, time, _, options ->
                        assertEquals(sample.id, id)
                        assertEquals("12:00", time)
                        assertEquals(30, options.waitMinutes)
                        val job = state.value.schedules.single()
                        state.value = state.value.copy(schedules = listOf(job.copy(title = title)))
                        "OK"
                    },
                    onToggleSchedule = { id, enabled ->
                        assertEquals(sample.id, id)
                        val job = state.value.schedules.single()
                        state.value = state.value.copy(schedules = listOf(job.copy(enabled = enabled)))
                    },
                    onDeleteSchedule = { id ->
                        assertEquals(sample.id, id)
                        state.value = state.value.copy(schedules = emptyList())
                    },
                )
            }
        }
        compose.onNodeWithText("12:00").assertIsDisplayed()
        compose.onNodeWithText("写入定时  ＋").assertDoesNotExist()
        capture("chat-schedule-light")
        compose.runOnIdle {
            state.value = state.value.copy(scheduleWarnings = mapOf(sample.id to
                listOf("有安全锁，熄屏时需本人解锁", "完成通知已关闭")))
        }
        compose.onNodeWithText("有安全锁", substring = true).assertIsDisplayed()
        compose.runOnIdle { theme.value = MuseThemeMode.ClaudeDark }
        compose.onNodeWithContentDescription("展开任务详情").performClick()
        compose.onNodeWithText("最多等 30 分钟", substring = true).assertIsDisplayed()
        compose.onNodeWithText("完成通知已关闭", substring = true).assertIsDisplayed()
        capture("chat-schedule-dark")
        compose.onNodeWithText("暂停").performClick()
        compose.onNodeWithText("已暂停").assertIsDisplayed()
        compose.onNodeWithText("修改").performClick()
        compose.onNodeWithText("编辑定时任务").assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction())[0].performTextReplacement("午间任务")
        compose.onNodeWithText("保存").performClick()
        compose.onNodeWithText("午间任务").assertIsDisplayed()
        compose.onNodeWithText("恢复").performClick()
        compose.onNodeWithText("已启用").assertIsDisplayed()
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("取消").performClick()
        compose.onNodeWithText("删除").performClick()
        compose.onNodeWithText("删除「午间任务」？").assertIsDisplayed()
        compose.onAllNodesWithText("删除")[1].performClick()
        compose.onNodeWithText("定时任务已删除").assertIsDisplayed()
        compose.onNodeWithText("修改").assertDoesNotExist()
    }

    @Test fun modesAndSamplesChangeTheDraftWithoutSending() {
        val state = mutableStateOf(ChatUiState())
        val theme = mutableStateOf(MuseThemeMode.ClaudeLight)
        var sends = 0
        compose.setContent {
            MuseTheme(mode = theme.value) {
                ChatScreen(
                    onSaveSchedule = { _, _, _, _, _, _, _ -> error("Unexpected edit") },
                    onToggleSchedule = { _, _ -> error("Unexpected toggle") }, onDeleteSchedule = { error("Unexpected deletion") },
                    state = state.value, onInput = { state.value = state.value.copy(input = it) },
                    onSend = { sends++ }, onStop = {}, onNewSession = {}, onOpenSessions = {},
                    onOpenSettings = {}, onToggleModel = {}, onSetMode = { state.value = state.value.copy(mode = it) },
                    onPause = { state.value = state.value.copy(progress = TaskProgress(paused = true)) },
                )
            }
        }
        compose.onNodeWithText("自动").assertIsDisplayed()
        capture("home-light")
        compose.runOnIdle { theme.value = MuseThemeMode.ClaudeDark }
        capture("home-dark")
        compose.onNodeWithText("打开相机").performClick()
        compose.onNodeWithText("自动·任务").assertIsDisplayed()
        assertEquals(0, sends)
        capture("draft")
        compose.runOnIdle {
            state.value = state.value.copy(input = "", running = true, runningMode = ChatMode.AUTO,
                messages = listOf(UiMessage("u", "user", "帮忙把设置调出来吧？")))
        }
        compose.onNodeWithText("判断中").assertIsDisplayed()
        capture("intent-routing")
        compose.runOnIdle {
            state.value = ChatUiState(input = "打开相机")
        }
        compose.onNodeWithText("自动·任务").performClick()
        compose.onNodeWithText("聊天").performClick()
        compose.onNodeWithText("允许的工具").assertIsDisplayed()
        compose.onNodeWithText("任务").performClick()
        compose.waitForIdle()
        assertEquals(ChatMode.TASK, state.value.mode)
        compose.runOnIdle {
            state.value = state.value.copy(input = "", running = true, progress = TaskProgress("打开应用", 1),
                messages = listOf(UiMessage("u", "user", "打开相机"), UiMessage("a", "assistant", "正在打开相机。")))
        }
        compose.onNodeWithContentDescription("停止").assertIsDisplayed()
        capture("task")
        compose.onNodeWithText("暂停").performClick()
        compose.onNodeWithText("继续").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h568dp-port-notnight-xhdpi")
    fun narrowPhoneKeepsReviewAndModelAccessible() {
        var reviewed = false
        compose.setContent {
            MuseTheme {
                ChatScreen(
                    onSaveSchedule = { _, _, _, _, _, _, _ -> error("Unexpected edit") },
                    onToggleSchedule = { _, _ -> error("Unexpected toggle") }, onDeleteSchedule = { error("Unexpected deletion") },
                    state = ChatUiState(suggestion = "再试一次", messages = listOf(
                        UiMessage("u", "user", "再试一次"), UiMessage("a", "assistant", "请确认是否要打开「设置」。"),
                    )), onInput = {}, onSend = { error("Review must not send") }, onStop = {},
                    onNewSession = {}, onOpenSessions = {}, onOpenSettings = {}, onToggleModel = {},
                    onReviewTask = { reviewed = true },
                )
            }
        }
        compose.onNodeWithText("Flash").assertIsDisplayed()
        compose.onNodeWithContentDescription("设置").assertIsDisplayed()
        compose.onNodeWithText("检查任务内容").performClick()
        assertTrue(reviewed)
        capture("review-compact")
    }

    @Test fun settingsRetainThemeAndOverlayChoice() {
        val settings = mutableStateOf(MuseSettings())
        assertEquals("claude", settings.value.theme)
        assertFalse(settings.value.floatOnTask)
        compose.setContent {
            MuseTheme(mode = com.muse.design.themeMode(settings.value.theme)) {
                SettingsScreen(
                    settings.value, memoryText = "", onBack = {}, onChange = { settings.value = it(settings.value) },
                    onSaveMemory = {}, onLoadMemory = { "" }, update = UpdateState.Idle,
                    currentVersion = BuildConfig.VERSION_NAME, repoLabel = "Gitee · GitHub",
                    onCheckUpdate = {}, onDownloadUpdate = {}, onInstallUpdate = {},
                )
            }
        }
        compose.onNodeWithText("Flash").assertIsDisplayed()
        capture("settings")
        compose.onNodeWithText("外观").performClick()
        compose.onNodeWithText("Claude 暗夜").performClick()
        compose.onNodeWithText("展开面板").performClick()
        assertEquals("claude_dark", settings.value.theme)
        assertTrue(settings.value.floatOnTask)
        capture("appearance")
        compose.onNodeWithText("更新").performClick()
        compose.onNodeWithText("检查更新").assertIsDisplayed()
    }

    @Test fun overlayPersistsDragAndHidesForCapture() {
        compose.runOnIdle {
            val app = compose.activity.application
            val overlay = CotOverlay(app)
            ShadowSettings.setCanDrawOverlays(false)
            assertFalse(overlay.collapse("claude_dark"))
            ShadowSettings.setCanDrawOverlays(true)
            val windows = Shadow.extract<ShadowWindowManagerImpl>(app.getSystemService(WindowManager::class.java))
            val initial = windows.views.size
            var pauses = 0
            var stops = 0
            try {
                assertTrue(overlay.begin("claude_dark", false, { pauses++ }, { stops++ }))
                overlay.update("打开应用", 2, "正在打开相机。")
                val root = windows.views.last() as ViewGroup
                val ball = root.getChildAt(0)
                val card = root.getChildAt(1) as ViewGroup
                fun layout(name: String) {
                    root.measure(View.MeasureSpec.makeMeasureSpec(root.layoutParams.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(1500, View.MeasureSpec.AT_MOST))
                    root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                    draw(name, root)
                }
                layout("orb")
                assertEquals(112, root.height)
                val params = root.layoutParams as WindowManager.LayoutParams
                val x = params.x
                fun touch(action: Int, dx: Float) {
                    val event = MotionEvent.obtain(0, 0, action, dx, 36f, 0)
                    ball.dispatchTouchEvent(event)
                    event.recycle()
                }
                touch(MotionEvent.ACTION_DOWN, 36f)
                touch(MotionEvent.ACTION_MOVE, -550f)
                touch(MotionEvent.ACTION_UP, -550f)
                assertTrue(params.x < x)
                val docked = params.x
                ball.performLongClick()
                assertEquals(1, pauses)
                overlay.setPaused(true)
                layout("paused")
                overlay.setPaused(false)
                ball.performClick()
                layout("controls")
                assertEquals(View.VISIBLE, card.visibility)
                (card.getChildAt(1) as ViewGroup).getChildAt(2).performClick()
                assertEquals(1, stops)
                runBlocking {
                    overlay.whileHidden(0) {
                        assertEquals(View.INVISIBLE, root.visibility)
                        overlay.reposition()
                        assertEquals(View.INVISIBLE, windows.views.last().visibility)
                    }
                }
                assertEquals(View.VISIBLE, windows.views.last().visibility)
                overlay.collapse("claude_dark")
                assertEquals(docked, (windows.views.last().layoutParams as WindowManager.LayoutParams).x)
            } finally {
                overlay.end()
                ShadowSettings.setCanDrawOverlays(false)
            }
            assertEquals(initial, windows.views.size)
        }
    }
}
