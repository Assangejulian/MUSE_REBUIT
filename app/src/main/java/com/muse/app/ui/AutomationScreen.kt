package com.muse.app.ui

import android.Manifest
import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.muse.app.AutomationGuard
import com.muse.app.BootReceiver
import com.muse.app.MuseAccessibilityService
import com.muse.app.Probe
import com.muse.app.RunEvent
import com.muse.app.displayState
import com.muse.design.LocalMuseStyle
import com.muse.design.LocalPalette
import com.muse.memory.ScheduleEntity
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
private val stampFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
private fun stamp(at: Long, short: Boolean = false): String =
    Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault()).format(if (short) timeFormat else stampFormat)

internal fun catchUpLabel(value: Int) = when (value) {
    -1 -> "跟随全局设置"
    0 -> "不补跑"
    else -> "$value 分钟内补跑"
}

@Composable
internal fun CatchUpPicker(value: Int, individual: Boolean = false, select: (Int) -> Unit) {
    val palette = LocalPalette.current
    var open by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = true },
        verticalAlignment = Alignment.CenterVertically) {
        Text("错过任务时", Modifier.weight(1f), color = palette.text)
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(catchUpLabel(value), fontSize = 14.sp, color = palette.lavender)
                Icon(Icons.Outlined.ExpandMore, null, tint = palette.lavender)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (option in listOf(-1, 0, 15, 30, 90)) {
                    if (!individual && option == -1) continue
                    DropdownMenuItem(text = { Text(catchUpLabel(option)) }, onClick = {
                        open = false
                        select(option)
                    })
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutomationScreen(guard: AutomationGuard, jobs: List<ScheduleEntity>, onBack: () -> Unit) {
    val state by guard.state.collectAsStateWithLifecycle()
    val palette = LocalPalette.current
    var history by rememberSaveable { mutableStateOf(false) }
    var clear by rememberSaveable { mutableStateOf(false) }
    val back: () -> Unit = { if (history) history = false else onBack() }
    BackHandler(enabled = history, onBack = back)
    val probe = state.probe
    LaunchedEffect(probe) {
        if (probe.pending) {
            delay((probe.due + com.muse.app.LATE_MS + 100 - System.currentTimeMillis()).coerceAtLeast(0))
            guard.checkProbe()
        }
    }
    Column(Modifier.fillMaxSize().background(palette.crust).navigationBarsPadding()) {
        TopAppBar(
            title = { Text(if (history) "执行诊断" else "自动化运行保障",
                fontFamily = LocalMuseStyle.current.brandSerif, color = palette.text, fontSize = 21.sp) },
            navigationIcon = { BackButton(back) },
            actions = {
                if (!history) TextButton(onClick = { history = true }) { Text("日志", color = palette.lavender) }
                if (history && state.events.isNotEmpty()) TextButton(onClick = { clear = true }) {
                    Text("清空", color = palette.red)
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = palette.crust),
        )
        val names = remember(jobs) { jobs.associate { it.id to it.title } }
        if (history) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
                if (state.events.isEmpty()) item { Text("暂无记录", color = palette.subtext0) }
                items(state.events) { event ->
                    EventRow(event, names[event.id])
                    HorizontalDivider(color = palette.surface1)
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                item { ProbeCard(probe, guard) }
                item {
                    SectionLabel("运行保障")
                    CatchUpPicker(state.catchUpMinutes, select = guard::setCatchUp)
                    Text("延迟超 2 分钟算错过，只补最近一次。", color = palette.subtext0,
                        fontSize = 13.sp, lineHeight = 18.sp)
                    Spacer(Modifier.height(6.dp))
                    OptionSwitch("常驻模式", state.residentEnabled, guard::setResident)
                    Text(when {
                        state.residentRunning -> "正在监测，可随时关闭。"
                        state.residentEnabled -> "常驻服务未运行，重新打开应用可重试。"
                        else -> "开启后持续监测漏跑任务，可能增加耗电。"
                    }, color = palette.subtext0, fontSize = 13.sp, lineHeight = 18.sp)
                }
                item { EnvironmentChecks() }
                item {
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { history = true },
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("执行诊断", Modifier.weight(1f), color = palette.text, fontWeight = FontWeight.Medium)
                        Text("全部记录  ›", color = palette.lavender, fontSize = 14.sp)
                    }
                    state.events.take(3).forEach { EventRow(it, names[it.id]) }
                }
            }
        }
    }
    if (clear) AlertDialog(
        onDismissRequest = { clear = false }, title = { Text("清空执行诊断记录？") },
        confirmButton = { TextButton(onClick = { clear = false; guard.clearHistory() }) { Text("清空记录", color = palette.red) } },
        dismissButton = { TextButton(onClick = { clear = false }) { Text("取消") } },
    )
}

@Composable
private fun EventRow(event: RunEvent, title: String?) {
    val palette = LocalPalette.current
    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        val planned = if (event.due > 0) "  ·  原定 " + stamp(event.due, short = true) else ""
        Text(stamp(event.at) + planned, fontSize = 12.sp, color = palette.subtext0)
        val prefix = (title ?: event.id).take(24).let { if (it.isEmpty()) "" else "$it · " }
        Text(prefix + event.text, color = palette.text, fontSize = 15.sp)
    }
}

