package com.muse.app

import android.app.AlarmManager
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.os.Looper
import android.os.PowerManager
import com.muse.memory.MuseDatabase
import com.muse.agent.ScheduleChange
import com.muse.memory.ScheduleStrategy
import org.robolectric.shadows.ShadowPowerManager
import android.content.Context
import android.content.Intent
import com.muse.memory.ScheduleEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class ScheduleHostTest {
    private val app = RuntimeEnvironment.getApplication()
    private val graph = AppGraph(app)
    private val alarms = shadowOf(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
    private val now = System.currentTimeMillis()
    private val job = ScheduleEntity("s123", "喝水", "提醒喝水", "chat", "once", 8, 30,
        now - 1000, true, 0, "", "", now - 60000)

    @org.junit.After fun closeDatabase() {
        graph.db.close()
    }

    private val power = shadowOf(app.getSystemService(PowerManager::class.java))
    private val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))

    @Suppress("DEPRECATION")
    private fun setScreen(interactive: Boolean, locked: Boolean) {
        power.setIsInteractive(interactive)
        keyguard.setKeyguardLocked(locked)
        keyguard.setIsDeviceLocked(locked)
    }

    @Test fun upgradePreservesSchedulesWithSafeDefaults() = runBlocking {
        graph.schedules.upsert(job)
        graph.db.close()
        app.openOrCreateDatabase("muse.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("DROP TABLE schedules")
            db.execSQL("""CREATE TABLE schedules (
                id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, prompt TEXT NOT NULL,
                mode TEXT NOT NULL, `repeat` TEXT NOT NULL, hour INTEGER NOT NULL, minute INTEGER NOT NULL,
                nextAt INTEGER NOT NULL, enabled INTEGER NOT NULL, lastRunAt INTEGER NOT NULL,
                lastStatus TEXT NOT NULL, lastSessionId TEXT NOT NULL, createdAt INTEGER NOT NULL
            )""")
            listOf("task", "chat").forEach { mode ->
                db.execSQL("INSERT INTO schedules VALUES (?, 'title', 'body', ?, 'daily', 8, 0, 1234, 1, 0, '', 'history', 42)",
                    arrayOf(mode, mode))
            }
            db.version = 4
        }
        val upgraded = MuseDatabase.create(app)
        try {
            val jobs = upgraded.schedules().list().associateBy { it.id }
            assertEquals(2, jobs.size)
            assertEquals(ScheduleStrategy.UNLOCK, jobs.getValue("task").strategy)
            assertEquals(ScheduleStrategy.NOW, jobs.getValue("chat").strategy)
            jobs.values.forEach {
                assertTrue(it.enabled && it.notifyOnFinish && !it.waitingForUnlock && !it.retryOnFailure)
                assertEquals("history", it.lastSessionId)
                assertFalse(it.wakeScreen)
                assertTrue(it.keepScreenOn && it.restoreScreen)
                assertEquals(90, it.waitMinutes)
                assertEquals(-1, it.catchUpMinutes)
            }
        } finally {
            upgraded.close()
        }
    }

    @Test fun pendingUnlockIsRecoveredFromDiskAfterProcessLoss() = runBlocking {
        val pending = job.copy(strategy = ScheduleStrategy.UNLOCK, waitingForUnlock = true, lastStatus = "等待解锁")
        setScreen(false, true)
        graph.schedules.upsert(pending)
        graph.db.close()
        val restarted = AppGraph(app)
        try {
            restarted.scheduleHost.resync()
            assertEquals(pending, restarted.schedules.get(job.id))
            val alarm = alarms.scheduledAlarms.single()
            assertTrue(alarm.triggerAtMs > now && alarm.triggerAtMs <= now + 6 * 60_000)
            setScreen(true, false)
            restarted.scheduleHost.fire(job.id).join()
            val done = restarted.schedules.get(job.id)!!
            assertFalse(done.waitingForUnlock || done.enabled)
            assertEquals("没有 API Key", done.lastStatus)
        } finally {
            restarted.db.close()
        }
    }

    @Suppress("DEPRECATION")
    @Test fun lockedTaskSurvivesResyncAndOnlyRunsAfterUnlock() = runBlocking {
        val host = graph.scheduleHost
        val store = graph.schedules
        val pending = job.copy(mode = "task", strategy = ScheduleStrategy.UNLOCK)
        setScreen(false, true)
        store.upsert(pending)
        host.fire(job.id).join()
        val waiting = store.get(job.id)!!
        assertTrue(waiting.enabled && waiting.waitingForUnlock)
        assertEquals(job.nextAt, waiting.nextAt)
        assertEquals(AlarmManager.RTC, alarms.scheduledAlarms.single().type)
        setScreen(true, true)
        host.resync()
        host.onUnlock().join()
        host.fire(job.id).join()
        assertEquals(waiting, store.get(job.id))
        setScreen(true, false)
        host.onUnlock().join()
        host.onUnlock().join()
        assertEquals(AlarmManager.RTC_WAKEUP, alarms.scheduledAlarms.single().type)
        host.fire(job.id).join()
        val claimed = store.get(job.id)!!
        assertFalse(claimed.enabled || claimed.waitingForUnlock)
        assertEquals("没有 API Key", claimed.lastStatus)
        host.fire(job.id).join()
        assertEquals(claimed, store.get(job.id))
    }

    @Test fun unlockingCannotReviveDeletedOrExpiredTasks() = runBlocking {
        val host = graph.scheduleHost
        val store = graph.schedules
        val waiting = job.copy(strategy = ScheduleStrategy.UNLOCK, waitingForUnlock = true)
        store.upsert(waiting)
        graph.actions.scheduleCancel(waiting.id)
        setScreen(true, false)
        host.onUnlock().join()
        host.fire(job.id).join()
        assertTrue(store.list().isEmpty())
        store.upsert(waiting.copy(repeat = "daily", nextAt = now - 91 * 60_000))
        host.fire(job.id).join()
        val next = store.get(job.id)!!
        assertTrue(next.enabled && next.nextAt > now && !next.waitingForUnlock)
        assertTrue(next.lastStatus.contains("超时"))
    }

    @Test fun onlyImmediateOptedInDeviceTasksMayWake() {
        val scheduled = job.copy(mode = "task", strategy = ScheduleStrategy.NOW, wakeScreen = true)
        val asleep = DisplayState(interactive = false, locked = false, secure = false)
        assertEquals(ScreenPlan.WAKE, scheduled.screenPlan(asleep))
        assertEquals(ScreenPlan.WAKE, scheduled.screenPlan(asleep.copy(locked = true)))
        assertEquals(ScreenPlan.RUN, scheduled.screenPlan(asleep.copy(interactive = true)))
        assertEquals(ScreenPlan.WAIT, scheduled.screenPlan(asleep.copy(secure = true)))
        assertEquals(ScreenPlan.WAIT, scheduled.screenPlan(asleep.copy(interactive = true, locked = true, secure = true)))
        assertEquals(ScreenPlan.WAIT, scheduled.copy(waitingForUnlock = true).screenPlan(asleep))
        assertEquals(ScreenPlan.WAIT, scheduled.copy(strategy = ScheduleStrategy.UNLOCK).screenPlan(asleep))
        assertEquals(ScreenPlan.SKIP, scheduled.copy(wakeScreen = false).screenPlan(asleep))
        assertEquals(ScreenPlan.RUN, scheduled.copy(strategy = ScheduleStrategy.REMIND).screenPlan(asleep))
        assertEquals(ScreenPlan.RUN, scheduled.copy(mode = "chat").screenPlan(asleep))
    }

    @Test fun secureDeviceNeverStartsWakeActivityAndOnlyRunsAfterUnlock() = runBlocking {
        setScreen(false, true)
        keyguard.setIsDeviceSecure(true)
        val host = graph.scheduleHost
        val scheduled = job.copy(mode = "task", strategy = ScheduleStrategy.NOW, wakeScreen = true)
        graph.schedules.upsert(scheduled)
        host.receiveAlarm(job.id).join()
        assertTrue(graph.schedules.get(job.id)!!.waitingForUnlock)
        assertFalse(WakeRequest().launch(app))
        assertEquals(null, shadowOf(app).nextStartedService)
        assertEquals(null, shadowOf(app).nextStartedActivity)
        setScreen(true, true)
        host.onUnlock().join()
        host.fire(job.id).join()
        assertTrue(graph.schedules.get(job.id)!!.waitingForUnlock)
        setScreen(true, false)
        host.onUnlock().join()
        host.fire(job.id).join()
        val done = graph.schedules.get(job.id)!!
        assertFalse(done.enabled || done.waitingForUnlock)
        assertEquals("没有 API Key", done.lastStatus)
    }

    @Test fun expiredWakeWaitIsMeasuredFromOriginalAlarm() = runBlocking {
        setScreen(false, true)
        val scheduled = job.copy(mode = "task", strategy = ScheduleStrategy.NOW, wakeScreen = true,
            nextAt = now - 16 * 60_000, waitingForUnlock = true, waitMinutes = 15)
        graph.schedules.upsert(scheduled)
        graph.scheduleHost.resync()
        val done = graph.schedules.get(job.id)!!
        assertFalse(done.enabled || done.waitingForUnlock)
        assertTrue(done.lastStatus.contains("超时"))
        graph.schedules.upsert(scheduled.copy(waitMinutes = 30))
        graph.scheduleHost.resync()
        assertTrue(graph.schedules.get(job.id)!!.waitingForUnlock)
    }

    @Test fun agentSettingsAndChatReceiptSurviveRoomAndPartialEdits() = runBlocking {
        val actions = graph.actions
        val output = actions.scheduleWrite(null, ScheduleChange(
            title = "午间", prompt = "打开相机", mode = "task", repeat = "daily", time = "12:00",
            wakeScreen = true, keepScreenOn = false, restoreScreen = false, waitMinutes = 30,
            notifyOnFinish = false, retryOnFailure = true, enabled = false,
        ))
        val original = graph.schedules.list().single()
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertEquals(ScheduleStrategy.NOW, original.strategy)
        assertTrue(original.wakeScreen && original.retryOnFailure)
        assertFalse(original.keepScreenOn || original.restoreScreen || original.notifyOnFinish || original.enabled)
        assertEquals(30, original.waitMinutes)
        val session = graph.sessions.newSession()
        graph.sessions.saveMessage(session.id, com.muse.llm.ChatMessage(role = "assistant", toolCalls = listOf(
            com.muse.llm.ToolCall("c1", function = com.muse.llm.ToolFunctionCall("schedule_task", "{}")))))
        graph.sessions.saveMessage(session.id, com.muse.llm.ChatMessage(role = "tool", name = "schedule_task",
            toolCallId = "c1", content = output))
        val saved = foldMessagesForUi(graph.sessions.listMessages(session.id))
        assertEquals(original.id, saved.single().tools.single().savedScheduleId)
        val updated = actions.scheduleWrite(original.id, ScheduleChange(time = "12:30", repeat = "weekdays"))
        assertEquals(original.id, UiTool("schedule_update", "{}", updated, done = true).savedScheduleId)
        val edited = graph.schedules.list().single()
        assertEquals(original.copy(nextAt = edited.nextAt, minute = 30, repeat = "weekdays"), edited)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        actions.scheduleWrite(original.id, ScheduleChange(enabled = true))
        val active = graph.schedules.list().single()
        assertEquals(active.nextAt, alarms.scheduledAlarms.single().triggerAtMs)
        val listing = actions.scheduleList()
        for (item in listOf("\"wait_minutes\":30", "\"notify_on_finish\":false", "\"retry_on_failure\":true",
            "\"wake_screen\":true", "\"restore_screen\":false", "\"keep_screen_on\":false", "\"enabled\":true")) {
            assertTrue(listing, item in listing)
        }
        actions.scheduleWrite(active.id, ScheduleChange(enabled = false))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        actions.saveSchedule(active.id, "午间", "打开相机", "task", "11:45", "daily")
        assertFalse(graph.schedules.list().single().enabled)
        graph.sessions.deleteSession(session.id)
        assertEquals(active.id, graph.schedules.list().single().id)
        actions.scheduleCancel(active.id)
        assertTrue(actions.scheduleWrite(active.id, ScheduleChange(enabled = true)).startsWith("错误："))
        assertTrue(graph.schedules.list().isEmpty())
    }

    @Test fun clockOnlyEditKeepsFutureOneTimeDate() = runBlocking {
        val actions = graph.actions
        val day = java.time.LocalDate.now().plusDays(5)
        actions.scheduleWrite(null, ScheduleChange("午间", "打开相机", "task", "$day 12:00", "once"))
        val original = graph.schedules.list().single()
        actions.scheduleWrite(original.id, ScheduleChange(time = "13:30"))
        val expected = day.atTime(13, 30).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals(original.copy(nextAt = expected, hour = 13, minute = 30), graph.schedules.list().single())
        assertEquals(expected, alarms.scheduledAlarms.single().triggerAtMs)
    }

    @Test fun preserveUnlockDeadlineAndRejectImpossibleScheduleChanges() = runBlocking {
        val waiting = job.copy(mode = "task", strategy = ScheduleStrategy.UNLOCK, waitingForUnlock = true)
        graph.schedules.upsert(waiting)
        val actions = graph.actions
        actions.scheduleWrite(job.id, ScheduleChange(notifyOnFinish = false, waitMinutes = 15))
        val saved = waiting.copy(notifyOnFinish = false, waitMinutes = 15)
        assertEquals(saved, graph.schedules.list().single())
        for (change in listOf(ScheduleChange(waitMinutes = 60), ScheduleChange(mode = "invalid"),
            ScheduleChange(strategy = "unlock", wakeScreen = true), ScheduleChange(prompt = ""))) {
            assertTrue(actions.scheduleWrite(job.id, change).startsWith("错误："))
            assertEquals(saved, graph.schedules.list().single())
        }
        actions.scheduleWrite(job.id, ScheduleChange(enabled = false))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertFalse(graph.schedules.list().single().waitingForUnlock)
        assertTrue(actions.scheduleWrite(job.id, ScheduleChange(enabled = true)).startsWith("错误："))
        assertFalse(graph.schedules.list().single().enabled)
    }

    @Test fun perScheduleScreenOptionsSurviveStorageAndEdits() = runBlocking {
        val options = ScheduleOptions(ScheduleStrategy.NOW, wakeScreen = true,
            keepScreenOn = false, restoreScreen = false, waitMinutes = 30)
        graph.actions.saveSchedule(null, "计算器", "打开计算器", "task", "12:00", "daily", options)
        val saved = graph.schedules.list().single()
        assertTrue(saved.wakeScreen)
        assertFalse(saved.restoreScreen || saved.keepScreenOn)
        assertEquals(30, saved.waitMinutes)
        graph.actions.saveSchedule(saved.id, "提醒", "喝水", "chat", "12:00", "daily", options)
        assertFalse(graph.schedules.get(saved.id)!!.wakeScreen)
    }

    @Test fun userTakeoverOrSecurityChangePermanentlyVetoesRestoration() {
        val ownership = ScreenOwnership()
        val ready = DisplayState(true, false, false)
        ownership.acquired(startedDark = false, restore = true)
        assertFalse(ownership.mayRestore(ready))
        ownership.acquired(startedDark = true, restore = false)
        assertFalse(ownership.mayRestore(ready))
        ownership.acquired(startedDark = true, restore = true)
        assertTrue(ownership.mayRestore(ready))
        assertFalse(ownership.mayRestore(ready.copy(secure = true)))
        assertFalse(ownership.mayRestore(ready.copy(locked = true)))
        assertFalse(ownership.mayRestore(ready.copy(interactive = false)))
        ownership.userInput()
        assertFalse(ownership.mayRestore(ready))
    }

    @Test fun taskMayRunWithoutHoldingTheScreenOn() {
        setScreen(true, false)
        val before = ShadowPowerManager.getLatestWakeLock()
        val task = TaskScreen(app, keepScreenOn = false)
        try {
            task.start {}
            task.checkReady()
            assertEquals(before, ShadowPowerManager.getLatestWakeLock())
        } finally {
            task.close()
        }
    }

    @Test fun immediateSkipsLockedDeviceButChatCanRunWithoutScreen() = runBlocking {
        setScreen(false, false)
        val host = graph.scheduleHost
        val store = graph.schedules
        store.upsert(job.copy(mode = "task", strategy = ScheduleStrategy.NOW))
        host.fire(job.id).join()
        assertTrue(store.get(job.id)!!.lastStatus.contains("跳过"))
        assertFalse(store.get(job.id)!!.enabled)
        store.upsert(job.copy(mode = "chat", strategy = ScheduleStrategy.NOW))
        host.fire(job.id).join()
        assertEquals("没有 API Key", store.get(job.id)!!.lastStatus)
    }

    @Test fun localReminderNeedsNeitherModelNorUnlockedScreenNorIdleAgent() = runBlocking {
        setScreen(false, true)
        val manager = shadowOf(app.getSystemService(NotificationManager::class.java))
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        manager.setNotificationsEnabled(true)
        val host = graph.scheduleHost
        host.mutex.lock()
        try {
            graph.schedules.upsert(job.copy(strategy = ScheduleStrategy.REMIND))
            host.receiveAlarm(job.id).join()
            host.receiveAlarm(job.id).join()
            assertEquals(null, shadowOf(app).nextStartedService)
            assertEquals("已提醒", graph.schedules.get(job.id)!!.lastStatus)
            assertEquals(job.prompt, manager.allNotifications.single().extras.getString(android.app.Notification.EXTRA_TEXT))
            manager.setNotificationsEnabled(false)
            graph.schedules.upsert(job.copy(strategy = ScheduleStrategy.REMIND))
            host.fire(job.id).join()
            assertTrue(graph.schedules.get(job.id)!!.lastStatus.contains("未送达"))
        } finally {
            host.mutex.unlock()
        }
    }

    @Test fun modelAndEditorPersistTheChosenStrategy() = runBlocking {
        graph.actions.scheduleWrite(null, ScheduleChange("提醒", "喝水", "task", "08:00", "daily", "remind"))
        val reminder = graph.schedules.list().single()
        assertEquals(ScheduleStrategy.REMIND, reminder.strategy)
        assertEquals("chat", reminder.mode)
        graph.actions.saveSchedule(reminder.id, "打开相机", "打开相机", "task", "08:30", "daily",
            ScheduleOptions(ScheduleStrategy.UNLOCK, notifyOnFinish = false, retryOnFailure = true))
        val edited = graph.schedules.list().single()
        assertEquals(ScheduleStrategy.UNLOCK, edited.strategy)
        assertTrue(edited.retryOnFailure && !edited.notifyOnFinish)
    }

    @Suppress("DEPRECATION")
    @Test fun taskReleasesItsScreenLockOnPauseStopAndPowerButton() {
        setScreen(true, false)
        power.setIsWakeLockLevelSupported(PowerManager.SCREEN_DIM_WAKE_LOCK, true)
        val screen = TaskScreen(app)
        var stopped = false
        screen.start { stopped = true }
        val first = ShadowPowerManager.getLatestWakeLock()
        assertTrue(first.isHeld)
        screen.release()
        assertFalse(first.isHeld)
        screen.hold()
        val second = ShadowPowerManager.getLatestWakeLock()
        assertTrue(second.isHeld)
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(stopped && screen.interrupted)
        assertFalse(second.isHeld)
        assertTrue(runCatching { screen.checkReady() }.exceptionOrNull() is ScreenUnavailable)
        screen.close()
        val next = TaskScreen(app)
        next.start {}
        val last = ShadowPowerManager.getLatestWakeLock()
        next.close()
        assertFalse(last.isHeld)
    }

    @Test fun deletedResultsCannotOpenAnUnrelatedSession() = runBlocking {
        val session = graph.sessions.newSession()
        graph.schedules.upsert(job.copy(lastSessionId = session.id, lastStatus = "已执行"))
        graph.sessions.deleteSession(session.id)
        assertEquals("", graph.schedules.get(job.id)!!.lastSessionId)
    }

    @Test fun editReplacesAlarmAndDeletedJobsCannotReappear() = runBlocking {
        val store = graph.schedules
        val actions = graph.actions
        actions.saveSchedule(null, "喝水", job.prompt, "chat", "08:30", "daily")
        val original = store.list().single()
        actions.saveSchedule(original.id, "喝水", job.prompt, "chat", "09:30", "weekdays")
        val edited = store.list().single()
        assertEquals("weekdays", edited.repeat)
        assertEquals(original.id, edited.id)
        assertEquals(1, alarms.scheduledAlarms.size)
        assertEquals(edited.nextAt, alarms.scheduledAlarms.single().triggerAtMs)
        assertFalse(store.replaceIfCurrent(original, original.copy(lastStatus = "已执行")))
        actions.scheduleCancel(edited.id)
        assertFalse(store.replaceIfCurrent(edited, original))
        assertTrue(store.list().isEmpty())
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun duplicateOrEarlyAlarmCannotClaimAnotherOccurrence() = runBlocking {
        val store = graph.schedules
        val future = job.copy(nextAt = now + 300000)
        store.upsert(future)
        graph.scheduleHost.fire(job.id).join()
        assertEquals(future, store.get(job.id))
        store.upsert(job)
        graph.scheduleHost.fire(job.id).join()
        val consumed = store.get(job.id)!!
        assertFalse(consumed.enabled)
        assertEquals("没有 API Key", consumed.lastStatus)
        graph.scheduleHost.fire(job.id).join()
        assertEquals(consumed, store.get(job.id))
        store.upsert(job.copy(repeat = "weekdays"))
        graph.scheduleHost.fire(job.id).join()
        val next = store.get(job.id)!!
        assertTrue(next.enabled && next.nextAt > now)
        graph.scheduleHost.fire(job.id).join()
        assertEquals(next, store.get(job.id))
    }

    @Test fun monitorDispatchesLateJobsThroughExistingServiceAndHonorsDeletion() = runBlocking {
        val overdue = job.copy(nextAt = now - 10 * 60_000)
        graph.schedules.upsert(overdue)
        graph.scheduleHost.recoverOverdue(resident = true)
        val intent = shadowOf(app).nextStartedService
        assertEquals(AgentService::class.java.name, intent.component!!.className)
        assertEquals(job.id, intent.getStringExtra(ScheduleAlarms.EXTRA_ID))
        graph.actions.scheduleCancel(job.id)
        graph.scheduleHost.fire(job.id).join()
        assertTrue(graph.schedules.list().isEmpty())
        val log = graph.automation.state.value.events
        assertTrue(log.any { it.text.contains("常驻监测") })
        assertFalse(log.any { it.text == "开始补跑" || it.text == "已收到系统闹钟" })
    }

    @Test fun versionSixUpgradeRetainsPausedAndWaitingSchedules() = runBlocking {
        val saved = job.copy(mode = "task", repeat = "daily", strategy = ScheduleStrategy.NOW,
            wakeScreen = true, waitMinutes = 30, notifyOnFinish = false, keepScreenOn = false,
            retryOnFailure = true, restoreScreen = false, waitingForUnlock = true, lastStatus = "等待解锁")
        val paused = saved.copy(id = "paused", waitingForUnlock = false, enabled = false)
        graph.schedules.upsert(saved)
        graph.schedules.upsert(paused)
        graph.db.close()
        app.openOrCreateDatabase("muse.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL("ALTER TABLE schedules RENAME TO newer")
            db.execSQL("""CREATE TABLE schedules (
                id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, prompt TEXT NOT NULL,
                mode TEXT NOT NULL, `repeat` TEXT NOT NULL, hour INTEGER NOT NULL, minute INTEGER NOT NULL,
                nextAt INTEGER NOT NULL, enabled INTEGER NOT NULL, lastRunAt INTEGER NOT NULL,
                lastStatus TEXT NOT NULL, lastSessionId TEXT NOT NULL, createdAt INTEGER NOT NULL,
                strategy TEXT NOT NULL DEFAULT 'NOW', waitingForUnlock INTEGER NOT NULL DEFAULT 0,
                notifyOnFinish INTEGER NOT NULL DEFAULT 1, retryOnFailure INTEGER NOT NULL DEFAULT 0,
                wakeScreen INTEGER NOT NULL DEFAULT 0, keepScreenOn INTEGER NOT NULL DEFAULT 1,
                restoreScreen INTEGER NOT NULL DEFAULT 1, waitMinutes INTEGER NOT NULL DEFAULT 90
            )""")
            db.execSQL("""INSERT INTO schedules SELECT id,title,prompt,mode,`repeat`,hour,minute,nextAt,enabled,
                lastRunAt,lastStatus,lastSessionId,createdAt,strategy,waitingForUnlock,notifyOnFinish,
                retryOnFailure,wakeScreen,keepScreenOn,restoreScreen,waitMinutes FROM newer""")
            db.execSQL("DROP TABLE newer")
            db.version = 6
        }
        val upgraded = MuseDatabase.create(app)
        try {
            assertEquals(setOf(saved, paused), upgraded.schedules().list().toSet())
        } finally {
            upgraded.close()
        }
    }

    @Test fun globalAndIndividualMissedRunPoliciesOnlyCatchUpOnce() = runBlocking {
        val guard = graph.automation
        val host = graph.scheduleHost
        guard.setCatchUp(0)
        val late = job.copy(nextAt = now - 10 * 60_000)
        graph.schedules.upsert(late)
        host.resync()
        assertTrue(graph.schedules.get(job.id)!!.lastStatus.contains("关闭补跑"))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        graph.schedules.upsert(late.copy(catchUpMinutes = 15))
        host.fire(job.id).join()
        val first = graph.schedules.get(job.id)!!
        assertFalse(first.enabled)
        assertEquals("没有 API Key", first.lastStatus)
        host.fire(job.id).join()
        host.resync()
        assertEquals(first, graph.schedules.get(job.id))
        assertEquals(1, guard.state.value.events.count { it.text == "开始补跑" })
        guard.setCatchUp(90)
        graph.schedules.upsert(late.copy(catchUpMinutes = 0))
        host.fire(job.id).join()
        assertTrue(graph.schedules.get(job.id)!!.lastStatus.contains("关闭补跑"))
        assertEquals(15 * 60_000L, late.copy(mode = "task", waitMinutes = 15).deliveryWindow(90))
        assertEquals(30 * 60_000L, late.copy(mode = "task", waitMinutes = 30, waitingForUnlock = true).deliveryWindow(0))
    }

    @Test fun recoveryPicksOnlyTheLatestOccurrenceAndLeavesPausedJobsAlone() = runBlocking {
        val clock = java.time.ZonedDateTime.now().minusMinutes(8).withSecond(0).withNano(0)
        val stale = job.copy(repeat = "daily", hour = clock.hour, minute = clock.minute,
            nextAt = clock.minusDays(4).toInstant().toEpochMilli(), lastRunAt = 0)
        graph.schedules.upsert(stale)
        val paused = stale.copy(id = "disabled", enabled = false)
        graph.schedules.upsert(paused)
        graph.scheduleHost.resync()
        val latest = graph.schedules.get(job.id)!!
        assertEquals(clock.toInstant().toEpochMilli(), latest.nextAt)
        graph.scheduleHost.fire(job.id).join()
        graph.scheduleHost.fire(job.id).join()
        assertTrue(graph.schedules.get(job.id)!!.nextAt > System.currentTimeMillis())
        assertEquals(paused, graph.schedules.get("disabled"))
        assertEquals(1, graph.automation.state.value.events.count { it.text == "开始补跑" })
    }

    @Test fun returningToAppRepairsOverdueAlarmsWithoutLoggingTaskContents() = runBlocking {
        val late = job.copy(nextAt = now - 5 * 60_000, prompt = "private body", title = "private title")
        graph.schedules.upsert(late)
        graph.scheduleHost.recoverOverdue(resident = false)
        assertEquals(1, alarms.scheduledAlarms.size)
        graph.scheduleHost.fire(late.id).join()
        val log = graph.automation.state.value.events
        assertTrue(log.any { it.id == job.id && it.due == late.nextAt })
        assertFalse(log.toString().contains("private"))
        assertTrue(log.any { it.text == "没有 API Key" })
    }

    @Test fun agentCanOverrideAndResetCatchUpWithoutChangingOtherSettings() = runBlocking {
        graph.actions.scheduleWrite(null, ScheduleChange("午间", "打开相机", "task", "12:00", "daily",
            catchUpMinutes = 30))
        val original = graph.schedules.list().single()
        assertEquals(30, original.catchUpMinutes)
        assertTrue(graph.actions.scheduleList().contains("\"catch_up_minutes\":30"))
        graph.actions.scheduleWrite(original.id, ScheduleChange(catchUpMinutes = -1))
        assertEquals(original.copy(catchUpMinutes = -1), graph.schedules.list().single())
        assertTrue(graph.actions.scheduleWrite(original.id, ScheduleChange(catchUpMinutes = 600)).startsWith("错误："))
    }

    @Test fun rebootSkipsStaleJobsAndDefersWhileBusy() = runBlocking {
        val store = graph.schedules
        val host = graph.scheduleHost
        store.upsert(job.copy(nextAt = now - 91 * 60000))
        host.resync()
        assertFalse(store.get(job.id)!!.enabled)
        store.upsert(job)
        host.mutex.lock()
        try {
            host.fire(job.id).join()
            val postponed = store.get(job.id)!!
            assertTrue(postponed.enabled && postponed.nextAt == job.nextAt)
            assertTrue(alarms.scheduledAlarms.single().triggerAtMs >= now + 180000)
            assertTrue(postponed.lastStatus.contains("顺延"))
        } finally {
            host.mutex.unlock()
        }
    }

    @Test fun interruptedRunIsNotRepeatedAfterRestart() = runBlocking {
        graph.schedules.upsert(job.copy(enabled = false, lastStatus = "执行中", lastRunAt = now))
        graph.scheduleHost.resync()
        val restored = graph.schedules.get(job.id)!!
        assertEquals("执行中断", restored.lastStatus)
        assertFalse(restored.enabled)
    }

    @Test fun onlyRunnableModelJobsStartTheScheduleService() = runBlocking {
        val host = graph.scheduleHost
        setScreen(false, true)
        graph.schedules.upsert(job.copy(strategy = ScheduleStrategy.UNLOCK))
        host.receiveAlarm(job.id).join()
        assertTrue(graph.schedules.get(job.id)!!.waitingForUnlock)
        assertEquals(null, shadowOf(app).nextStartedService)
        setScreen(true, false)
        host.receiveAlarm(job.id).join()
        val intent = shadowOf(app).nextStartedService
        assertEquals(AgentService::class.java.name, intent.component!!.className)
        assertEquals(job.id, intent.getStringExtra(ScheduleAlarms.EXTRA_ID))
    }
}
