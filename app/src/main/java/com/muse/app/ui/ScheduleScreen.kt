package com.muse.app.ui

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.HealthAndSafety
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.ui.draw.rotate
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.muse.agent.formatScheduleInstant
import com.muse.agent.scheduleRepeatLabel
import com.muse.design.LocalMuseStyle
import com.muse.design.LocalPalette
import com.muse.memory.ScheduleEntity
import com.muse.memory.ScheduleStrategy
import com.muse.app.ScheduleOptions
import com.muse.app.defaultStrategy
import com.muse.app.executionLabel
import com.muse.app.displayState
import com.muse.app.MuseAccessibilityService
import com.muse.app.label
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal typealias SaveSchedule = suspend (String?, String, String, String, String, String, ScheduleOptions) -> String
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScheduleScreen(
    jobs: List<ScheduleEntity>,
    exactAlarm: Boolean,
    onBack: () -> Unit,
    onRequestExactAlarm: () -> Unit,
    onSave: SaveSchedule,
    onOpenResult: (String) -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onOpenAutomation: () -> Unit = {},
) {
    val palette = LocalPalette.current
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val id = editing
    Column(Modifier.fillMaxSize().background(palette.crust).navigationBarsPadding().imePadding()) {
        if (id != null) {
            key(id) {
                ScheduleEditor(id, jobs.find { it.id == id }, onSave, onDelete) { editing = null }
            }
            return@Column
        }
        TopAppBar(
            title = { Text("定时任务", fontFamily = LocalMuseStyle.current.brandSerif, color = palette.text) },
            navigationIcon = { BackButton(onBack) },
            actions = {
                IconButton(onClick = onOpenAutomation) {
                    Icon(Icons.Outlined.HealthAndSafety, "自动化运行保障", tint = palette.lavender)
                }
                NotificationPermission()
                TextButton(onClick = { editing = "" }) { Text("新建", color = palette.lavender) }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = palette.crust),
        )
        if (!exactAlarm) {
            TextButton(onClick = onRequestExactAlarm, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text("任务可能延迟，去开启精确闹钟", color = palette.peach)
            }
        }
        if (jobs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有定时任务", color = palette.subtext0)
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(jobs.sortedByDescending { it.enabled }, key = { it.id }) { job ->
                ScheduleCard(job, onEdit = { editing = job.id }, onOpenResult = onOpenResult) { enabled ->
                    if (enabled && job.repeat == "once" && job.nextAt <= System.currentTimeMillis()) {
                        editing = job.id
                    } else onToggle(job.id, enabled)
                }
            }
        }
    }
}

@Composable
private fun NotificationPermission(showLabel: Boolean = false) {
    val context = LocalContext.current
    val manager = remember { context.getSystemService(NotificationManager::class.java) }
    var disabled by remember { mutableStateOf(!manager.areNotificationsEnabled()) }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        disabled = !manager.areNotificationsEnabled()
    }
    var requested by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { disabled = !it }
    if (disabled) {
        val enable: () -> Unit = {
            if (Build.VERSION.SDK_INT >= 33 && !requested) {
                requested = true
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                settings.launch(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }
        }
        if (showLabel) TextButton(onClick = enable) { Text("通知未开启，点此允许提醒") }
        else IconButton(onClick = enable) {
            Icon(Icons.Outlined.NotificationsOff, "开启任务通知", tint = LocalPalette.current.subtext0)
        }
    }
}

@Composable
internal fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) {
        Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = LocalPalette.current.text)
    }
}

