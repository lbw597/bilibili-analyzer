package com.lbw597.bilibilianalyzer.data.store

import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySnapshot
import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySummarizer
import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySummary
import java.time.Instant
import java.time.OffsetDateTime

/** Summary rows and their readable targets are produced from the same loaded snapshots. */
data class ReportHistoryNavigation(
    val summaries: List<ReportHistorySummary> = emptyList(),
    val storageKeysByGroup: Map<String, String> = emptyMap(),
)

/** Loads each snapshot once; a null result excludes an unreadable report from rows and targets. */
fun buildReportHistoryNavigation(
    reports: List<StoredMobileReport>,
    loadSnapshot: (StoredMobileReport) -> ReportHistorySnapshot?,
): ReportHistoryNavigation {
    val readable = reports.mapNotNull { report ->
        loadSnapshot(report)?.let { ReadableHistorySnapshot(report.storageKey, it) }
    }
    // Match the summarizer's reportId de-duplication before resolving targets. Matching just the
    // summary's group and exportedAt can otherwise select a losing duplicate with different data.
    val unique = readable.groupBy { it.snapshot.reportId }.values.map { duplicates ->
        duplicates.maxWithOrNull(duplicateReportComparator)!!
    }
    val summaries = ReportHistorySummarizer.summarizeSnapshots(unique.map { it.snapshot })
    val targets = summaries.mapNotNull { summary ->
        val newest = unique.asSequence()
            .filter { it.snapshot.navigationGroupKey() == summary.groupKey }
            // Use the summarizer comparator with the same group iteration order, so exact ties
            // resolve to the same snapshot that supplied latestExportedAt and seriesName.
            .maxWithOrNull(summaryNewestComparator)
        newest?.let { summary.groupKey to it.storageKey }
    }.toMap()
    return ReportHistoryNavigation(summaries, targets)
}

private data class ReadableHistorySnapshot(
    val storageKey: String,
    val snapshot: ReportHistorySnapshot,
)

private fun ReportHistorySnapshot.navigationGroupKey(): String =
    seriesNumber?.let { "series:$it" } ?: "report:$reportId"

private val summaryNewestComparator = Comparator<ReadableHistorySnapshot> { left, right ->
    val leftSnapshot = left.snapshot
    val rightSnapshot = right.snapshot
    val byInstant = compareSnapshotTime(leftSnapshot.exportedAt, rightSnapshot.exportedAt)
    if (byInstant != 0) byInstant else canonicalTieKey(leftSnapshot).compareTo(canonicalTieKey(rightSnapshot))
}

private val duplicateReportComparator = Comparator<ReadableHistorySnapshot> { left, right ->
    val bySnapshot = summaryNewestComparator.compare(left, right)
    if (bySnapshot != 0) bySnapshot else right.storageKey.compareTo(left.storageKey)
}

/** Mirrors ReportHistorySummarizer's timestamp ordering, including raw-string tie breaking. */
private fun compareSnapshotTime(left: String, right: String): Int {
    val leftInstant = parseInstant(left)
    val rightInstant = parseInstant(right)
    return when {
        leftInstant != null && rightInstant != null -> {
            val byInstant = leftInstant.compareTo(rightInstant)
            if (byInstant != 0) byInstant else left.compareTo(right)
        }
        leftInstant != null -> 1
        rightInstant != null -> -1
        else -> left.compareTo(right)
    }
}

private fun parseInstant(raw: String): Instant? =
    runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()

/** Mirrors the summarizer's final deterministic tie key for duplicate report IDs. */
private fun canonicalTieKey(report: ReportHistorySnapshot): String = buildString {
    append(report.sourceRunId).append('|')
    append(report.seriesNumber ?: Long.MIN_VALUE).append('|')
    append(report.seriesName).append('|')
    append(report.collectorStatus).append('|')
    append(report.completedVideos ?: Long.MIN_VALUE).append('|')
    append(report.plannedVideos ?: Long.MIN_VALUE).append('|')
    append(report.summary.videos).append('|')
    append(report.summary.comments).append('|')
    append(report.summary.danmaku).append('|')
    append(report.summary.subReplies).append('|').append(report.summary.views)
    append('|').append(report.positive).append(',')
    append(report.neutral).append(',')
    append(report.negative)
}
