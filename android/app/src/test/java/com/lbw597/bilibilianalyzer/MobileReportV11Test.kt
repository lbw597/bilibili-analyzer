package com.lbw597.bilibilianalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileReportV11Test {
    private val base = MobileReportDecoder.decode(MobileReportEncoderTestFixture.json.toByteArray())

    @Test
    fun v1WithoutInsightsStillEncodesAndDecodesAsV1() {
        val encoded = MobileReportEncoder.encode(base).toString(Charsets.UTF_8)
        assertTrue(encoded.contains("\"schema_version\":\"1.0\""))
        assertEquals(base, MobileReportDecoder.decode(encoded.toByteArray()))
    }

    @Test
    fun v11InsightsRoundTripAndPreserveExactSyntheticCounts() {
        val hours = MutableList(24) { 0L }.also { it[10] = 1L }
        val insights = VideoInsights(
            frequentFragments = listOf(CountedText("hello", 3)),
            emotes = listOf(CountedText("👩‍💻", 1)),
            danmakuTimeline = DanmakuTimeline(1, emptyList()),
            commentHours = CommentHourDistribution("Asia/Shanghai", hours, 1, 0),
        )
        val input = base.copy(videos = listOf(base.videos.single().copy(insights = insights)))
        val encoded = MobileReportEncoder.encode(input)
        assertTrue(encoded.toString(Charsets.UTF_8).contains("\"schema_version\":\"1.1\""))
        assertEquals(input, MobileReportDecoder.decode(encoded))
    }

    @Test
    fun rejectsNegativeCountsOverflowingTotalsAndOversizedInsightCollections() {
        val hours = MutableList(24) { 0L }.also { it[10] = 1L }
        val insights = VideoInsights(
            frequentFragments = listOf(CountedText("hello", 1)),
            emotes = emptyList(),
            danmakuTimeline = DanmakuTimeline(1, emptyList()),
            commentHours = CommentHourDistribution("Asia/Shanghai", hours, 1, 0),
        )
        val input = base.copy(videos = listOf(base.videos.single().copy(insights = insights)))
        val encoded = MobileReportEncoder.encode(input).toString(Charsets.UTF_8)

        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(encoded.replace("\"count\":1", "\"count\":-1").toByteArray())
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(encoded.replace("\"count\":1", "\"count\":0").toByteArray())
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(encoded.replace("\"known_timestamp_comments\":1", "\"known_timestamp_comments\":2").toByteArray())
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportEncoder.encode(input.copy(videos = listOf(input.videos.single().copy(
                insights = insights.copy(frequentFragments = List(21) { CountedText("term$it", 1) }),
            ))))
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportEncoder.encode(input.copy(videos = listOf(input.videos.single().copy(
                insights = insights.copy(frequentFragments = listOf(CountedText("x".repeat(41), 1))),
            ))))
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportEncoder.encode(input.copy(videos = listOf(input.videos.single().copy(
                insights = insights.copy(danmakuTimeline = DanmakuTimeline(1, List(161) {
                    DanmakuTimeBucket(it.toLong(), 0, 0, 0, 0)
                })),
            ))))
        }
    }

    @Test
    fun twoHundredVideosAtNativeTimelineCapStayUnderEightMiBAndDecode() {
        val hours = MutableList(24) { 0L }.also { it[10] = 1L }
        val cap = com.lbw597.bilibilianalyzer.data.analytics.VideoInsightsAnalyzer.MAX_NATIVE_BUCKETS
        val insights = VideoInsights(
            frequentFragments = listOf(CountedText("term", cap.toLong())),
            emotes = listOf(CountedText("[doge]", cap.toLong())),
            danmakuTimeline = DanmakuTimeline(cap.toLong(), List(cap) { index ->
                DanmakuTimeBucket(index.toLong() * cap, 1, 0, 1, 0)
            }),
            commentHours = CommentHourDistribution("Asia/Shanghai", hours, 1, 0),
        )
        val source = base.videos.single()
        val videos = (0 until 200).map { index ->
            source.copy(
                aid = (1001 + index).toString(),
                metrics = source.metrics.copy(danmaku = cap.toLong()),
                insights = insights,
            )
        }
        val report = base.copy(
            completedVideos = 200,
            plannedVideos = 200,
            summary = ReportSummary(videos = 200, comments = 200, subReplies = 0, danmaku = 200L * cap, views = 2_000),
            videos = videos,
        )

        val encoded = MobileReportEncoder.encode(report)
        assertTrue("encoded report must stay under the 8 MiB limit", encoded.size < MobileReportDecoder.MAX_BYTES)
        assertEquals(report, MobileReportDecoder.decode(encoded))
    }
}
