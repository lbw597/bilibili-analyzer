package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.CommentQuote
import com.lbw597.bilibilianalyzer.DanmakuPeak
import com.lbw597.bilibilianalyzer.SentimentSummary
import java.util.Locale
import kotlin.math.sqrt

data class AnalysisComment(
    val rpid: Long,
    val mid: Long,
    val content: String,
    val likes: Long,
    val replyCount: Long,
    val upReplied: Boolean = false,
    val replyMids: Set<Long> = emptySet(),
    val createdAtSeconds: Long? = null,
)

data class AnalysisDanmaku(
    val progressMillis: Long,
    val mode: Int,
    val color: Int,
    val pool: Int,
    val content: String,
)

data class SentimentPoint(val second: Long, val positive: Long, val neutral: Long, val negative: Long) {
    val total: Long get() = positive + neutral + negative
}

data class VideoAnalysis(
    val comments: Long,
    val subReplies: Long,
    val averageLikes: Double,
    val upReplyCount: Long,
    val sentiment: SentimentSummary,
    val topComments: List<CommentQuote>,
    val danmaku: Long,
    val danmakuDensityPerMinute: Double,
    val modeCounts: Map<String, Long>,
    val poolCounts: Map<String, Long>,
    val topColors: List<Pair<String, Long>>,
    val heatmap10Seconds: List<Long>,
    val peaks: List<DanmakuPeak>,
    val sentimentCurve60Seconds: List<SentimentPoint>,
    val insights: com.lbw597.bilibilianalyzer.VideoInsights? = null,
)

/** Per-video metrics shared by previews, stored reports, and collection jobs. */
object VideoAnalyzer {
    private const val HEATMAP_MAX_BUCKETS = 10_000

    fun analyze(
        comments: List<AnalysisComment>,
        danmaku: List<AnalysisDanmaku>,
        durationSeconds: Long?,
        ownerMid: Long = 0,
        onProgress: (completedSteps: Int, totalSteps: Int) -> Unit = { _, _ -> },
    ): VideoAnalysis {
        onProgress(0, 4)
        val labels = comments.map { SentimentClassifier.classify(it.content) }
        val counts = labels.groupingBy { it }.eachCount()
        val classified = comments.size.toLong()
        val replies = comments.sumOf { it.replyCount.coerceAtLeast(0) }
        val upReplies = comments.count { it.upReplied || (ownerMid > 0 && ownerMid in it.replyMids) }.toLong()
        val sentiment = SentimentSummary(
            method = if (comments.isEmpty()) "unavailable" else "dictionary",
            modelId = null,
            modelRevision = null,
            context = if (comments.isEmpty()) "unknown" else "comment_only",
            positive = (counts["positive"] ?: 0).toLong(),
            neutral = (counts["neutral"] ?: 0).toLong(),
            negative = (counts["negative"] ?: 0).toLong(),
            classified = classified,
            abstained = 0,
            unprocessed = 0,
            total = classified,
            coverage = if (classified == 0L) 0.0 else 1.0,
        )
        val topComments = comments.asSequence()
            .sortedWith(compareByDescending<AnalysisComment> { it.likes }.thenBy { it.rpid })
            .take(3)
            .map { CommentQuote(it.content.trim().take(140), it.likes.coerceAtLeast(0), it.replyCount.coerceAtLeast(0)) }
            .toList()
        onProgress(1, 4)

        val modeNames = mapOf(1 to "滚动", 4 to "底部", 5 to "顶部", 6 to "逆向", 7 to "高级")
        val modes = danmaku.groupingBy { modeNames[it.mode] ?: "未知(" + it.mode + ")" }.eachCount()
            .mapValues { it.value.toLong() }
        val poolNames = mapOf(0 to "普通", 1 to "字幕", 2 to "特殊")
        val pools = danmaku.groupingBy { poolNames[it.pool] ?: "未知(" + it.pool + ")" }.eachCount()
            .mapValues { it.value.toLong() }
        val colors = danmaku.asSequence().filter { it.color != 0 }
            .groupingBy { String.format(Locale.ROOT, "#%06X", it.color and 0xFFFFFF) }.eachCount()
            .map { it.key to it.value.toLong() }
            .sortedWith(compareByDescending<Pair<String, Long>> { it.second }.thenBy { it.first })
            .take(10)
        onProgress(2, 4)

        val maxProgress = danmaku.maxOfOrNull { it.progressMillis.coerceAtLeast(0) } ?: 0
        val bucketCount = if (danmaku.isEmpty()) 0 else minOf(HEATMAP_MAX_BUCKETS, (maxProgress / 10_000 + 1).toInt())
        val heat = MutableList(bucketCount) { 0L }
        val curve = sortedMapOf<Long, MutableList<Long>>()
        for (item in danmaku) {
            val progress = item.progressMillis.coerceAtLeast(0)
            val heatIndex = (progress / 10_000).coerceAtMost((bucketCount - 1).coerceAtLeast(0).toLong()).toInt()
            if (bucketCount > 0) heat[heatIndex]++
            val second = (progress / 60_000) * 60
            val point = curve.getOrPut(second) { mutableListOf(0L, 0L, 0L) }
            when (SentimentClassifier.classify(item.content)) {
                "positive" -> point[0]++
                "negative" -> point[2]++
                else -> point[1]++
            }
        }
        val sentimentCurve = curve.map { (second, values) -> SentimentPoint(second, values[0], values[1], values[2]) }
        val density = if (durationSeconds != null && durationSeconds > 0 && danmaku.isNotEmpty())
            roundOneDecimal(danmaku.size * 60.0 / durationSeconds)
        else 0.0
        val peaks = detectPeaks(danmaku)
        onProgress(3, 4)
        val insights = VideoInsightsAnalyzer.analyze(comments, danmaku)
        onProgress(4, 4)

        return VideoAnalysis(
            comments = comments.size.toLong(),
            subReplies = replies,
            averageLikes = if (comments.isEmpty()) 0.0 else roundOneDecimal(
                comments.sumOf { it.likes.coerceAtLeast(0) }.toDouble() / comments.size,
            ),
            upReplyCount = upReplies,
            sentiment = sentiment,
            topComments = topComments,
            danmaku = danmaku.size.toLong(),
            danmakuDensityPerMinute = density,
            modeCounts = modes,
            poolCounts = pools,
            topColors = colors,
            heatmap10Seconds = heat,
            peaks = peaks,
            sentimentCurve60Seconds = sentimentCurve,
            insights = insights,
        )
    }

