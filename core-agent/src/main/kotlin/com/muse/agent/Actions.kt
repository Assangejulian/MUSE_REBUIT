package com.muse.agent

data class ScreenImage(
    val jpegBase64: String,
    val note: String,
)

// Null means the caller omitted the field. Explicit false must survive partial updates.
data class ScheduleChange(
    val title: String? = null,
    val prompt: String? = null,
    val mode: String? = null,
    val time: String? = null,
    val repeat: String? = null,
    val strategy: String? = null,
    val wakeScreen: Boolean? = null,
    val keepScreenOn: Boolean? = null,
    val restoreScreen: Boolean? = null,
    val waitMinutes: Int? = null,
    val notifyOnFinish: Boolean? = null,
    val retryOnFailure: Boolean? = null,
    val enabled: Boolean? = null,
    val catchUpMinutes: Int? = null,
)

interface ActionPort {
    suspend fun openUrl(url: String): String
    suspend fun shareText(text: String): String
    suspend fun openApp(name: String, inspect: Boolean = true): String
    suspend fun shizukuStatus(): String
    suspend fun shell(command: String): String
    suspend fun uiDump(): String
    suspend fun tap(x: Int, y: Int): String
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int): String
    suspend fun type(text: String): String
    suspend fun key(name: String): String
    suspend fun uiStatus(): String
    suspend fun uiSnapshot(): String
    suspend fun findNodes(query: String): String
    suspend fun clickNode(id: String): String
    suspend fun clickText(text: String): String
    suspend fun scroll(direction: String): String
    suspend fun waitMs(ms: Int): String
    suspend fun ocrScreen(): String
    suspend fun seeScreen(): ScreenImage
    suspend fun floatWindow(state: String): String
    suspend fun scheduleWrite(id: String?, change: ScheduleChange): String
    suspend fun scheduleList(): String
    suspend fun scheduleCancel(id: String): String
    suspend fun waitFor(text: String, pkg: String, minNodes: Int, ms: Int): String
    fun deviceHealth(): String
}
