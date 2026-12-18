package com.muse.app

import com.muse.agent.AgentEvent
import com.muse.agent.museToolChoices
import com.muse.memory.MuseSettings
import kotlinx.coroutines.flow.MutableStateFlow

data class TaskProgress(val label: String = "正在准备", val step: Int = 0, val paused: Boolean = false)

// The scheduler and chat use the same controls, scoped to the owner of the task mutex.
internal class TaskControl(
    private val app: MuseApplication,
    keepScreenOn: Boolean = true,
    private val onProgress: (TaskProgress) -> Unit = {},
) {
    val paused = MutableStateFlow(false)
    private val screen = TaskScreen(app, keepScreenOn)
    val screenInterrupted get() = screen.interrupted
    fun requireScreen() = screen.checkReady()
    private val overlay = app.graph.overlay
    private val labels = museToolChoices().associate { it.name to it.label }
    private var status = TaskProgress()
    private var thought = ""
    private var entered = false

    fun start(settings: MuseSettings, stop: () -> Unit) {
        screen.start(stop)
        entered = overlay.begin(settings.theme, settings.floatOnTask, ::toggle, stop)
        if (entered) app.taskHost?.enterTaskMode()
    }

    fun toggle() {
        MuseAccessibilityService.instance?.screenRestore?.cancel()
        if (paused.value) {
            try {
                screen.hold()
            } catch (_: ScreenUnavailable) {
                return
            }
        } else screen.release()
        paused.value = !paused.value
        status = status.copy(paused = paused.value)
        overlay.setPaused(paused.value)
        onProgress(status)
    }

    fun accept(event: AgentEvent) {
        val next = when (event) {
            is AgentEvent.ThinkingDelta -> {
                thought = (thought + event.text).takeLast(3000)
                status.copy(label = "正在思考")
            }
            is AgentEvent.ToolStarted -> TaskProgress(labels[event.name] ?: event.name, status.step + 1, paused.value)
            is AgentEvent.ToolFinished -> status.copy(label = if (event.ok) "正在处理结果" else "正在检查问题")
            is AgentEvent.ContentDelta -> status.copy(label = "正在回复")
            else -> return
        }
        if (status != next) onProgress(next)
        if (status != next || event is AgentEvent.ThinkingDelta) overlay.update(next.label, next.step, thought)
        status = next
    }

    fun finish() {
        screen.close()
        overlay.end()
        if (entered) app.taskHost?.exitTaskMode()
    }
}
