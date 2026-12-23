package com.lbw597.bilibilianalyzer.data.store

import java.time.Instant
import java.time.OffsetDateTime

enum class ReportHistorySortOrder { NEWEST_FIRST, OLDEST_FIRST }

data class ReportHistoryQuery(
    val searchText: String = "",
    val sortOrder: ReportHistorySortOrder = ReportHistorySortOrder.NEWEST_FIRST,
)

/** Searches index metadata only; report payloads and comment text are never opened. */
fun queryReportHistory(
    reports: List<StoredMobileReport>,
    query: ReportHistoryQuery = ReportHistoryQuery(),
): List<StoredMobileReport> {
    val needle = query.searchText.trim()
    val filtered = if (needle.isEmpty()) reports else reports.filter { report ->
        report.reportId.contains(needle, ignoreCase = true) ||
            report.seriesName.contains(needle, ignoreCase = true) ||
            report.collectorStatus.contains(needle, ignoreCase = true)
    }

    val timestamps = filtered.associateWith { parseExportedAt(it.exportedAt) }
    return filtered.sortedWith { left, right ->
        val leftInstant = timestamps[left]
        val rightInstant = timestamps[right]
        val timestampOrder = when {
            leftInstant == null && rightInstant != null -> 1
            leftInstant != null && rightInstant == null -> -1
            leftInstant != null && rightInstant != null -> {
                if (query.sortOrder == ReportHistorySortOrder.NEWEST_FIRST) {
                    rightInstant.compareTo(leftInstant)
                } else {
                    leftInstant.compareTo(rightInstant)
                }
            }
            else -> 0
        }
        if (timestampOrder != 0) timestampOrder else left.storageKey.compareTo(right.storageKey)
    }
}

private fun parseExportedAt(value: String): Instant? = try {
    OffsetDateTime.parse(value).toInstant()
} catch (_: RuntimeException) {
    null
}
