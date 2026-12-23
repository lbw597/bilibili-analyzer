package com.lbw597.bilibilianalyzer.data.analytics

import java.time.Instant
import java.time.OffsetDateTime

data class IssuePeriodTrend(
    val seriesNumber: Long,
    val seriesName: String,
    val collectorStatus: String,
    val reportCount: Int,
    val completedVideos: Long?,
    val plannedVideos: Long?,
    val videos: Long,
    val averageCommentsPerVideo: Double?,
    val averageDanmakuPerVideo: Double?,
    /** Null means collection status was unknown or the denominator was invalid; zero is known empty. */
    val classifiedComments: Long?,
    val negativeRate: Double?,
)

data class IssueComparison(
    val previous: IssuePeriodTrend,
    val current: IssuePeriodTrend,
    val averageCommentsChange: Double?,
    val averageDanmakuChange: Double?,
    /** Current negative rate minus previous rate, in percentage points. */
    val negativeRateChangePercentagePoints: Double?,
)

/** Deterministic adjacent-issue comparisons derived only from the supplied report summaries. */
object IssueComparisonAnalytics {
    fun compare(summaries: List<ReportHistorySummary>): List<IssueComparison> {
        val periods = summaries.asSequence()
            .filter { (it.seriesNumber ?: 0) > 0 }
            .groupBy { it.seriesNumber!! }
            .values
            .map { duplicates -> duplicates.maxWithOrNull(summaryNewestComparator)!! }
            .sortedBy { it.seriesNumber }
            .map(::toPeriodTrend)

        return periods.zipWithNext { previous, current ->
            IssueComparison(
                previous = previous,
                current = current,
                averageCommentsChange = difference(previous.averageCommentsPerVideo, current.averageCommentsPerVideo),
                averageDanmakuChange = difference(previous.averageDanmakuPerVideo, current.averageDanmakuPerVideo),
                negativeRateChangePercentagePoints = difference(previous.negativeRate, current.negativeRate)?.times(100.0),
            )
        }
    }

    private fun toPeriodTrend(summary: ReportHistorySummary): IssuePeriodTrend {
        val videos = summary.totalVideos.takeIf { it > 0 }
        val classified = classifiedComments(summary)
        return IssuePeriodTrend(
            seriesNumber = summary.seriesNumber!!,
            seriesName = summary.seriesName,
            collectorStatus = summary.collectorStatus,
            reportCount = summary.reportCount,
            completedVideos = summary.completedVideos,
            plannedVideos = summary.plannedVideos,
            videos = summary.totalVideos,
            averageCommentsPerVideo = videos?.let { summary.totalComments.toDouble() / it },
            averageDanmakuPerVideo = videos?.let { summary.totalDanmaku.toDouble() / it },
            classifiedComments = classified,
            negativeRate = if (classified != null && classified > 0L) summary.negative.toDouble() / classified else null,
        )
    }

    private fun classifiedComments(summary: ReportHistorySummary): Long? {
        if (summary.collectorStatus.equals(STATUS_UNKNOWN, ignoreCase = true)) return null
        return try {
            Math.addExact(Math.addExact(summary.positive, summary.neutral), summary.negative)
                .takeIf { it >= 0L }
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun difference(previous: Double?, current: Double?): Double? =
        if (previous == null || current == null) null else current - previous

    private val summaryNewestComparator = Comparator<ReportHistorySummary> { left, right ->
        val leftInstant = parseInstant(left.latestExportedAt)
        val rightInstant = parseInstant(right.latestExportedAt)
        val byTime = when {
            leftInstant != null && rightInstant != null -> {
                val byInstant = leftInstant.compareTo(rightInstant)
                if (byInstant != 0) byInstant else left.latestExportedAt.compareTo(right.latestExportedAt)
            }
            leftInstant != null -> 1
            rightInstant != null -> -1
            else -> left.latestExportedAt.compareTo(right.latestExportedAt)
        }
        if (byTime != 0) byTime else summaryTieComparator.compare(left, right)
    }

    private val summaryTieComparator = compareBy<ReportHistorySummary> { it.groupKey }
        .thenBy { it.seriesName }
        .thenBy { it.reportCount }
        .thenBy { it.collectorStatus }
        .thenBy { it.completedVideos }
        .thenBy { it.plannedVideos }
        .thenBy { it.totalVideos }
        .thenBy { it.totalComments }
        .thenBy { it.totalDanmaku }
        .thenBy { it.positive }
        .thenBy { it.neutral }
        .thenBy { it.negative }

    private fun parseInstant(raw: String): Instant? =
        runCatching { OffsetDateTime.parse(raw).toInstant() }.getOrNull()

    private const val STATUS_UNKNOWN = "unknown"
}
