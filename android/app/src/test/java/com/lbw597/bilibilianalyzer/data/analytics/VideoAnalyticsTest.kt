package com.lbw597.bilibilianalyzer.data.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoAnalyticsTest {
    @Test
    fun analyzerReportsCompletedAnalysisPassesInOrder() {
        val progress = mutableListOf<Pair<Int, Int>>()

        VideoAnalyzer.analyze(
            comments = emptyList(),
            danmaku = emptyList(),
            durationSeconds = 120,
            onProgress = { completed, total -> progress += completed to total },
        )

        assertEquals(listOf(0, 1, 2, 3, 4), progress.map { it.first })
        assertTrue(progress.all { it.second == 4 })
    }

    @Test
    fun dictionaryMatchesDesktopRegressionCases() {
        val cases = mapOf(
            "太好了真棒" to "positive",
            "这视频真烂" to "negative",
            "牛逼厉害" to "positive",
            "不好看" to "negative",
            "不是很喜欢" to "negative",
            "没那么好看" to "negative",
            "一点都不好笑" to "negative",
            "不愧是经典" to "positive",
            "特别好" to "positive",
            "差不多吧" to "neutral",
            "美国人" to "neutral",
            "水平很高" to "neutral",
            "永远的神" to "positive",
            "粗制滥造" to "negative",
            "UP主辛苦了" to "positive",
            "[星星眼][打call]" to "positive",
            "不喜欢[给心心]" to "neutral",
        )
        for ((text, expected) in cases) assertEquals(text, expected, SentimentClassifier.classify(text))
    }

    @Test
    fun computesCommentsRepliesOwnerRateAndDanmakuBuckets() {
        val comments = listOf(
            AnalysisComment(1, 10, "太好看了", 2, 3, upReplied = false, replyMids = setOf(42)),
            AnalysisComment(2, 11, "真烂", 9, 1),
        )
        val danmaku = listOf(
            AnalysisDanmaku(0, 1, 0xFFFFFF, 0, "好看"),
            AnalysisDanmaku(10_000, 4, 0xFFFFFF, 1, "真棒"),
        )
        val result = VideoAnalyzer.analyze(comments, danmaku, durationSeconds = 120, ownerMid = 42)

        assertEquals(2L, result.comments)
        assertEquals(4L, result.subReplies)
        assertEquals(1L, result.upReplyCount)
        assertEquals(9L, result.topComments.first().likes)
        assertEquals(1L, result.sentiment.positive)
        assertEquals(1L, result.sentiment.negative)
        assertEquals(1.0, result.danmakuDensityPerMinute, 0.0001)
        assertEquals(listOf(1L, 1L), result.heatmap10Seconds)
        assertEquals(1L, result.modeCounts["滚动"])
        assertEquals(1L, result.modeCounts["底部"])
    }

    @Test
    fun emptyInputHasExplicitUnavailableSentimentAndNoFabricatedDuration() {
        val result = VideoAnalyzer.analyze(emptyList(), emptyList(), durationSeconds = null)
        assertEquals("unavailable", result.sentiment.method)
        assertEquals("unknown", result.sentiment.context)
        assertEquals(0.0, result.danmakuDensityPerMinute, 0.0)
        assertEquals(emptyList<Long>(), result.heatmap10Seconds)
        assertEquals(true, result.peaks.isEmpty())
    }
}
