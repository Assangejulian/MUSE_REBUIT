package com.muse.app

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import com.muse.memory.ScheduleEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class ScheduleAlarms(context: Context) {
    private val app = context.applicationContext
    private val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun canExact(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) am.canScheduleExactAlarms() else true

    fun set(job: ScheduleEntity, retryAt: Long? = null) {
        if (!job.enabled || job.nextAt <= 0L) {
            cancel(job.id)
            return
        }
        val pi = pending(job.id)
        val now = System.currentTimeMillis()
        if (job.waitingForUnlock && !app.screenReady() && now - job.nextAt <= job.graceMs) {
            // Non-waking fallback if the process is gone when the user returns.
            am.set(AlarmManager.RTC, minOf(now + 5 * 60_000, job.nextAt + job.graceMs + 1), pi)
            return
        }
        schedule(retryAt ?: job.nextAt, pi)
    }

    internal fun setProbe(id: String, at: Long) = schedule(at, pending(id))

    private fun schedule(time: Long, pi: PendingIntent) {
        val at = time.coerceAtLeast(System.currentTimeMillis() + 3_000)
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } else {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        }
    }

    fun cancel(id: String) {
        am.cancel(pending(id))
    }

    fun reschedule(jobs: List<ScheduleEntity>) {
        jobs.forEach { set(it) }
    }

    private fun pending(id: String): PendingIntent {
        val intent = Intent(app, ScheduleReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_ID, id)
        }
        return PendingIntent.getBroadcast(
            app,
            code(id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val ACTION_FIRE = "com.muse.app.SCHEDULE_FIRE"
        const val EXTRA_ID = "schedule_id"

        fun code(id: String): Int {
            var h = 0
            for (c in id) h = 31 * h + c.code
            return h and 0x7fffffff
        }
    }
}

class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ScheduleAlarms.ACTION_FIRE) return
        val id = intent.getStringExtra(ScheduleAlarms.EXTRA_ID) ?: return
        val app = context.applicationContext as? MuseApplication ?: return
        val pending = goAsync()
        app.graph.scheduleHost.receiveAlarm(id).invokeOnCompletion { pending.finish() }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val clockChanged = when (intent.action) {
            Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED -> true
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> false
            else -> return
        }
        val app = context.applicationContext as? MuseApplication ?: return
        val pending = goAsync()
        val guard = app.graph.automation
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            guard.interruptProbe()
            if (intent.action == Intent.ACTION_BOOT_COMPLETED) guard.onBoot() else {
                guard.record("收到更新广播")
                guard.restoreResident()
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                app.graph.scheduleHost.resync(clockChanged)
                guard.record("已重新检查定时任务")
            } finally {
                pending.finish()
            }
        }
    }
}
