package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.MobileVideo
import com.lbw597.bilibilianalyzer.ReportSummary
import com.lbw597.bilibilianalyzer.VideoMetrics
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionResult
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionStrategy
import com.lbw597.bilibilianalyzer.data.collector.CollectionCompleteness
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

data class CollectedVideoAnalysis(
    val video: WeeklyVideo,
    val analysis: VideoAnalysis,
    val collection: CommentCollectionResult,
)

/** Builds the shared v1 report from completed native collection results. */
object NativeReportFactory {
    fun build(
        series: WeeklySeries?,
        collected: List<CollectedVideoAnalysis>,
        plannedVideos: Int,
        completedVideos: Int,
        runId: String = UUID.randomUUID().toString(),
        reportId: String = "android-" + UUID.randomUUID().toString(),
        exportedAt: OffsetDateTime = OffsetDateTime.now(ZoneOffset.UTC),
    ): MobileReport {
        require(plannedVideos >= 0)
        require(completedVideos >= 0 && completedVideos <= plannedVideos)
        require(collected.size == completedVideos) {
            "completedVideos must match the number of video analyses"
        }
        val videos = collected.map { item ->
            val source = item.video
            val analysis = item.analysis
            val strategy = when (item.collection.strategy) {
                CommentCollectionStrategy.TIME -> "time"
                CommentCollectionStrategy.MAXIMIZED -> "maximized"
                CommentCollectionStrategy.FULL -> "full"
            }
            val completeness = when (item.collection.completeness) {
                CollectionCompleteness.COMPLETE -> "complete"
                CollectionCompleteness.PARTIAL -> "partial"
                CollectionCompleteness.UNKNOWN -> "unknown"
            }
            val peaks = analysis.peaks.map { peak ->
                peak.copy(bilibiliUrl = videoUrl(source.bvid, peak.second))
            }
            MobileVideo(
                aid = source.aid.toString(),
                bvid = source.bvid,
                title = source.title,
                ownerName = source.ownerName,
                bilibiliUrl = videoUrl(source.bvid, null),
                durationSeconds = source.durationSeconds.takeIf { it > 0 }?.toDouble(),
                collectionStrategy = strategy,
                collectionCompleteness = completeness,
                reportedTotal = item.collection.reportedTotal,
                metrics = VideoMetrics(
                    views = source.views,
                    comments = analysis.comments,
                    subReplies = analysis.subReplies,
                    danmaku = analysis.danmaku,
                    danmakuDensityPerMinute = analysis.danmakuDensityPerMinute,
                ),
                sentiment = analysis.sentiment,
                topComments = analysis.topComments,
                peaks = peaks,
                insights = analysis.insights,
            )
        }
        val summary = ReportSummary(
            videos = videos.size.toLong(),
            comments = videos.sumOf { it.metrics.comments },
            subReplies = videos.sumOf { it.metrics.subReplies },
            danmaku = videos.sumOf { it.metrics.danmaku },
            views = videos.sumOf { it.metrics.views },
        )
        val status = when {
            plannedVideos == 0 -> "unknown"
            completedVideos == plannedVideos -> "complete"
            else -> "partial"
        }
        return MobileReport(
            reportId = reportId,
            exportedAt = exportedAt.toString(),
            sourceRunId = runId,
            generatedAtRaw = null,
            sourceTimezone = null,
            seriesNumber = series?.number,
            seriesName = series?.name.orEmpty(),
            collectorStatus = status,
            completedVideos = completedVideos.takeIf { plannedVideos > 0 }?.toLong(),
            plannedVideos = plannedVideos.takeIf { plannedVideos > 0 }?.toLong(),
            summary = summary,
            videos = videos,
        )
    }

    private fun videoUrl(bvid: String, second: Long?): String? {
        if (!bvid.matches(Regex("^BV[A-Za-z0-9]{1,32}$"))) return null
        return "https://www.bilibili.com/video/" + bvid + (second?.let { "?t=" + it.coerceAtLeast(0) } ?: "")
    }
}
