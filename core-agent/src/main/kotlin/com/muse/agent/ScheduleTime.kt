package com.muse.agent

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class ScheduleSpec(
    val nextAt: Long,
    val hour: Int,
    val minute: Int,
    val repeat: String,
)

fun parseScheduleWhen(
    raw: String,
    repeat: String,
    now: ZonedDateTime = ZonedDateTime.now(),
): ScheduleSpec {
    val rep = when (repeat.lowercase()) {
        "daily", "每天" -> "daily"
        "weekdays", "工作日" -> "weekdays"
        "once", "一次", "" -> "once"
        else -> throw IllegalArgumentException("请选择一次、每天或工作日。")
    }
    val text = raw.trim().lowercase()
        .replace("今天", "today")
        .replace("明天", "tomorrow")
        .replace("：", ":")
        .trim()
    if (text.isEmpty()) throw IllegalArgumentException("时间不能为空。例如 08:00、today 14:32、2026-08-15 14:32。")

    relativeMinutes(text)?.let { mins ->
        require(rep == "once") { "相对时间只能用于单次任务。" }
        val at = now.plusMinutes(mins.toLong())
        return ScheduleSpec(at.toInstant().toEpochMilli(), at.hour, at.minute, "once")
    }

    val clock = text.replace(Regex("""(\d{1,2})点半"""), "$1:30")
        .replace(Regex("""(\d{1,2})点$"""), "$1:00")
        .replace("点", ":").removeSuffix("分").trim()
    val parsed = try {
        parseDateTime(clock, now)
    } catch (_: java.time.DateTimeException) {
        null
    } ?: throw IllegalArgumentException("时间无效，请使用 08:00 或 2026-12-28 14:30 这样的格式。")
    val at = when {
        rep != "once" -> {
            require(TIME_ONLY.matches(clock)) { "重复任务请只指定时刻，例如 08:00。" }
            nextOccurrence(now, parsed.toLocalTime(), rep)
        }
        parsed.isAfter(now) -> parsed
        TIME_ONLY.matches(clock) -> nextOccurrence(now, parsed.toLocalTime(), "daily")
        else -> throw IllegalArgumentException("「$raw」已经过了。")
    }
    return ScheduleSpec(at.toInstant().toEpochMilli(), at.hour, at.minute, rep)
}

private fun nextOccurrence(now: ZonedDateTime, time: LocalTime, repeat: String): ZonedDateTime {
    var day = now.toLocalDate()
    while (true) {
        val at = day.atTime(time).atZone(now.zone)
        if (at.isAfter(now) && (repeat != "weekdays" || day.dayOfWeek.value <= 5)) return at
        day = day.plusDays(1)
    }
}

fun nextAfterRun(repeat: String, hour: Int, minute: Int, now: ZonedDateTime = ZonedDateTime.now()): Long? {
    if (repeat != "daily" && repeat != "weekdays") return null
    return nextOccurrence(now, LocalTime.of(hour, minute), repeat).toInstant().toEpochMilli()
}

fun scheduleRepeatLabel(repeat: String): String = when (repeat) {
    "daily" -> "每天"
    "weekdays" -> "工作日"
    else -> "一次"
}

fun formatScheduleInstant(epochMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(epochMs), zone)
    return at.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}

private val TIME_ONLY = Regex("""^\d{1,2}:\d{2}$""")
private val HM = Regex("""(?:today|tomorrow)?\s*(\d{1,2}):(\d{2})""")
private val YMD_HM = Regex("""(\d{4})-(\d{2})-(\d{2})[ t](\d{1,2}):(\d{2})""")

private fun relativeMinutes(text: String): Int? {
    Regex("""^(?:in\s+)?(\d+)\s*(m|min|mins|分钟|分)$""").matchEntire(text)?.let {
        return it.groupValues[1].toInt().also { n -> require(n in 1..1440) { "请填写 1 至 1440 分钟。" } }
    }
    Regex("""^(?:in\s+)?(\d+)\s*(h|hr|hour|hours|小时)$""").matchEntire(text)?.let {
        return it.groupValues[1].toInt().also { n -> require(n in 1..72) { "请填写 1 至 72 小时。" } } * 60
    }
    Regex("""^(\d+)\s*分钟后$""").matchEntire(text)?.let {
        return it.groupValues[1].toInt().also { n -> require(n in 1..1440) { "请填写 1 至 1440 分钟。" } }
    }
    Regex("""^(\d+)\s*小时后$""").matchEntire(text)?.let {
        return it.groupValues[1].toInt().also { n -> require(n in 1..72) { "请填写 1 至 72 小时。" } } * 60
    }
    return null
}

private fun parseDateTime(text: String, now: ZonedDateTime): ZonedDateTime? {
    YMD_HM.matchEntire(text)?.let { m ->
        val dt = LocalDateTime.of(
            m.groupValues[1].toInt(),
            m.groupValues[2].toInt(),
            m.groupValues[3].toInt(),
            m.groupValues[4].toInt(),
            m.groupValues[5].toInt(),
        )
        return dt.atZone(now.zone)
    }
    HM.matchEntire(text)?.let { m ->
        val time = LocalTime.of(m.groupValues[1].toInt(), m.groupValues[2].toInt())
        val day: LocalDate = when {
            text.startsWith("tomorrow") -> now.toLocalDate().plusDays(1)
            else -> now.toLocalDate()
        }
        return ZonedDateTime.of(day, time, now.zone)
    }
    return null
}
