package com.muse.app

import android.app.AlarmManager
import android.app.Application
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
            assertTrue(postponed.enabled && postponed.nextAt >= now + 180000)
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

    @Test fun alarmReceiverStartsTheScheduleService() {
        ScheduleReceiver().onReceive(app, Intent(ScheduleAlarms.ACTION_FIRE).putExtra(ScheduleAlarms.EXTRA_ID, job.id))
        val intent = shadowOf(app).nextStartedService
        assertEquals(AgentService::class.java.name, intent.component!!.className)
        assertEquals(job.id, intent.getStringExtra(ScheduleAlarms.EXTRA_ID))
    }
}
