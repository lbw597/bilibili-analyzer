package com.lbw597.bilibilianalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileReportEncoderTest {
    @Test
    fun encoderProducesDecoderCompatibleReportWithoutChangingMetrics() {
        val input = MobileReportDecoder.decode(
            MobileReportEncoderTestFixture.json.toByteArray(Charsets.UTF_8),
        )
        val output = MobileReportDecoder.decode(MobileReportEncoder.encode(input))
        assertEquals(input, output)
    }

    @Test
    fun preservesPopulatedOptionalMetadataAndVideoLinks() {
        val base = MobileReportDecoder.decode(MobileReportEncoderTestFixture.json.toByteArray(Charsets.UTF_8))
        val video = base.videos.single().copy(
            bvid = "BV1abc",
            bilibiliUrl = "https://www.bilibili.com/video/BV1abc",
            sentiment = base.videos.single().sentiment.copy(
                method = "model",
                modelId = "synthetic-model",
                modelRevision = "revision-1",
                context = "title_and_comment",
            ),
            peaks = listOf(DanmakuPeak(12, 4, listOf("合成样本"), "https://www.bilibili.com/video/BV1abc?t=12")),
        )
        val input = base.copy(
            generatedAtRaw = "2026-12-22 10:00:00",
            sourceTimezone = "Asia/Shanghai",
            videos = listOf(video),
        )

        assertEquals(input, MobileReportDecoder.decode(MobileReportEncoder.encode(input)))
    }

    @Test
    fun preservesExplicitNullsForUnknownCollectionMetadata() {
        val input = MobileReportDecoder.decode(MobileReportEncoderTestFixture.json.toByteArray(Charsets.UTF_8)).let { base ->
            base.copy(
                seriesNumber = null,
                collectorStatus = "unknown",
                completedVideos = null,
                plannedVideos = null,
                videos = listOf(base.videos.single().copy(durationSeconds = null, reportedTotal = null)),
            )
        }

        assertEquals(input, MobileReportDecoder.decode(MobileReportEncoder.encode(input)))
    }

    @Test
    fun encoderStillRejectsInvalidCompletionCounts() {
        val input = MobileReportDecoder.decode(MobileReportEncoderTestFixture.json.toByteArray(Charsets.UTF_8))
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportEncoder.encode(input.copy(completedVideos = null))
        }
    }
}

internal object MobileReportEncoderTestFixture {
    val json = """
        {
          "schema_version":"1.0","kind":"bilibili-analyzer.mobile-report",
          "report_id":"encoder-test-1","exported_at":"2026-12-22T10:00:00+08:00",
          "source":{"run_id":"run-encoder-test","series":{"number":1,"name":"合成期"},
            "generated_at_raw":null,"timezone":null,"collector_status":"complete",
            "completed_videos":1,"planned_videos":1},
          "summary":{"videos":1,"comments":1,"sub_replies":0,"danmaku":0,"views":10},
          "videos":[{"aid":"1001","bvid":null,"title":"合成","owner_name":"UP",
            "bilibili_url":null,"duration_seconds":30,
            "collection":{"strategy":"time","completeness":"partial","reported_total":5},
            "metrics":{"views":10,"comments":1,"sub_replies":0,"danmaku":0,"danmaku_density_per_minute":0},
            "sentiment":{"method":"dictionary","model_id":null,"model_revision":null,"context":"comment_only",
              "counts":{"positive":1,"neutral":0,"negative":0},"classified_comments":1,
              "abstained_comments":0,"unprocessed_comments":0,"total_comments":1,"coverage_ratio":1},
            "top_comments":[{"text":"合成评论","likes":1,"replies":0}],"peaks":[]}
          ]
        }
    """.trimIndent()
}
