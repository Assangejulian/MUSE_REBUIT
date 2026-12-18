package com.muse.app

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.muse.agent.formatScheduleInstant
import com.muse.memory.ScheduleEntity
import com.muse.memory.ScheduleStrategy

// One read-only snapshot for the settings page, local schedule checks and model context.
internal data class AutomationHealth(
    val exact: Boolean,
    val connected: Boolean,
    val accessibilityEnabled: Boolean,
    val overlay: Boolean,
    val alerts: Boolean,
    val exempt: Boolean,
    val restricted: Boolean,
    val registered: Boolean,
    val secure: Boolean,
) {
    fun warnings(job: ScheduleEntity): List<String> = buildList {
        if (!job.enabled) return@buildList
        val reminder = job.strategy == ScheduleStrategy.REMIND
        if (restricted) add("系统已限制后台运行，任务可能无法启动")
        if (!exact) add("未授权精确闹钟，可能延迟")
        if (!alerts && (reminder || job.notifyOnFinish)) add(if (reminder) "通知已关闭，提醒无法送达" else "完成通知已关闭")
        if (job.mode == "task" && !reminder) {
            if (job.wakeScreen && secure) add("有安全锁，熄屏时需本人解锁")
            if (!connected) add(if (accessibilityEnabled) "无障碍服务尚未连接" else "无障碍未开启，部分操作可能失败")
            if (job.wakeScreen && job.restoreScreen && !secure && (!connected || Build.VERSION.SDK_INT < 28)) {
                add("无法主动恢复熄屏，将按系统超时熄屏")
            }
        }
    }

    fun report(state: GuardState, shizuku: Boolean): String = buildString {
        appendLine("muse_version=${BuildConfig.VERSION_NAME}")
        appendLine("accessibility_enabled=$accessibilityEnabled accessibility_live=$connected shizuku_ready=$shizuku")
        appendLine("overlay=$overlay exact_alarm=$exact result_notifications=$alerts")
        appendLine("battery_exempt=$exempt background_restricted=$restricted secure_lock=$secure")
        appendLine("boot_receiver_registered=$registered this_boot=${state.boot}")
        appendLine("resident_enabled=${state.residentEnabled} resident_running=${state.residentRunning} catch_up_minutes=${state.catchUpMinutes}")
        val probe = state.probe
        append("last_wake_test=")
        append(when {
            probe.pending -> "pending"
            probe.result.isEmpty() -> "unknown"
            else -> "${formatScheduleInstant(probe.due)} ${probe.result}"
        })
    }

    companion object {
        fun read(context: Context): AutomationHealth {
            val notifications = context.getSystemService(NotificationManager::class.java)
            @Suppress("DEPRECATION")
            val boot = runCatching {
                context.packageManager.getReceiverInfo(ComponentName(context, BootReceiver::class.java), 0).enabled
            }.getOrDefault(false)
            return AutomationHealth(
                exact = Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms(),
                connected = MuseAccessibilityService.instance != null,
                accessibilityEnabled = MuseAccessibilityService.enabled(context),
                overlay = Settings.canDrawOverlays(context),
                alerts = notifications.areNotificationsEnabled() &&
                    notifications.getNotificationChannel("muse_schedule_results")?.importance != NotificationManager.IMPORTANCE_NONE,
                exempt = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
                restricted = Build.VERSION.SDK_INT >= 28 && context.getSystemService(ActivityManager::class.java).isBackgroundRestricted,
                registered = boot,
                secure = context.displayState().secure,
            )
        }
    }
}
