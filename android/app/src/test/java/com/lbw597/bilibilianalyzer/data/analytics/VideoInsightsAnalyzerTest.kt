package com.lbw597.bilibilianalyzer.data.analytics

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoInsightsAnalyzerTest {
    @Test
    fun timelineBucketCapIncludesTheLastSecondAtExactBoundaries() {
        for (lastSecond in listOf(719L, 720L, 1439L)) {
            val timeline = VideoInsightsAnalyzer.analyze(
                emptyList(),
                listOf(AnalysisDanmaku(lastSecond * 1000, 1, 0, 0, "中性")),
            ).danmakuTimeline
            assertTrue("too many buckets at $lastSecond", timeline.buckets.size <= VideoInsightsAnalyzer.MAX_NATIVE_BUCKETS)
            assertEquals(1L, timeline.buckets.sumOf { it.count })
            assertTrue(timeline.buckets.last().startSecond <= lastSecond)
            assertTrue(lastSecond < timeline.buckets.last().startSecond + timeline.bucketWidthSeconds)
        }
    }

    @Test
    fun countsFragmentsBilibiliEmotesEmojiAndShanghaiCommentHours() {
        val comments = listOf(
            AnalysisComment(1, 1, "有时间", 0, 0, createdAtSeconds = Instant.parse("2026-12-21T02:00:00Z").epochSecond),
            AnalysisComment(2, 2, "没有时间戳", 0, 0, createdAtSeconds = 0),
        )
        val danmaku = listOf(
            AnalysisDanmaku(0, 1, 0, 0, "Hello 世界 [doge] 😀真棒"),
            AnalysisDanmaku(1_000, 1, 0, 0, "HELLO 世界 [doge] 👩‍💻真棒"),
            AnalysisDanmaku(7_200_000, 1, 0, 0, "World 世界真烂"),
        )

        val insights = VideoInsightsAnalyzer.analyze(comments, danmaku)

        assertEquals(2L, insights.frequentFragments.first { it.text == "hello" }.count)
        assertEquals(3L, insights.frequentFragments.first { it.text == "世界" }.count)
        assertEquals(2L, insights.emotes.first { it.text == "[doge]" }.count)
        assertEquals(1L, insights.emotes.first { it.text == "👩‍💻" }.count)
        assertEquals("Asia/Shanghai", insights.commentHours.timezone)
        assertEquals(1L, insights.commentHours.hours[10])
        assertEquals(1L, insights.commentHours.knownTimestampComments)
        assertEquals(1L, insights.commentHours.missingTimestampComments)
        assertTrue(insights.danmakuTimeline.buckets.size <= VideoInsightsAnalyzer.MAX_BUCKETS)
        assertEquals(3L, insights.danmakuTimeline.buckets.sumOf { it.count })
        assertEquals(3L, insights.danmakuTimeline.buckets.sumOf { it.positive + it.neutral + it.negative })
        val last = insights.danmakuTimeline.buckets.last()
        assertTrue(last.startSecond <= 7200L)
        assertTrue(7200L < last.startSecond + insights.danmakuTimeline.bucketWidthSeconds)
    }

    @Test
    fun exactTopTermsRemainCorrectAcrossBoundedCandidateBatchesAndCapAtTwenty() {
        val danmaku = (0 until 4_100).map { index ->
            AnalysisDanmaku(index.toLong(), 1, 0, 0, "token$index token0")
        }
        val fragments = VideoInsightsAnalyzer.analyze(emptyList(), danmaku).frequentFragments

        assertEquals(20, fragments.size)
        assertEquals("token0", fragments.first().text)
        assertEquals(4_101L, fragments.first().count)
        assertEquals((1L..19L).toList(), fragments.drop(1).map { it.count })
    }

    @Test
    fun longTokensAreSkippedInsteadOfTruncatedIntoCollisions() {
        val fragments = VideoInsightsAnalyzer.analyze(
            emptyList(),
            listOf(AnalysisDanmaku(0, 1, 0, 0, "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx")),
        ).frequentFragments
        assertEquals(listOf("x".repeat(40)), fragments.map { it.text })
    }
}