@Composable
internal fun ScheduleConfirmationCard(
    job: ScheduleEntity, warnings: List<String>, onOpenAutomation: () -> Unit, onEdit: () -> Unit,
    onToggle: (String, Boolean) -> Unit, onDelete: (String) -> Unit,
) {
    val palette = LocalPalette.current
    var expanded by rememberSaveable(job.id) { mutableStateOf(false) }
    var deleting by rememberSaveable(job.id) { mutableStateOf(false) }
    val once = job.repeat == "once"
    val expired = !job.enabled && once && job.nextAt <= System.currentTimeMillis()
    val status = when {
        job.lastStatus == "执行中" -> "执行中"
        job.waitingForUnlock -> "等待解锁"
        job.enabled -> "已启用"
        expired && job.lastRunAt > 0L -> "已结束"
        expired -> "已过期"
        else -> "已暂停"
    }
    val reminder = job.strategy == ScheduleStrategy.REMIND
    val summary = when {
        reminder -> "仅提醒"
        job.wakeScreen && job.restoreScreen -> "自动亮屏 · 完成后恢复屏幕"
        else -> (if (job.mode == "task") "操作手机" else "对话") + " · " + job.executionLabel
    }
    Surface(
        shape = RoundedCornerShape(20.dp), color = palette.base,
        border = androidx.compose.foundation.BorderStroke(1.dp, palette.surface1),
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
    ) {
        Column {
            Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(job.displayClock, color = palette.text, fontSize = 24.sp, fontWeight = FontWeight.Medium)
                    Text(job.displayRepeat, Modifier.weight(1f).padding(horizontal = 10.dp),
                        color = palette.subtext0, fontSize = 13.sp)
                    Text(status, color = if (job.enabled) palette.lavender else palette.subtext0,
                        fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Text(job.title, color = palette.text, fontSize = 17.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(summary, Modifier.weight(1f), fontSize = 13.sp, color = palette.subtext0)
                    Icon(Icons.Outlined.ExpandMore, if (expanded) "收起任务详情" else "展开任务详情",
                        modifier = Modifier.size(20.dp).rotate(if (expanded) 180f else 0f), tint = palette.subtext0)
                }
                if (expanded) {
                    if (job.prompt != job.title) Text(job.prompt, color = palette.text, fontSize = 14.sp)
                    if (!reminder) {
                        val details = buildList {
                            if (job.mode == "task") {
                                add(if (job.keepScreenOn) "执行时保亮" else "不保持亮屏")
                                if (job.wakeScreen && !job.restoreScreen) add("不主动熄屏")
                            }
                            if (job.mode == "task" || job.strategy == ScheduleStrategy.UNLOCK) {
                                add("最多等 ${job.waitMinutes} 分钟")
                            }
                            add(if (job.notifyOnFinish) "完成后通知" else "完成后不通知")
                            add(if (job.retryOnFailure) "首次请求失败重试一次" else "不重试")
                        }
                        Text(details.joinToString(" · "), color = palette.subtext0, fontSize = 13.sp)
                    }
                }
                if (expanded && job.catchUpMinutes >= 0) {
                    Text("错过任务时 · " + catchUpLabel(job.catchUpMinutes), color = palette.subtext0, fontSize = 13.sp)
                }
            }
            if (job.enabled && warnings.isNotEmpty()) {
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onOpenAutomation)
                    .padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val hint = when {
                        expanded -> warnings.joinToString("\n")
                        warnings.size == 1 -> warnings.first()
                        else -> "${warnings.first()}等 ${warnings.size} 项"
                    }
                    Text(hint, Modifier.weight(1f), color = palette.lavender, fontSize = 13.sp, lineHeight = 19.sp)
                    Text("›", Modifier.padding(start = 8.dp), color = palette.lavender, fontSize = 18.sp)
                }
            }
            HorizontalDivider(color = palette.surface1)
            Row(Modifier.fillMaxWidth()) {
                TextButton(onClick = onEdit, modifier = Modifier.weight(1f)) { Text("修改", color = palette.lavender) }
                TextButton(onClick = {
                    if (expired) onEdit() else onToggle(job.id, !job.enabled)
                }, modifier = Modifier.weight(1f)) {
                    Text(if (job.enabled) "暂停" else if (expired) "重新设置" else "恢复", color = palette.lavender)
                }
                TextButton(onClick = { deleting = true }, modifier = Modifier.weight(1f)) { Text("删除", color = palette.red) }
            }
        }
    }
    if (deleting) {
        ConfirmScheduleDelete(job.title, dismiss = { deleting = false }) {
            deleting = false
            onDelete(job.id)
        }
    }
}

