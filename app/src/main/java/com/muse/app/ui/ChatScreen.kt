package com.muse.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import com.muse.agent.ChatMode
import com.muse.agent.planMessage
import com.muse.app.TaskProgress
import com.muse.agent.museToolChoices
import com.muse.app.ChatUiState
import com.muse.llm.MODEL_CATALOG
import com.muse.llm.ModelProvider
import com.muse.memory.SessionEntity
import kotlinx.coroutines.launch
import com.muse.app.ScheduleReceipt
import com.muse.app.UiMessage
import com.muse.app.UiTool
import com.muse.app.savedScheduleId
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import com.muse.design.CatppuccinPalette
import com.muse.design.LocalPalette
import com.muse.design.LocalMuseStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    onInput: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onNewSession: () -> Unit,
    onOpenSessions: () -> Unit,
    onOpenSession: (String) -> Unit = {},
    onOpenSettings: () -> Unit,
    onToggleModel: () -> Unit,
    onSelectModel: (String, ModelProvider?) -> Unit = { _, _ -> },
    onDeleteSession: (String) -> Unit = {},
    onOpenUpdate: () -> Unit = {},
    onSetMode: (ChatMode) -> Unit = {},
    onPause: () -> Unit = {},
    onReviewTask: () -> Unit = {},
    onToggleExtraTool: (String) -> Unit = {},
    onImportMemory: () -> Unit = {},
    onOpenSchedules: () -> Unit = {},
    onOpenAutomation: () -> Unit = {},
    onSaveSchedule: SaveSchedule,
    onToggleSchedule: (String, Boolean) -> Unit,
    onDeleteSchedule: (String) -> Unit,
    onShowBall: () -> Unit = {},
    onOpenReceipt: (String) -> Unit = {},
) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    val context = LocalContext.current
    val listState = rememberLazyListState()
    val preview = remember(state.input, state.mode, state.reviewing, state.runningMode) {
        when {
            state.reviewing -> ChatMode.TASK
            state.input.isBlank() && state.runningMode != null -> state.runningMode
            else -> planMessage(state.input, state.mode).mode
        }
    }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    var toolsOpen by remember { mutableStateOf(false) }
    var modelOpen by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<SessionEntity?>(null) }
    var lastSessionId by remember { mutableStateOf<String?>(null) }
    var prevCount by remember { mutableIntStateOf(0) }
    var editing by rememberSaveable(state.session?.id) { mutableStateOf<String?>(null) }
    val schedules = remember(state.schedules) { state.schedules.associateBy { it.id } }
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    var follow by remember(state.session?.id) { mutableStateOf(true) }
    LaunchedEffect(dragging) {
        if (dragging) follow = false
        else snapshotFlow { listState.canScrollForward }.collect { if (!it) follow = true }
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val spoken = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()
            ?.trim()
            .orEmpty()
        if (spoken.isNotEmpty()) {
            val cur = state.input
            onInput(if (cur.isBlank()) spoken else "$cur$spoken")
        }
    }
    val micPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startSpeech(context, speech::launch)
        else Toast.makeText(context, "需要麦克风权限才能语音输入。", Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(
        state.session?.id,
        state.messages.size,
        state.running,
        state.messages.lastOrNull()?.content?.length,
        state.messages.lastOrNull()?.tools?.size,
    ) {
        if (state.messages.isEmpty()) {
            prevCount = 0
            return@LaunchedEffect
        }
        val last = state.messages.lastIndex
        val sid = state.session?.id
        val sessionChanged = sid != lastSessionId
        val loadedBatch = state.messages.size > prevCount
        lastSessionId = sid
        prevCount = state.messages.size
        if (sessionChanged || loadedBatch) follow = true
        if (follow && !dragging) {
            val tail = listState.layoutInfo.visibleItemsInfo.lastOrNull { it.index == last }
            listState.scrollToItem(last, tail?.size ?: 0)
        }
    }

    val editId = editing
    if (editId != null) {
        val job = schedules[editId]
        if (job != null) {
            Column(Modifier.fillMaxSize().background(palette.crust).navigationBarsPadding().imePadding()) {
                ScheduleEditor(editId, job, onSaveSchedule, onDeleteSchedule) { editing = null }
            }
            return
        }
        if (state.schedulesLoaded) LaunchedEffect(editId) { editing = null }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.fillMaxWidth(0.86f).fillMaxHeight(),
                drawerContainerColor = palette.crust,
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("历史对话", color = palette.text, fontWeight = FontWeight.SemiBold,
                        fontFamily = style.brandSerif, modifier = Modifier.weight(1f))
                    TextButton(enabled = !state.running, onClick = {
                        onNewSession()
                        scope.launch { drawerState.close() }
                    }) { Text("新对话", color = palette.lavender) }
                }
                Row(
                    Modifier.fillMaxWidth().clickable {
                        scope.launch { drawerState.close() }
                        onOpenSchedules()
                    }.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Schedule, null, tint = palette.lavender)
                    Text("定时任务", Modifier.weight(1f).padding(start = 10.dp), color = palette.text)
                    val enabled = state.schedules.count { it.enabled }
                    if (enabled > 0) Text(enabled.toString(), color = palette.lavender)
                }
                SessionList(
                    sessions = state.sessions,
                    currentId = state.session?.id,
                    onOpen = { id ->
                        onOpenSession(id)
                        scope.launch { drawerState.close() }
                    },
                    onAskDelete = { pendingDelete = it },
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                )
            }
        },
    ) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.crust)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                Icon(Icons.Outlined.Forum, contentDescription = "历史对话", tint = palette.text)
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Muse",
                    maxLines = 1,
                    color = palette.text,
                    fontWeight = if (style.isClaude) FontWeight.Medium else FontWeight.SemiBold,
                    fontFamily = style.brandSerif,
                    fontSize = if (style.isClaude) 20.sp else 18.sp,
                    letterSpacing = if (style.isClaude) 0.6.sp else 0.sp,
                )
                Text(
                    state.session?.title?.takeUnless { it == "新 Session" } ?: "新对话",
                    overflow = TextOverflow.Ellipsis,
                    color = palette.subtext0,
                    fontSize = 12.sp,
                    maxLines = 1,
                )
            }
            ModeChip(
                mode = preview,
                auto = state.mode == ChatMode.AUTO && !state.reviewing,
                resolving = state.runningMode == ChatMode.AUTO && state.input.isBlank(),
                onClick = { toolsOpen = true },
            )
            ModelChip(label = modelLabel(state.settings.model), onClick = { modelOpen = true })
            if (!state.running && LocalConfiguration.current.screenWidthDp >= 360) IconButton(onClick = onNewSession) {
                Icon(Icons.Outlined.Add, contentDescription = "新对话", tint = palette.text)
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = "设置", tint = palette.text)
            }
        }

        state.scheduleReceipt?.let { receipt ->
            ReceiptBanner(receipt, onOpen = {
                if (receipt.sessionId.isNotBlank()) onOpenReceipt(receipt.sessionId)
            })
        }

        if (state.updateNotice != null) {
            Text(
                text = "${state.updateNotice}  ·  去设置",
                color = palette.base,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.mauve)
                    .clickable(onClick = onOpenUpdate)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.messages.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("今天想做什么？", fontFamily = style.brandSerif, color = palette.text,
                            fontSize = 26.sp, lineHeight = 38.sp)
                        if (state.input.isBlank()) {
                            Spacer(Modifier.height(14.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                for (sample in listOf("帮我写封邮件", "打开相机")) {
                                    Text(sample, color = palette.subtext0, fontSize = 14.sp,
                                        modifier = Modifier.clip(CircleShape)
                                            .border(1.dp, palette.surface1, CircleShape)
                                            .clickable { onInput(sample) }
                                            .padding(horizontal = 14.dp, vertical = 10.dp))
                                }
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    items(state.messages, key = { it.id }) { message ->
                        MessageBubble(message)
                        if (message.role == "assistant") {
                            message.tools.mapNotNull { it.savedScheduleId }.distinct().forEach { id ->
                                key(id) {
                                    val job = schedules[id]
                                    if (job != null) {
                                        ScheduleConfirmationCard(job, state.scheduleWarnings[id].orEmpty(),
                                            onOpenAutomation, { editing = id }, onToggleSchedule, onDeleteSchedule)
                                    } else if (state.schedulesLoaded && !message.streaming) {
                                        Text("定时任务已删除", color = palette.subtext0, fontSize = 13.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        state.progress?.let { TaskBar(it, onPause, onShowBall) }
        if (state.suggestion != null && !state.running) {
            TextButton(onClick = onReviewTask, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text("检查任务内容", color = palette.lavender)
            }
        }
        if (state.error != null) {
            Text(
                state.error,
                color = palette.red,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
        }

        ComposerBar(
            value = state.input,
            running = state.running,
            onValueChange = onInput,
            onPlus = { toolsOpen = true },
            onMic = {
                val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED
                if (granted) startSpeech(context, speech::launch)
                else micPerm.launch(Manifest.permission.RECORD_AUDIO)
            },
            onSend = onSend,
            onStop = onStop,
        )
    }

    if (toolsOpen) {
        ToolPickerSheet(
            mode = state.mode,
            extraTools = state.extraTools,
            onDismiss = { toolsOpen = false },
            onSetMode = onSetMode,
            onToggleExtraTool = onToggleExtraTool,
            onImportMemory = {
                toolsOpen = false
                onImportMemory()
            },
            onOpenSchedules = {
                toolsOpen = false
                onOpenSchedules()
            },
            onShowBall = {
                toolsOpen = false
                onShowBall()
            },
        )
    }
    if (modelOpen) {
        ModelPickerSheet(
            selected = state.settings.model,
            selectedProvider = state.settings.resolvedProvider(),
            onDismiss = { modelOpen = false },
            onSelect = { id, provider ->
                onSelectModel(id, provider)
                modelOpen = false
            },
        )
    }
    pendingDelete?.let { session ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pendingDelete = null },
            containerColor = palette.base,
            title = { Text("删除这条对话？", color = palette.text) },
            text = { Text("「${session.title}」会从本机删掉。", color = palette.subtext0) },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        onDeleteSession(session.id)
                        pendingDelete = null
                    },
                ) { Text("删除", color = palette.red) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingDelete = null }) {
                    Text("取消", color = palette.subtext0)
                }
            },
        )
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ModelPickerSheet(
    selected: String,
    selectedProvider: ModelProvider,
    onDismiss: () -> Unit,
    onSelect: (String, ModelProvider) -> Unit,
) {
    val palette = LocalPalette.current
    var provider by remember { mutableStateOf(selectedProvider) }
    var customId by remember(selected) { mutableStateOf(selected) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.base,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
        ) {
            Text("厂商", color = palette.subtext0, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(10.dp))
            ProviderDropdown(
                selected = provider,
                onSelect = { provider = it },
            )
            Spacer(Modifier.height(16.dp))
            Text("Model", color = palette.subtext0, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MODEL_CATALOG.filter { it.provider == provider }.forEach { opt ->
                    FilterChip(
                        selected = selected == opt.id && provider == selectedProvider,
                        onClick = { onSelect(opt.id, opt.provider) },
                        label = { Text(opt.label) },
                        colors = sheetChipColors(palette, selected == opt.id && provider == selectedProvider),
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text("自定义 Model ID", color = palette.subtext0, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            MuseField(
                value = customId,
                onValueChange = { customId = it },
                placeholder = "官方 id，如 deepseek-v4-flash",
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "使用此 ID",
                color = palette.base,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.mauve)
                    .clickable(enabled = customId.trim().isNotEmpty()) {
                        onSelect(customId.trim(), provider)
                    }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
            Text(
                "不在列表里的官方 id 也可以填，走当前厂商的 API Key 和 Base URL。",
                color = palette.overlay1,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 12.dp, bottom = 20.dp),
            )
        }
    }
}

@Composable
private fun ReceiptBanner(receipt: ScheduleReceipt, onOpen: () -> Unit) {
    val palette = LocalPalette.current
    val missed = receipt.status.contains("错过") || receipt.status.contains("失败")
    Text(
        text = "定时「${receipt.title}」${receipt.status}" + if (receipt.sessionId.isNotBlank()) "  ·  查看结果" else "",
        color = if (missed) palette.red else palette.text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(palette.base)
            .clickable(enabled = receipt.sessionId.isNotBlank(), onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun TaskBar(progress: TaskProgress, onPause: () -> Unit, onShow: () -> Unit) {
    val palette = LocalPalette.current
    val pulse = remember { Animatable(0f) }
    LaunchedEffect(progress.step, progress.paused) {
        if (!progress.paused) {
            pulse.snapTo(1f)
            pulse.animateTo(0f, tween(1000))
        } else pulse.snapTo(0f)
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(24.dp)) {
            val color = if (progress.paused) palette.subtext0 else palette.mauve
            drawCircle(color.copy(alpha = 0.2f * pulse.value), radius = size.width / 2)
            drawCircle(color, radius = 4.dp.toPx())
        }
        val status = if (progress.paused) "已暂停" else progress.label
        Text(if (progress.step == 0) status else "第 ${progress.step} 步 · $status",
            color = palette.text, modifier = Modifier.weight(1f), maxLines = 1,
            fontSize = 14.sp, overflow = TextOverflow.Ellipsis)
        TextButton(onClick = onPause) {
            Text(if (progress.paused) "继续" else "暂停", color = palette.lavender)
        }
        IconButton(onClick = onShow) {
            Icon(Icons.Outlined.RadioButtonUnchecked, contentDescription = "打开小球", tint = palette.lavender)
        }
    }
}

private val ChatMode.label get() = when (this) {
    ChatMode.AUTO -> "自动"
    ChatMode.CHAT -> "聊天"
    ChatMode.TASK -> "任务"
}

@Composable
private fun ModeChip(mode: ChatMode, auto: Boolean, resolving: Boolean, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    val task = mode == ChatMode.TASK
    Text(
        text = if (resolving) "判断中" else if (auto && mode != ChatMode.AUTO) "自动·${mode.label}" else mode.label,
        maxLines = 1,
        color = if (task) MaterialTheme.colorScheme.onPrimary else palette.lavender,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (task) palette.mauve else palette.base)
            .then(
                if (!task && style.isClaude) {
                    Modifier.border(1.dp, palette.surface1, RoundedCornerShape(999.dp))
                } else Modifier,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun ModelChip(label: String, onClick: () -> Unit) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    Text(
        text = label,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        color = palette.lavender,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .padding(start = 6.dp)
            .widthIn(max = 78.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(palette.base)
            .then(
                if (style.isClaude) {
                    Modifier.border(1.dp, palette.surface1, RoundedCornerShape(999.dp))
                } else Modifier,
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun ComposerBar(
    value: String,
    running: Boolean,
    onValueChange: (String) -> Unit,
    onPlus: () -> Unit,
    onMic: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    val canSend = value.isNotBlank() && !running
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(26.dp))
            .background(palette.base)
            .border(1.dp, if (style.isClaude) palette.surface1 else palette.surface0, RoundedCornerShape(26.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(palette.surface0)
                .clickable(onClick = onPlus),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Add, contentDescription = "工具", tint = palette.text)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = palette.text, fontSize = 16.sp, lineHeight = 22.sp),
            cursorBrush = SolidColor(palette.mauve),
            maxLines = 6,
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text("发给 Muse…", color = palette.subtext0, fontSize = 16.sp)
                    }
                    inner()
                }
            },
        )
        if (!running) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(palette.surface0)
                    .clickable(onClick = onMic),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Outlined.Mic, contentDescription = "语音输入", tint = palette.text)
            }
        }
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .then(
                    if (running || canSend) {
                        if (style.isClaude) {
                            Modifier.background(style.accentGradient)
                        } else {
                            Modifier.background(palette.mauve)
                        }
                    } else {
                        Modifier.background(palette.surface0)
                    },
                )
                .clickable(enabled = running || canSend) {
                    if (running) onStop() else onSend()
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (running) Icons.Outlined.Stop else Icons.Rounded.ArrowUpward,
                contentDescription = if (running) "停止" else "发送",
                tint = if (running || canSend) MaterialTheme.colorScheme.onPrimary else palette.overlay1,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ToolPickerSheet(
    mode: ChatMode,
    extraTools: Set<String>,
    onDismiss: () -> Unit,
    onSetMode: (ChatMode) -> Unit,
    onToggleExtraTool: (String) -> Unit,
    onImportMemory: () -> Unit,
    onOpenSchedules: () -> Unit,
    onShowBall: () -> Unit,
) {
    val palette = LocalPalette.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = palette.base,
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .navigationBarsPadding().padding(horizontal = 20.dp, vertical = 8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (choice in ChatMode.entries) {
                    FilterChip(
                        selected = mode == choice,
                        onClick = {
                            onSetMode(choice)
                            if (choice != ChatMode.CHAT) onDismiss()
                        },
                        label = { Text(choice.label) },
                        colors = sheetChipColors(palette, mode == choice),
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            }
            if (mode == ChatMode.CHAT) {
                SectionLabel("允许的工具")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    museToolChoices().forEach { tool ->
                        val on = tool.name in extraTools
                        FilterChip(
                            selected = on,
                            onClick = { onToggleExtraTool(tool.name) },
                            label = { Text(tool.label) },
                            colors = sheetChipColors(palette, on),
                            shape = RoundedCornerShape(14.dp),
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "打开悬浮小球",
                color = palette.mauve,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onShowBall)
                    .padding(vertical = 8.dp),
            )
            Text(
                "定时任务",
                color = palette.mauve,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onOpenSchedules)
                    .padding(vertical = 8.dp),
            )
            Text(
                "导入到 memory.md",
                color = palette.mauve,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onImportMemory)
                    .padding(vertical = 8.dp),
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun sheetChipColors(palette: CatppuccinPalette, selected: Boolean) =
    FilterChipDefaults.filterChipColors(
        selectedContainerColor = palette.mauve,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
        containerColor = palette.surface0,
        labelColor = palette.text,
        disabledContainerColor = palette.surface0,
        disabledLabelColor = palette.subtext0,
        disabledSelectedContainerColor = palette.mauve.copy(alpha = 0.55f),
    )

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubble(message: UiMessage) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    val context = LocalContext.current
    val mine = message.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 360.dp)
                .clip(RoundedCornerShape(if (mine) 20.dp else 22.dp))
                .background(if (mine) palette.surface0 else if (style.isClaude) palette.crust else palette.base)
                .then(
                    if (!mine && message.role != "system" && message.content.isNotBlank()) {
                        Modifier.combinedClickable(
                            onClick = {},
                            onLongClick = { copyText(context, message.content) },
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(if (mine) 14.dp else 4.dp),
        ) {
            if (message.role == "system") {
                Text(
                    text = message.content.removePrefix("[device_health]\n").trim(),
                    color = palette.subtext0,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
            }
            if (!mine && message.thinking.isNotBlank()) {
                ThinkingBlock(message.thinking, message.streaming && message.content.isEmpty())
                Spacer(Modifier.height(8.dp))
            }
            val steps = message.tools.filterNot { (it.name == "finish" && it.done) || it.savedScheduleId != null }
            if (steps.isNotEmpty()) {
                steps.forEach { ToolChip(it, palette) }
                Spacer(Modifier.height(8.dp))
            }
            val summary = message.tools.lastOrNull { it.name == "finish" && it.done }?.result
                ?.removePrefix("任务已结束：").orEmpty()
            if (message.role != "system" && (message.content.isNotBlank() || summary.isNotBlank())) {
                if (mine) {
                    Text(message.content, color = palette.text, fontSize = 16.sp, lineHeight = 24.sp)
                } else {
                    MarkdownText(message.content.ifBlank { summary }, error = message.error)
                }
            } else if (message.role != "system" && message.streaming && message.thinking.isBlank() && message.tools.isEmpty()) {
                Text("正在连接…", color = palette.overlay1, fontSize = 14.sp)
            }
            if (!mine && message.role != "system" && message.content.isNotBlank() && !message.streaming) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Icon(
                        Icons.Outlined.ContentCopy,
                        contentDescription = "复制",
                        tint = palette.overlay1,
                        modifier = Modifier
                            .size(18.dp)
                            .clickable { copyText(context, message.content) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ThinkingBlock(text: String, live: Boolean) {
    val palette = LocalPalette.current
    val style = LocalMuseStyle.current
    var expanded by remember { mutableStateOf(false) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(palette.mantle)
            .then(
                if (style.isClaude) {
                    Modifier.border(1.dp, palette.surface1, RoundedCornerShape(14.dp))
                } else Modifier,
            )
            .clickable { expanded = !expanded }
            .padding(10.dp),
    ) {
        Text(
            text = if (live) "正在思考…" else "思考过程",
            color = if (style.isClaude) palette.mauve else palette.lavender,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = if (style.isClaude) 0.3.sp else 0.sp,
        )
        AnimatedVisibility(expanded) {
            Text(
                text = text,
                color = palette.subtext0,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

@Composable
private fun ToolChip(tool: UiTool, palette: CatppuccinPalette) {
    val style = LocalMuseStyle.current
    var expanded by remember(tool.done, tool.ok) { mutableStateOf(tool.done && !tool.ok) }
    val label = remember(tool.name) { museToolChoices().find { it.name == tool.name }?.label ?: tool.name }
    val color = when {
        !tool.done -> palette.peach
        tool.ok -> palette.green
        else -> palette.red
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.mantle)
            .then(
                if (style.isClaude) {
                    Modifier.border(1.dp, palette.surface1.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                } else Modifier,
            )
            .clickable(enabled = tool.done && tool.result.isNotBlank()) { expanded = !expanded }
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            label + when {
                !tool.done -> " …"
                tool.result.isBlank() -> ""
                expanded -> "  −"
                else -> "  ＋"
            },
            color = color,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
        )
        if (expanded && tool.result.isNotBlank()) {
            Text(
                tool.result,
                color = palette.subtext0,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

private fun copyText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("muse", text))
    Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
}

private fun startSpeech(context: Context, launch: (Intent) -> Unit) {
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-CN")
        putExtra(RecognizerIntent.EXTRA_PROMPT, "说给 Muse")
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
    }
    if (intent.resolveActivity(context.packageManager) == null) {
        Toast.makeText(context, "这台手机没有语音识别。", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching { launch(intent) }.onFailure {
        Toast.makeText(context, "打不开语音识别。", Toast.LENGTH_SHORT).show()
    }
}
