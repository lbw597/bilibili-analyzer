package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.MobileVideo

/** A compact row suitable for a report comparison table. */
data class RankedVideo<T>(
    val aid: String,
    val title: String,
    val value: T,
)

data class ReportVideoRankings(
    val views: List<RankedVideo<Long>>,
    val comments: List<RankedVideo<Long>>,
    val danmaku: List<RankedVideo<Long>>,
    /** Null means sentiment was unavailable or had no classified-comment denominator. */
    val negativeRate: List<RankedVideo<Double?>>,
)

/** Builds stable descending top-N rankings, capped at five videos per metric. */
object ReportVideoRankingAnalytics {
    const val MAX_TOP_N = 5

    fun rank(videos: List<MobileVideo>, limit: Int = MAX_TOP_N): ReportVideoRankings {
        require(limit in 0..MAX_TOP_N) { "limit must be between 0 and $MAX_TOP_N" }
        return ReportVideoRankings(
            views = rankBy(videos, limit) { it.metrics.views },
            comments = rankBy(videos, limit) { it.metrics.comments },
            danmaku = rankBy(videos, limit) { it.metrics.danmaku },
            negativeRate = rankNegativeRate(videos, limit),
        )
    }

    /** Negative comments divided by classified comments, excluding abstained/unprocessed comments. */
    fun negativeRate(video: MobileVideo): Double? {
        val sentiment = video.sentiment
        if (sentiment.method == "unavailable" || sentiment.classified <= 0) return null
        require(sentiment.negative in 0..sentiment.classified) {
            "negative count must be within the classified-comment denominator"
        }
        return sentiment.negative.toDouble() / sentiment.classified.toDouble()
    }

    private fun <T : Comparable<T>> rankBy(
        videos: List<MobileVideo>,
        limit: Int,
        metric: (MobileVideo) -> T,
    ): List<RankedVideo<T>> = videos.asSequence()
        .map { RankedVideo(it.aid, it.title, metric(it)) }
        .sortedWith(compareByDescending<RankedVideo<T>> { it.value }.thenBy { it.aid }.thenBy { it.title })
        .take(limit)
        .toList()

    private fun rankNegativeRate(videos: List<MobileVideo>, limit: Int): List<RankedVideo<Double?>> =
        videos.asSequence()
            .map { RankedVideo(it.aid, it.title, negativeRate(it)) }
            .sortedWith(
                compareBy<RankedVideo<Double?>> { if (it.value == null) 1 else 0 }
                    .thenByDescending { it.value ?: 0.0 }
                    .thenBy { it.aid }
                    .thenBy { it.title },
            )
            .take(limit)
            .toList()
}