private val ScheduleEntity.displayClock: String
    get() = if (repeat == "once") Instant.ofEpochMilli(nextAt).atZone(ZoneId.systemDefault()).format(clockFormat)
        else LocalTime.of(hour, minute).format(clockFormat)

private val ScheduleEntity.displayRepeat: String
    get() = if (repeat == "once") Instant.ofEpochMilli(nextAt).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("M月d日")) else scheduleRepeatLabel(repeat)

@Composable
private fun ScheduleCard(
    job: ScheduleEntity, onEdit: () -> Unit, onOpenResult: (String) -> Unit, onToggle: (Boolean) -> Unit,
) {
    val palette = LocalPalette.current
    val mode = when {
        job.strategy == ScheduleStrategy.REMIND -> "仅提醒"
        job.mode == "chat" -> "对话"
        else -> "操作手机"
    }
    Surface(
        onClick = onEdit, shape = RoundedCornerShape(20.dp), color = palette.base,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(job.displayClock, fontSize = 27.sp, fontWeight = FontWeight.Medium,
                    color = if (job.enabled) palette.text else palette.subtext0)
                Text("${job.displayRepeat} · $mode", Modifier.weight(1f).padding(horizontal = 12.dp),
                    color = palette.subtext0, fontSize = 13.sp)
                Switch(checked = job.enabled, onCheckedChange = onToggle,
                    colors = SwitchDefaults.colors(
                        uncheckedTrackColor = palette.surface0, uncheckedThumbColor = palette.subtext0,
                        uncheckedBorderColor = palette.overlay0,
                    ),
                    modifier = Modifier.semantics { contentDescription = "启用${job.title}" })
            }
            Text(job.title, color = palette.text, fontSize = 17.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (job.strategy == ScheduleStrategy.REMIND && job.prompt != job.title) {
                Text(job.prompt, color = palette.subtext0, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (job.strategy != ScheduleStrategy.REMIND && !job.waitingForUnlock) {
                Text(job.executionLabel, color = palette.subtext0, fontSize = 13.sp)
            }
            if (job.lastStatus.isNotBlank()) {
                val canOpen = job.lastSessionId.isNotEmpty()
                val stamp = if (job.lastRunAt > 0) formatScheduleInstant(job.lastRunAt) + "  " else ""
                Row(Modifier.fillMaxWidth().then(
                    if (canOpen) Modifier.clickable { onOpenResult(job.lastSessionId) }.heightIn(min = 48.dp)
                    else Modifier.padding(top = 8.dp),
                ), verticalAlignment = Alignment.CenterVertically) {
                    Text(stamp + job.lastStatus, Modifier.weight(1f), color = palette.subtext0,
                        fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (canOpen) Text("查看结果", fontSize = 14.sp, color = palette.lavender)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ScheduleEditor(
    id: String, job: ScheduleEntity?, onSave: SaveSchedule, onDelete: (String) -> Unit, close: () -> Unit,
) {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val scope = rememberCoroutineScope()
    val initial = remember {
        if (job == null || job.nextAt <= System.currentTimeMillis()) LocalDateTime.now().plusMinutes(10)
        else LocalDateTime.ofInstant(Instant.ofEpochMilli(job.nextAt), ZoneId.systemDefault())
    }
    var date by rememberSaveable { mutableStateOf(initial.toLocalDate().toString()) }
    var time by rememberSaveable {
        val clock = if (job != null && job.repeat != "once") LocalTime.of(job.hour, job.minute)
            else initial.toLocalTime()
        mutableStateOf(clock.format(clockFormat))
    }
    var repeat by rememberSaveable { mutableStateOf(job?.repeat ?: "once") }
    var mode by rememberSaveable { mutableStateOf(job?.mode ?: "chat") }
    var strategy by rememberSaveable { mutableStateOf(job?.strategy ?: defaultStrategy(mode)) }
    var notify by rememberSaveable { mutableStateOf(job?.notifyOnFinish ?: true) }
    var retry by rememberSaveable { mutableStateOf(job?.retryOnFailure ?: false) }
    var wakeScreen by rememberSaveable { mutableStateOf(job?.wakeScreen ?: true) }
    var keepScreenOn by rememberSaveable { mutableStateOf(job?.keepScreenOn ?: true) }
    var restoreScreen by rememberSaveable { mutableStateOf(job?.restoreScreen ?: true) }
    var catchUp by rememberSaveable { mutableIntStateOf(job?.catchUpMinutes ?: -1) }
    var waitMinutes by rememberSaveable { mutableIntStateOf(job?.waitMinutes ?: 90) }
    val rearm = job != null && !job.enabled && job.repeat == "once" && job.nextAt <= System.currentTimeMillis()
    val reminder = strategy == ScheduleStrategy.REMIND
    val canWake = mode == "task" && strategy == ScheduleStrategy.NOW
    var title by rememberSaveable { mutableStateOf(job?.title.orEmpty()) }
    var prompt by rememberSaveable { mutableStateOf(job?.prompt.orEmpty()) }
    var hint by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    BackHandler { if (!saving) close() }
    TopAppBar(
        title = { Text(if (id.isEmpty()) "新建定时任务" else "编辑定时任务", color = palette.text) },
        navigationIcon = { BackButton { if (!saving) close() } },
        actions = {
            TextButton(
                enabled = !saving && prompt.isNotBlank(),
                onClick = {
                    saving = true
                    scope.launch {
                        try {
                            val at = if (repeat == "once") "$date $time" else time
                            val result = onSave(id.ifEmpty { null }, title, prompt, mode, at, repeat,
                                ScheduleOptions(
                                    strategy, reminder || notify, !reminder && retry,
                                    wakeScreen = canWake && wakeScreen, keepScreenOn = keepScreenOn,
                                    restoreScreen = restoreScreen, waitMinutes = waitMinutes,
                                    enabled = if (rearm) true else null, catchUpMinutes = catchUp,
                                ))
                            if (result.startsWith("错误")) hint = result.removePrefix("错误：") else close()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            hint = "保存失败，请重试。"
                        } finally {
                            saving = false
                        }
                    }
                },
            ) {
                Text(if (rearm) "保存并启用" else "保存",
                    color = if (saving || prompt.isBlank()) palette.overlay0 else palette.lavender)
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = palette.crust),
    )
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        MuseField(title, { title = it }, Modifier.fillMaxWidth(), placeholder = "名称（选填）")
        MuseField(prompt, { prompt = it }, Modifier.fillMaxWidth(),
            placeholder = if (reminder) "提醒内容" else "希望 Muse 做什么？", singleLine = false)
        if (!reminder) {
            Choices(listOf("chat" to "对话", "task" to "操作手机"), mode) {
                if (mode != it) strategy = defaultStrategy(it)
                mode = it
            }
        }
        HorizontalDivider(color = palette.surface1)
        Choices(listOf("once" to "一次", "daily" to "每天", "weekdays" to "工作日"), repeat) {
            repeat = it
            hint = ""
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (repeat == "once") {
                OutlinedButton(modifier = Modifier.weight(1.4f).heightIn(min = 48.dp), onClick = {
                    val day = LocalDate.parse(date)
                    DatePickerDialog(context, { _, y, m, d ->
                        date = LocalDate.of(y, m + 1, d).toString()
                        hint = ""
                    }, day.year, day.monthValue - 1, day.dayOfMonth).apply {
                        datePicker.minDate = System.currentTimeMillis()
                    }.show()
                }) { Text(date, color = palette.text) }
            }
            OutlinedButton(modifier = Modifier.weight(1f).heightIn(min = 48.dp), onClick = {
                val clock = LocalTime.parse(time)
                TimePickerDialog(context, { _, h, m ->
                    time = LocalTime.of(h, m).format(clockFormat)
                    hint = ""
                }, clock.hour, clock.minute, true).show()
            }) { Text(time, fontSize = 19.sp, color = palette.text) }
        }
        if (hint.isNotEmpty()) Text(hint, color = palette.red)
        HorizontalDivider(color = palette.surface1)
        Column(Modifier.selectableGroup()) {
            SectionLabel("执行策略")
            ScheduleStrategy.entries.forEach { option ->
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(strategy == option, role = Role.RadioButton) { strategy = option },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = strategy == option, onClick = null)
                    Text(option.label, Modifier.padding(start = 12.dp), color = palette.text)
                }
            }
        }
        if (reminder) {
            NotificationPermission(showLabel = true)
        } else {
            if (mode == "task") {
                HorizontalDivider(color = palette.surface1)
                Column {
                    SectionLabel("屏幕管理")
                    if (canWake) OptionSwitch("到点自动亮屏", wakeScreen) { wakeScreen = it }
                    OptionSwitch("执行时保持亮屏", keepScreenOn) { keepScreenOn = it }
                    if (canWake && wakeScreen) {
                        OptionSwitch("完成后恢复原屏幕状态", restoreScreen) { restoreScreen = it }
                    }
                    val notice = when {
                        !canWake -> null
                        context.displayState().secure -> "已设置安全锁，熄屏时会等你解锁。"
                        !wakeScreen -> "自动亮屏已关，熄屏时跳过本次。"
                        restoreScreen && Build.VERSION.SDK_INT < 28 -> "当前系统将按原有超时设置熄屏。"
                        restoreScreen && MuseAccessibilityService.instance == null ->
                            "开启 Muse 无障碍服务后，才能在完成时主动熄屏。"
                        else -> null
                    }
                    if (notice != null) Text(notice, color = palette.subtext0, fontSize = 13.sp)
                }
            }
            if (mode == "task" || strategy == ScheduleStrategy.UNLOCK) {
                Column {
                    SectionLabel("最长等待解锁")
                    Choices(listOf("15" to "15 分钟", "30" to "30 分钟", "90" to "90 分钟"),
                        waitMinutes.toString()) { waitMinutes = it.toInt() }
                }
            }
            HorizontalDivider(color = palette.surface1)
            Column {
                OptionSwitch("首次请求失败重试一次", retry) { retry = it }
                OptionSwitch("执行完成后通知", notify) { notify = it }
            }
        }
        CatchUpPicker(catchUp, individual = true) { catchUp = it }
        if (id.isNotEmpty()) {
            TextButton(onClick = { confirmDelete = true }, enabled = !saving) {
                Text("删除任务", color = palette.red)
            }
        }
    }
    if (confirmDelete) {
        ConfirmScheduleDelete(job?.title.orEmpty(), dismiss = { confirmDelete = false }) {
            onDelete(id)
            close()
        }
    }
}

@Composable
private fun ConfirmScheduleDelete(title: String, dismiss: () -> Unit, delete: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("删除「$title」？") },
        confirmButton = {
            TextButton(onClick = delete) { Text("删除", color = LocalPalette.current.red) }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
internal fun OptionSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val palette = LocalPalette.current
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = palette.text)
        Switch(checked = checked, onCheckedChange = null, colors = SwitchDefaults.colors(
            uncheckedTrackColor = palette.surface0, uncheckedThumbColor = palette.subtext0,
            uncheckedBorderColor = palette.overlay0,
        ))
    }
}

@Composable
private fun Choices(options: List<Pair<String, String>>, selected: String, choose: (String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { (value, label) ->
            FilterChip(
                selected = value == selected, onClick = { choose(value) }, label = { Text(label) },
                shape = RoundedCornerShape(14.dp),
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                ),
            )
        }
    }
}
