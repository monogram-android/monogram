package org.monogram.core.ui.components

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/**
 * Formats a unix timestamp (seconds or millis) for a chat-list row: `07:57` today,
 * `Yesterday`, or `11 Sep`. [nowMillis] is injectable so the result is testable.
 */
fun formatChatTime(
    epoch: Long?,
    nowMillis: Long = System.currentTimeMillis(),
    yesterdayLabel: String = "Yesterday",
): String {
    if (epoch == null || epoch <= 0L) return ""
    val millis = if (epoch < 10_000_000_000L) epoch * 1000L else epoch
    val zone = ZoneId.systemDefault()
    val thenDt = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone)
    val nowDate = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val thenDate = thenDt.toLocalDate()
    return when {
        thenDate == nowDate -> formatClock(thenDt.hour, thenDt.minute)
        thenDate == nowDate.minusDays(1) -> yesterdayLabel
        else -> {
            val locale = Locale.getDefault()
            val month = thenDt.month.getDisplayName(TextStyle.SHORT, locale)
            "${thenDt.dayOfMonth} $month"
        }
    }
}

private fun formatClock(hour: Int, minute: Int): String = buildString(5) {
    append((hour / 10 + '0'.code).toChar())
    append((hour % 10 + '0'.code).toChar())
    append(':')
    append((minute / 10 + '0'.code).toChar())
    append((minute % 10 + '0'.code).toChar())
}
