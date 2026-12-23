package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.CommentQuote
import com.lbw597.bilibilianalyzer.DanmakuPeak
import com.lbw597.bilibilianalyzer.MobileVideo
import com.lbw597.bilibilianalyzer.SentimentSummary
import com.lbw597.bilibilianalyzer.VideoMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ReportVideoRankingsTest {
    @Test
    fun emptyAndSingleVideoInputsReturnExpectedRows() {
        val empty = ReportVideoRankingAnalytics.rank(emptyList())
        assertEquals(emptyList<RankedVideo<Long>>(), empty.views)
        assertEquals(emptyList<RankedVideo<Long>>(), empty.comments)
        assertEquals(emptyList<RankedVideo<Long>>(), empty.danmaku)
        assertEquals(emptyList<RankedVideo<Double?>>(), empty.negativeRate)

        val single = ReportVideoRankingAnalytics.rank(listOf(video("1", "唯一", views = 10, comments = 2, danmaku = 8)))
        assertEquals(listOf("1"), single.views.map { it.aid })
        assertEquals(listOf("1"), single.comments.map { it.aid })
        assertEquals(listOf("1"), single.danmaku.map { it.aid })
        assertEquals(listOf("1"), single.negativeRate.map { it.aid })
    }

    @Test
    fun ranksEachMetricDescending() {
        val rankings = ReportVideoRankingAnalytics.rank(
            listOf(
                video("1", "甲", views = 10, comments = 7, danmaku = 2),
                video("2", "乙", views = 30, comments = 1, danmaku = 9),
                video("3", "丙", views = 20, comments = 5, danmaku = 4),
            ),
        )

        assertEquals(listOf("2", "3", "1"), rankings.views.map { it.aid })
        assertEquals(listOf("1", "3", "2"), rankings.comments.map { it.aid })
        assertEquals(listOf("2", "3", "1"), rankings.danmaku.map { it.aid })
    }

    @Test
    fun metricTiesUseAidThenTitleAndIgnoreInputOrder() {
        val tied = listOf(
            video("2", "Z 标题", views = 100),
            video("1", "B 标题", views = 100),
            video("1", "A 标题", views = 100),
        )

        val forward = ReportVideoRankingAnalytics.rank(tied).views
        val reverse = ReportVideoRankingAnalytics.rank(tied.reversed()).views

        assertEquals(listOf("1:A 标题", "1:B 标题", "2:Z 标题"), forward.map { it.aid + ":" + it.title })
        assertEquals(forward, reverse)
    }

    @Test
    fun rankingsAreTruncatedToRequestedTopNAndNeverExceedFive() {
        val videos = (1L..8L).map { id -> video(id.toString(), "视频 $id", views = id * 10) }

        val topThree = ReportVideoRankingAnalytics.rank(videos, limit = 3)
        assertEquals(listOf("8", "7", "6"), topThree.views.map { it.aid })
        assertEquals(3, topThree.views.size)
        assertEquals(5, ReportVideoRankingAnalytics.rank(videos).views.size)
        assertThrows(IllegalArgumentException::class.java) { ReportVideoRankingAnalytics.rank(videos, limit = 6) }
    }

    @Test
    fun negativeShareUsesClassifiedDenominatorAndReturnsNullWhenUnclassified() {
        val known = video("1", "负面占比", sentiment = sentiment(
            negative = 2, classified = 4, total = 10, method = "model",
        ))
        val neutral = video("2", "仅分类分母", sentiment = sentiment(
            negative = 1, classified = 2, total = 7, method = "dictionary",
        ))
        val unavailable = video("3", "不可用", sentiment = sentiment(
            negative = 0, classified = 0, total = 10, method = "unavailable",
        ))
        val zeroClassified = video("4", "零分母", sentiment = sentiment(
            negative = 0, classified = 0, total = 8, method = "model",
        ))

        assertEquals(0.5, ReportVideoRankingAnalytics.negativeRate(known)!!, 1e-12)
        assertEquals(0.5, ReportVideoRankingAnalytics.negativeRate(neutral)!!, 1e-12)
        assertNull(ReportVideoRankingAnalytics.negativeRate(unavailable))
        assertNull(ReportVideoRankingAnalytics.negativeRate(zeroClassified))
        val ranking = ReportVideoRankingAnalytics.rank(listOf(unavailable, zeroClassified, known, neutral)).negativeRate
        assertEquals(listOf("1", "2", "3", "4"), ranking.map { it.aid })
        assertEquals(0.5, ranking[0].value!!, 1e-12)
        assertEquals(0.5, ranking[1].value!!, 1e-12)
        assertNull(ranking[2].value)
        assertNull(ranking[3].value)
    }

    private fun video(
        aid: String,
        title: String,
        views: Long = 0,
        comments: Long = 0,
        danmaku: Long = 0,
        sentiment: SentimentSummary = sentiment(negative = 0, classified = 1, total = 1, method = "dictionary"),
    ) = MobileVideo(
        aid = aid,
        bvid = null,
        title = title,
        ownerName = "合成UP",
        bilibiliUrl = null,
        durationSeconds = null,
        collectionStrategy = "time",
        collectionCompleteness = "complete",
        reportedTotal = null,
        metrics = VideoMetrics(views, comments, 0, danmaku, 0.0),
        sentiment = sentiment,
        topComments = emptyList<CommentQuote>(),
        peaks = emptyList<DanmakuPeak>(),
    )

    private fun sentiment(
        negative: Long,
        classified: Long,
        total: Long,
        method: String,
    ) = SentimentSummary(
        method = method,
        modelId = null,
        modelRevision = null,
        context = if (method == "unavailable") "unknown" else "comment_only",
        positive = (classified - negative).coerceAtLeast(0),
        neutral = 0,
        negative = negative,
        classified = classified,
        abstained = 0,
        unprocessed = total - classified,
        total = total,
        coverage = if (total == 0L) 0.0 else classified.toDouble() / total,
    )
}
