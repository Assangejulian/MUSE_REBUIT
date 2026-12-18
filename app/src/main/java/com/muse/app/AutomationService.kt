package com.muse.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// A user-controlled deadline monitor. It does not hold a wake lock or keep a model connection open.
class AutomationService : Service() {
    private val graph get() = (application as MuseApplication).graph
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitor: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val guard = graph.automation
        if (intent?.action == STOP) guard.setResident(false)
        if (!guard.state.value.residentEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (monitor?.isActive == true) return START_STICKY
        val channel = "muse_automation"
        val notification = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_muse)
            .setContentTitle("Muse · 定时任务监测中")
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java).setAction(OPEN)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE))
            .addAction(R.drawable.ic_stat_muse, "关闭常驻", PendingIntent.getService(this, 0,
                Intent(this, AutomationService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE))
            .setSilent(true).setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "定时任务监测", NotificationManager.IMPORTANCE_LOW))
            startForeground(76, notification)
        } catch (_: RuntimeException) {
            guard.record("系统未允许显示常驻服务")
            stopSelf()
            return START_NOT_STICKY
        }
        guard.residentRunning(true, fromBoot = intent?.getBooleanExtra(FROM_BOOT, false) == true)
        monitor = scope.launch {
            graph.schedules.observe().collectLatest { jobs ->
                val enabled = jobs.filter { it.enabled && it.nextAt > 0 }
                val deadline = enabled.minOfOrNull { it.checkAt } ?: return@collectLatest
                delay((deadline - System.currentTimeMillis()).coerceAtLeast(0))
                while (isActive) {
                    graph.scheduleHost.recoverOverdue(resident = true)
                    // If dispatch failed without changing the queue, recheck at most once per three minutes.
                    delay(180_000)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        graph.automation.residentRunning(false)
        super.onDestroy()
    }

    companion object {
        const val OPEN = "com.muse.app.OPEN_AUTOMATION"
        internal const val FROM_BOOT = "from_boot"
        internal const val STOP = "com.muse.app.STOP_AUTOMATION"
    }
}