@Composable
private fun ProbeCard(probe: Probe, guard: AutomationGuard) {
    val palette = LocalPalette.current
    Surface(color = palette.base, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("后台自检", color = palette.text, fontWeight = FontWeight.Medium, fontSize = 18.sp)
            val message = when {
                probe.stage == "armed" -> "${stamp(probe.due, true)} 触发，请划掉 Muse 并熄屏。"
                probe.pending -> "已收到闹钟，正在测试…"
                probe.result.isNotEmpty() -> probe.result
                else -> "测试后台亮屏，不调用模型或操作其他应用。"
            }
            Text(message, color = palette.subtext0, fontSize = 14.sp, lineHeight = 20.sp)
            if (!probe.pending && probe.due > 0) {
                Text("原定 " + stamp(probe.due), fontSize = 12.sp, color = palette.subtext0)
            }
            if (probe.stage == "armed") {
                OutlinedButton(onClick = guard::cancelProbe, modifier = Modifier.fillMaxWidth()) { Text("取消自检") }
            } else if (!probe.pending) {
                Button(onClick = guard::startProbe, modifier = Modifier.fillMaxWidth()) {
                    Text(if (probe.result.isEmpty()) "开始 1 分钟自检" else "再测一次")
                }
            }
        }
    }
}

private data class Check(val name: String, val value: String, val intent: Intent? = null, val attention: Boolean = false)

private fun checks(context: Context): List<Check> {
    val pkg = context.packageName
    val uri = Uri.parse("package:$pkg")
    val manager = context.getSystemService(NotificationManager::class.java)
    val exact = Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    val restricted = Build.VERSION.SDK_INT >= 28 &&
        context.getSystemService(ActivityManager::class.java).isBackgroundRestricted
    val exempt = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(pkg)
    val overlay = Settings.canDrawOverlays(context)
    val connected = MuseAccessibilityService.instance != null
    val alerts = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel("muse_schedule_results")?.importance != NotificationManager.IMPORTANCE_NONE
    val receiver = ComponentName(context, BootReceiver::class.java)
    @Suppress("DEPRECATION")
    val boot = runCatching { context.packageManager.getReceiverInfo(receiver, 0).enabled }.getOrDefault(false)
    val info = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri)
    return listOf(
        Check("精确闹钟", if (exact) "已允许" else "去开启",
            if (Build.VERSION.SDK_INT >= 31) Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri) else null, !exact),
        Check("无障碍服务", if (connected) "已连接" else "未连接", Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), !connected),
        Check("悬浮窗", if (overlay) "已允许" else "去开启", Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri), !overlay),
        Check("结果通知", if (alerts) "已允许" else "去开启",
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg), !alerts),
        Check("电池优化", if (exempt) "已豁免" else "未豁免", Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), !exempt),
        Check("后台运行", if (restricted) "系统已限制" else "检查厂商设置", info, restricted),
        Check("开机恢复", if (boot) "已注册" else "未注册", attention = !boot),
        Check("熄屏唤醒", if (context.displayState().secure) "需本人解锁" else "可通过自检验证"),
    )
}

@Composable
private fun EnvironmentChecks() {
    val context = LocalContext.current
    val palette = LocalPalette.current
    var rows by remember { mutableStateOf(checks(context)) }
    LifecycleResumeEffect(context) {
        rows = checks(context)
        onPauseOrDispose {}
    }
    var asked by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        rows = checks(context)
    }
    Column {
        SectionLabel("运行环境")
        for (row in rows) {
            val action = row.intent
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).then(
                if (action == null) Modifier else Modifier.clickable {
                    if (row.name == "结果通知" && Build.VERSION.SDK_INT >= 33 && !asked &&
                        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        asked = true
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else if (runCatching { context.startActivity(action) }.isFailure) {
                        val info = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                        if (runCatching { context.startActivity(info) }.isFailure) {
                            Toast.makeText(context, "请在系统设置中查看 Muse 应用权限", Toast.LENGTH_SHORT).show()
                        }
                    }
                },
            ), verticalAlignment = Alignment.CenterVertically) {
                Text(row.name, Modifier.weight(1f), color = palette.text, fontSize = 15.sp)
                Text(row.value + if (action == null) "" else "  ›", fontSize = 14.sp,
                    color = if (row.attention) palette.lavender else palette.subtext0)
            }
        }
    }
}
