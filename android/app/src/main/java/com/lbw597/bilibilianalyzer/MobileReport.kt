package com.lbw597.bilibilianalyzer

data class MobileReport(
    val reportId: String,
    val exportedAt: String,
    val sourceRunId: String = "android-run",
    val generatedAtRaw: String? = null,
    val sourceTimezone: String? = null,
    val seriesNumber: Long?,
    val seriesName: String,
    val collectorStatus: String,
    val completedVideos: Long?,
    val plannedVideos: Long?,
    val summary: ReportSummary,
    val videos: List<MobileVideo>,
)

data class ReportSummary(
    val videos: Long,
    val comments: Long,
    val subReplies: Long,
    val danmaku: Long,
    val views: Long,
)

data class MobileVideo(
    val aid: String,
    val bvid: String?,
    val title: String,
    val ownerName: String,
    val bilibiliUrl: String?,
    val durationSeconds: Double?,
    val collectionStrategy: String,
    val collectionCompleteness: String,
    val reportedTotal: Long?,
    val metrics: VideoMetrics,
    val sentiment: SentimentSummary,
    val topComments: List<CommentQuote>,
    val peaks: List<DanmakuPeak>,
    val insights: VideoInsights? = null,
)

/** Optional native-only analytics. A null value means the older report did not collect them. */
data class VideoInsights(
    val frequentFragments: List<CountedText>,
    val emotes: List<CountedText>,
    val danmakuTimeline: DanmakuTimeline,
    val commentHours: CommentHourDistribution,
)

data class CountedText(val text: String, val count: Long)

data class DanmakuTimeline(
    val bucketWidthSeconds: Long,
    val buckets: List<DanmakuTimeBucket>,
)

/** startSecond labels the beginning of a time range, never an inferred event second. */
data class DanmakuTimeBucket(
    val startSecond: Long,
    val count: Long,
    val positive: Long,
    val neutral: Long,
    val negative: Long,
)

data class CommentHourDistribution(
    val timezone: String,
    val hours: List<Long>,
    val knownTimestampComments: Long,
    val missingTimestampComments: Long,
)

data class VideoMetrics(
    val views: Long,
    val comments: Long,
    val subReplies: Long,
    val danmaku: Long,
    val danmakuDensityPerMinute: Double,
)

data class SentimentSummary(
    val method: String,
    val modelId: String?,
    val modelRevision: String?,
    val context: String,
    val positive: Long,
    val neutral: Long,
    val negative: Long,
    val classified: Long,
    val abstained: Long,
    val unprocessed: Long,
    val total: Long,
    val coverage: Double,
)

data class CommentQuote(val text: String, val likes: Long, val replies: Long)

data class DanmakuPeak(
    val second: Long,
    val densityPerSixSeconds: Long,
    val samples: List<String>,
    val bilibiliUrl: String?,
)
