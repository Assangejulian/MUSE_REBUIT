package com.muse.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PersistableBundle
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Job

class AgentService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val runs = mutableMapOf<Int, Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(ScheduleAlarms.EXTRA_ID)
        if (intent?.action == STOP || id == null) {
            if (intent?.action == STOP) runs.values.forEach { it.cancel() }
            if (runs.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        ensureChannel()
        val open = openMuse(this)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AgentService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle("Muse 正在执行定时任务")
            .addAction(R.drawable.ic_stat_muse, "停止", stop)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        try {
            startForeground(NOTIFY_ID, notification)
        } catch (e: RuntimeException) {
            if (e !is IllegalStateException && e !is SecurityException) throw e
            (application as MuseApplication).graph.automation.record("前台服务受限，交由系统调度", id)
            enqueue(this, id)
            if (runs.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        runs[startId] = (application as MuseApplication).graph.scheduleHost.fire(id) {
            main.post {
                runs.remove(startId)
                if (runs.isEmpty()) stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runs.values.forEach { it.cancel() }
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stopSelf()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL,
            "任务运行",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "任务进行中时在状态栏显示标志"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL = "muse_agent"
        private const val NOTIFY_ID = 17

        const val OPEN_SCHEDULES = "com.muse.app.OPEN_SCHEDULES"
        private const val STOP = "com.muse.app.STOP_SCHEDULE"

        private fun openMuse(context: Context, action: String = OPEN_SCHEDULES) = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(action).addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            ), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        fun notifyResult(context: Context, id: String, title: String, status: String): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return false
            val manager = context.getSystemService(NotificationManager::class.java)
            if (!manager.areNotificationsEnabled()) return false
            val channel = "muse_schedule_results"
            manager.createNotificationChannel(
                NotificationChannel(channel, "定时任务结果", NotificationManager.IMPORTANCE_DEFAULT),
            )
            if (manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) return false
            val notification = NotificationCompat.Builder(context, channel)
                .setSmallIcon(R.drawable.ic_stat_muse)
                .setContentTitle(title)
                .setContentText(if (status.startsWith("失败")) "任务失败，点按查看" else status)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setCategory(NotificationCompat.CATEGORY_REMINDER)
                .setContentIntent(openMuse(context, if (id.startsWith(PROBE_PREFIX)) AutomationService.OPEN else OPEN_SCHEDULES))
                .setAutoCancel(true)
                .build()
            return try {
                manager.notify(id, NOTIFY_ID, notification)
                true
            } catch (_: SecurityException) {
                false
            }
        }

        fun runSchedule(context: Context, id: String) {
            try {
                context.startForegroundService(
                    Intent(context, AgentService::class.java).putExtra(ScheduleAlarms.EXTRA_ID, id),
                )
            } catch (e: RuntimeException) {
                if (e !is IllegalStateException && e !is SecurityException) throw e
                (context.applicationContext as? MuseApplication)?.graph?.automation
                    ?.record("后台启动受限，交由系统调度", id)
                enqueue(context, id)
            }
        }

        // Inexact alarms may not be allowed to start a foreground service.
        private fun enqueue(context: Context, id: String) {
            val job = JobInfo.Builder(ScheduleAlarms.code(id), ComponentName(context, ScheduledJobService::class.java))
                .setExtras(PersistableBundle().apply { putString(ScheduleAlarms.EXTRA_ID, id) })
                .setOverrideDeadline(0)
                .build()
            val accepted = runCatching {
                context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
            }.getOrDefault(false)
            if (!accepted) (context.applicationContext as? MuseApplication)?.graph?.automation
                ?.record("系统未接受后台调度", id)
        }
    }
}

class ScheduledJobService : JobService() {
    private val main = Handler(Looper.getMainLooper())
    private val runs = mutableMapOf<Int, Job>()

    override fun onStartJob(params: JobParameters): Boolean {
        val id = params.extras.getString(ScheduleAlarms.EXTRA_ID) ?: return false
        val run = (application as MuseApplication).graph.scheduleHost.fire(id)
        runs[params.jobId] = run
        run.invokeOnCompletion {
            main.post {
                if (runs.remove(params.jobId, run)) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        runs.remove(params.jobId)?.cancel()
        return true
    }
}