    private fun detectPeaks(items: List<AnalysisDanmaku>): List<DanmakuPeak> {
        if (items.isEmpty()) return emptyList()
        val window = 6_000L
        val maxTime = items.maxOf { it.progressMillis.coerceAtLeast(0) }
        val bucketCount = (maxTime / window + 1).coerceAtMost(HEATMAP_MAX_BUCKETS.toLong()).toInt()
        val buckets = LongArray(bucketCount)
        for (item in items) {
            val bucket = (item.progressMillis.coerceAtLeast(0) / window).coerceAtMost((bucketCount - 1).toLong()).toInt()
            buckets[bucket]++
        }
        val mean = buckets.sum().toDouble() / buckets.size
        val variance = buckets.sumOf { (it - mean) * (it - mean) } / buckets.size
        val threshold = mean + 2 * if (variance > 0) sqrt(variance) else 1.0
        data class Peak(var second: Long, var density: Long, val samples: MutableList<String>)
        val merged = mutableListOf<Peak>()
        for ((index, amount) in buckets.withIndex()) {
            if (amount < threshold || amount < 3) continue
            val start = index * window
            val samples = items.asSequence()
                .filter { it.progressMillis >= start && it.progressMillis < start + window }
                .take(8).map { it.content }.toMutableList()
            val previous = merged.lastOrNull()
            if (previous != null && start / 1000 - previous.second <= 12) {
                if (amount > previous.density) {
                    previous.second = start / 1000
                    previous.density = amount
                }
                previous.samples.addAll(samples)
                while (previous.samples.size > 4) previous.samples.removeAt(previous.samples.lastIndex)
            } else {
                merged += Peak(start / 1000, amount, samples.take(4).toMutableList())
            }
        }
        return merged.sortedByDescending { it.density }.take(5).map { DanmakuPeak(it.second, it.density, it.samples, null) }
    }

    private fun roundOneDecimal(value: Double): Double = kotlin.math.round(value * 10) / 10
}
