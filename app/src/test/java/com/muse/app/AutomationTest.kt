package com.muse.app

import android.app.AlarmManager
import android.app.Application
import android.app.KeyguardManager
import android.app.Service
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class AutomationTest {
    private val app = RuntimeEnvironment.getApplication()
    private val alarms = ScheduleAlarms(app)
    private val guard = AutomationGuard(app, alarms)

    @Suppress("DEPRECATION")
    @Test fun realAlarmCanBeCancelledAndOldIdsAreRejected() {
        guard.startProbe()
        val first = guard.state.value.probe
        val scheduled = shadowOf(app.getSystemService(AlarmManager::class.java))
        assertEquals(first.due, scheduled.scheduledAlarms.single().triggerAtMs)
        assertEquals(AlarmManager.RTC_WAKEUP, scheduled.scheduledAlarms.single().type)
        guard.startProbe()
        assertEquals(first, guard.state.value.probe)
        guard.cancelProbe()
        assertTrue(scheduled.scheduledAlarms.isEmpty())
        guard.startProbe()
        val next = guard.state.value.probe
        assertFalse(guard.receiveProbe(first.id, next.due))
        assertFalse(guard.receiveProbe(next.id, next.due - 1000))
        assertTrue(guard.receiveProbe(next.id, next.due))
        assertFalse(guard.receiveProbe(next.id, next.due))
        guard.interruptProbe()
        assertFalse(guard.state.value.probe.pending)
    }

    @Test fun distinguishesMissingAlarmFromMissingServiceAfterProcessLoss() {
        guard.startProbe()
        val first = guard.state.value.probe
        val restarted = AutomationGuard(app, alarms)
        assertEquals(first, restarted.state.value.probe)
        restarted.checkProbe(first.due + LATE_MS + 1)
        assertTrue(restarted.state.value.probe.result.contains("未收到闹钟"))
        restarted.startProbe()
        val next = restarted.state.value.probe
        assertTrue(restarted.receiveProbe(next.id, next.due))
        restarted.checkProbe(next.due + LATE_MS + 1)
        assertTrue(restarted.state.value.probe.result.contains("后台执行未启动"))
    }

    @Test fun foregroundDeliveryCannotReportBackgroundSuccess() = runBlocking {
        guard.visible = true
        guard.startProbe()
        val probe = guard.state.value.probe
        assertTrue(guard.receiveProbe(probe.id, probe.due))
        guard.visible = false
        guard.runProbe(probe.id, Mutex())
        assertTrue(guard.state.value.probe.result.contains("在前台"))
        assertEquals(null, shadowOf(app).nextStartedActivity)
    }

    @Suppress("DEPRECATION")
    @Test fun secureOrAlreadyLitDeviceNeverReceivesAFalseWakeResult() = runBlocking {
        val power = shadowOf(app.getSystemService(PowerManager::class.java))
        val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceSecure(true)
        for (lit in listOf(true, false)) {
            power.setIsInteractive(lit)
            guard.startProbe()
            val probe = guard.state.value.probe
            assertTrue(guard.receiveProbe(probe.id, probe.due))
            guard.runProbe(probe.id, Mutex())
            val result = guard.state.value.probe.result
            assertTrue(result, result.contains(if (lit) "屏幕已亮" else "安全锁"))
            assertEquals(null, shadowOf(app).nextStartedActivity)
            assertFalse(guard.state.value.probe.pending)
        }
    }

    @Test fun diagnosticsAreBoundedLocalAndClearable() {
        repeat(105) { guard.record("event $it") }
        guard.setCatchUp(15)
        val restored = AutomationGuard(app, alarms)
        assertEquals(15, restored.state.value.catchUpMinutes)
        val events = restored.state.value.events
        assertEquals(100, events.size)
        assertEquals("event 104", events.first().text)
        assertEquals("event 5", events.last().text)
        restored.clearHistory()
        assertTrue(AutomationGuard(app, alarms).state.value.events.isEmpty())
    }

    @Test fun bootEvidenceRequiresActualForegroundPromotionAndExpiresOnReboot() {
        fun boot(number: Int) {
            android.provider.Settings.Global.putInt(app.contentResolver, android.provider.Settings.Global.BOOT_COUNT, number)
        }
        boot(40)
        guard.setResident(true)
        shadowOf(app).nextStartedService
        val afterBoot = AutomationGuard(app, alarms)
        assertEquals(BootEvidence.UNKNOWN, afterBoot.state.value.boot)
        afterBoot.onBoot()
        val intent = shadowOf(app).nextStartedService
        assertTrue(intent.getBooleanExtra(AutomationService.FROM_BOOT, false))
        assertEquals(BootEvidence.RECEIVED, afterBoot.state.value.boot)
        assertFalse(afterBoot.state.value.residentRunning)
        afterBoot.residentRunning(true, fromBoot = true)
        val restartedProcess = AutomationGuard(app, alarms)
        assertEquals(BootEvidence.RESIDENT_STARTED, restartedProcess.state.value.boot)
        assertFalse(restartedProcess.state.value.residentRunning)
        boot(41)
        val newBoot = AutomationGuard(app, alarms)
        assertEquals(BootEvidence.UNKNOWN, newBoot.state.value.boot)
        newBoot.markOpened()
        val delayed = AutomationGuard(app, alarms)
        delayed.onBoot()
        val manual = shadowOf(app).nextStartedService
        assertFalse(manual.getBooleanExtra(AutomationService.FROM_BOOT, true))
        delayed.residentRunning(true)
        assertEquals(BootEvidence.RECEIVED, delayed.state.value.boot)
        assertTrue(delayed.state.value.residentRunning)
    }

    @Test fun disabledMonitorRecordsBootWithoutStartingAService() {
        guard.onBoot()
        assertEquals(BootEvidence.RECEIVED, guard.state.value.boot)
        assertFalse(guard.state.value.residentEnabled)
        assertEquals(null, shadowOf(app).nextStartedService)
    }

    @Test fun snapshotsDistinguishPermissionProblemsWithoutSendingHistory() {
        val health = AutomationHealth.read(app).copy(
            exact = true, connected = false, accessibilityEnabled = false, secure = true, restricted = false,
            alerts = false, registered = true,
        )
        val task = com.muse.memory.ScheduleEntity("s12345678", "private title", "private prompt", "task",
            "daily", 12, 0, 1, true, 0, "", "", 1, strategy = com.muse.memory.ScheduleStrategy.NOW,
            wakeScreen = true, notifyOnFinish = false)
        val issues = health.warnings(task)
        assertTrue(issues.any { "安全锁" in it })
        assertTrue(issues.any { "无障碍" in it })
        assertFalse(issues.any { "通知" in it })
        assertTrue(health.warnings(task.copy(enabled = false)).isEmpty())
        val reminder = task.copy(mode = "chat", strategy = com.muse.memory.ScheduleStrategy.REMIND)
        assertEquals(listOf("通知已关闭，提醒无法送达"), health.warnings(reminder))
        assertTrue(health.copy(alerts = true).warnings(reminder).isEmpty())
        guard.record("private log", task.id)
        val report = health.report(guard.state.value, shizuku = false)
        assertTrue(report.contains("secure_lock=true"))
        assertTrue(report.contains("resident_running=false"))
        assertTrue(report.contains("last_wake_test=unknown"))
        assertFalse(report.contains("private") || report.contains(task.id))
        assertTrue(guard.state.value.probe.id.isEmpty())
    }

    @Test fun residentModeIsOptInAndRestoredOnlyWhileEnabled() {
        guard.restoreResident()
        assertEquals(null, shadowOf(app).nextStartedService)
        guard.setResident(true)
        assertEquals(AutomationService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        val restored = AutomationGuard(app, alarms)
        assertTrue(restored.state.value.residentEnabled)
        assertFalse(restored.state.value.residentRunning)
        restored.restoreResident()
        assertEquals(AutomationService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        restored.setResident(false)
        AutomationGuard(app, alarms).restoreResident()
        assertEquals(null, shadowOf(app).nextStartedService)
    }

    @Test @Config(application = MuseApplication::class)
    fun foregroundMonitorStopsIndependentlyOfScheduledJobs() {
        val graph = (app as MuseApplication).graph
        graph.automation.setResident(true)
        val controller = Robolectric.buildService(AutomationService::class.java).create()
        val service = controller.get()
        try {
            assertEquals(Service.START_STICKY, service.onStartCommand(Intent(), 0, 1))
            assertTrue(graph.automation.state.value.residentRunning)
            assertTrue(shadowOf(service).lastForegroundNotification.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(Service.START_NOT_STICKY, service.onStartCommand(Intent(AutomationService.STOP), 0, 2))
            assertFalse(graph.automation.state.value.residentRunning)
            assertFalse(graph.automation.state.value.residentEnabled)
        } finally {
            controller.destroy()
        }
    }
}
