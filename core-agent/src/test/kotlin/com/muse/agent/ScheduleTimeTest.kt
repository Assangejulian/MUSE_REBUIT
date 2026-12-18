package com.muse.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

class ScheduleTimeTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = ZonedDateTime.of(LocalDateTime.of(2026, 8, 15, 10, 0), zone)

    @Test
    fun dailyClockPicksTodayIfFuture() {
        val spec = parseScheduleWhen("16:30", "daily", now)
        assertEquals("daily", spec.repeat)
        assertEquals(16, spec.hour)
        assertEquals(30, spec.minute)
        val at = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(spec.nextAt), zone)
        assertEquals(15, at.dayOfMonth)
    }

    @Test
    fun dailyClockRollsToTomorrowIfPast() {
        val spec = parseScheduleWhen("08:00", "每天", now)
        val at = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(spec.nextAt), zone)
        assertEquals(16, at.dayOfMonth)
        assertEquals(8, at.hour)
    }

    @Test
    fun todayPastThrows() {
        try {
            parseScheduleWhen("today 09:00", "once", now)
            throw AssertionError("expected past today to fail")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("过了"))
        }
    }

    @Test
    fun todayFutureStaysToday() {
        val spec = parseScheduleWhen("today 14:32", "once", now)
        val at = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(spec.nextAt), zone)
        assertEquals("once", spec.repeat)
        assertEquals(15, at.dayOfMonth)
        assertEquals(14, at.hour)
        assertEquals(32, at.minute)
    }

    @Test
    fun relativeMinutes() {
        val spec = parseScheduleWhen("30分钟后", "once", now)
        val at = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(spec.nextAt), zone)
        assertEquals(10, at.hour)
        assertEquals(30, at.minute)
    }

    @Test
    fun absoluteStamp() {
        val spec = parseScheduleWhen("2026-08-16 07:05", "once", now)
        val at = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(spec.nextAt), zone)
        assertEquals(16, at.dayOfMonth)
        assertEquals(7, at.hour)
        assertEquals(5, at.minute)
    }

    @Test fun weekdaysKeepTheClockAndSkipWeekends() {
        val friday = now.minusDays(1)
        val monday = now.plusDays(2).withHour(8).withMinute(30).toInstant().toEpochMilli()
        assertEquals(monday, parseScheduleWhen("8点半", "工作日", now).nextAt)
        assertEquals(monday, parseScheduleWhen("08:30", "weekdays", friday).nextAt)
        assertEquals(monday, nextAfterRun("weekdays", 8, 30, friday.withHour(8).withMinute(30)))
        assertEquals(friday.withHour(11).toInstant().toEpochMilli(), nextAfterRun("weekdays", 11, 0, friday))
        assertEquals(null, nextAfterRun("once", 8, 30, friday))
        assertEquals(now.plusDays(1).withHour(8).withMinute(30).toInstant().toEpochMilli(),
            parseScheduleWhen("明天8点半", "一次", now).nextAt)
    }

    @Test fun invalidTimesAreRejectedInsteadOfSchedulingSomethingElse() {
        listOf("08:60", "24:00", "2026-02-30 09:00", "0分钟后", "今天9点", "3天后").forEach { time ->
            assertTrue(time, runCatching { parseScheduleWhen(time, "once", now) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { parseScheduleWhen("1小时后", "daily", now) }.isFailure)
        assertTrue(runCatching { parseScheduleWhen("08:00", "weekly", now) }.isFailure)
    }

    @Test fun autoModeSchedulesWithoutImmediateDeviceActions() {
        listOf("中午12点帮我打开相机", "每天08:00打开相机", "工作日早上八点提醒我喝水", "10分钟后提醒我喝水", "明天8点半打开相机").forEach {
            val plan = planMessage(it)
            assertEquals(ChatMode.TASK, plan.mode)
            assertEquals(listOf("schedule_task", "schedule_list", "device_status"), plan.tools)
            assertTrue(!plan.needsOverlay)
        }
        assertEquals(listOf("schedule_list"), planMessage("查看我的定时任务").tools)
        assertEquals(ChatMode.CHAT, planMessage("每天08:00打开相机会不会耗电？").mode)
        assertEquals(ChatMode.CHAT, planMessage("怎么设置定时任务").mode)
    }
}
