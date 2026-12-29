package com.redmola.calchider.util

import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** Builds date section labels ("오늘", "어제", "이번 주", "이번 달", "2026년 3월"). */
object DateGrouper {
    fun label(timestamp: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val date = Instant.ofEpochMilli(timestamp).atZone(zone).toLocalDate()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val days = ChronoUnit.DAYS.between(date, today)
        return when {
            days == 0L -> "오늘"
            days == 1L -> "어제"
            days in 2L..6L -> "이번 주"
            date.year == today.year && date.month == today.month -> "이번 달"
            else -> "${date.year}년 ${date.monthValue}월"
        }
    }
}
