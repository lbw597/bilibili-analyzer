package com.lbw597.bilibilianalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileReportDecoderTest {
    @Test
    fun decodesValidSyntheticReport() {
        val report = MobileReportDecoder.decode(validReport.toByteArray())
        assertEquals("synthetic-report-101-v1", report.reportId)
        assertEquals(1, report.videos.size)
        assertEquals("1001", report.videos.single().aid)
        assertEquals(4L, report.summary.comments)
        assertEquals("合成示例视频", report.videos.single().title)
        assertEquals(1L, report.videos.single().sentiment.positive)
    }

    @Test
    fun rejectsUnknownVersionAndUnknownFields() {
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(validReport.replace("1.0", "2.0").toByteArray())
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(validReport.replace("\"kind\"", "\"surprise\":true,\"kind\"").toByteArray())
        }
    }

    @Test
    fun rejectsDuplicateKeysTrailingJsonAndNonStandardNumbers() {
        assertThrows(MobileReportFormatException::class.java) {
            StrictJsonParser("{\"a\":1,\"a\":2}").parse()
        }
        assertThrows(MobileReportFormatException::class.java) {
            StrictJsonParser("null false").parse()
        }
        assertThrows(MobileReportFormatException::class.java) {
            StrictJsonParser("{\"x\":NaN}").parse()
        }
        assertThrows(MobileReportFormatException::class.java) {
            StrictJsonParser("0 1").parse()
        }
        assertThrows(MobileReportFormatException::class.java) {
            StrictJsonParser("[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[[0]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]]").parse()
        }
    }

    @Test
    fun rejectsSummaryAndSentimentMismatch() {
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(validReport.replace("\"comments\":4", "\"comments\":5").toByteArray())
        }
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(validReport.replace("\"unprocessed_comments\":0", "\"unprocessed_comments\":1").toByteArray())
        }
    }

    @Test
    fun unavailableSentimentRequiresUnknownContextAndNoClassifications() {
        val unavailable = validReport
            .replace("\"method\":\"dictionary\"", "\"method\":\"unavailable\"")
            .replace("\"context\":\"comment_only\"", "\"context\":\"unknown\"")
            .replace("\"positive\":1", "\"positive\":0")
            .replace("\"neutral\":2", "\"neutral\":0")
            .replace("\"negative\":1", "\"negative\":0")
            .replace("\"classified_comments\":4", "\"classified_comments\":0")
            .replace("\"unprocessed_comments\":0", "\"unprocessed_comments\":4")
            .replace("\"coverage_ratio\":1", "\"coverage_ratio\":0")
        assertEquals("unavailable", MobileReportDecoder.decode(unavailable.toByteArray()).videos.single().sentiment.method)

        val inconsistent = unavailable
            .replace("\"positive\":0", "\"positive\":1")
            .replace("\"classified_comments\":0", "\"classified_comments\":1")
            .replace("\"unprocessed_comments\":4", "\"unprocessed_comments\":3")
            .replace("\"coverage_ratio\":0", "\"coverage_ratio\":0.25")
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(inconsistent.toByteArray())
        }
    }

    @Test
    fun enforcesByteLimitBeforeParsing() {
        assertThrows(MobileReportFormatException::class.java) {
            MobileReportDecoder.decode(ByteArray(MobileReportDecoder.MAX_BYTES + 1))
        }
    }

    @Test
    fun enforcesGlobalParserNodeBudget() {
        val row = List(1999) { "0" }.joinToString(",")
        val payload = "[" + List(126) { "[$row]" }.joinToString(",") + "]"
        assertThrows(MobileReportFormatException::class.java) { StrictJsonParser(payload).parse() }
    }

    private val validReport = """
        {
          "schema_version":"1.0",
          "kind":"bilibili-analyzer.mobile-report",
          "report_id":"synthetic-report-101-v1",
          "exported_at":"2026-12-21T10:00:00+08:00",
          "source":{
            "run_id":"synthetic-run-101",
            "series":{"number":101,"name":"合成期"},
            "generated_at_raw":"2026-12-21 10:00",
            "timezone":null,
            "collector_status":"complete",
            "completed_videos":1,
            "planned_videos":1
          },
          "summary":{"videos":1,"comments":4,"sub_replies":2,"danmaku":12,"views":1234},
          "videos":[{
            "aid":"1001","bvid":null,"title":"合成示例视频","owner_name":"合成作者",
            "bilibili_url":null,"duration_seconds":120,
            "collection":{"strategy":"time","completeness":"partial","reported_total":100},
            "metrics":{"views":1234,"comments":4,"sub_replies":2,"danmaku":12,"danmaku_density_per_minute":6},
            "sentiment":{
              "method":"dictionary","model_id":null,"model_revision":null,"context":"comment_only",
              "counts":{"positive":1,"neutral":2,"negative":1},
              "classified_comments":4,"abstained_comments":0,"unprocessed_comments":0,
              "total_comments":4,"coverage_ratio":1
            },
            "top_comments":[{"text":"合成评论","likes":3,"replies":2}],
            "peaks":[{"second":30,"density_per_6_seconds":6,"samples":["合成弹幕"],"bilibili_url":null}]
          }]
        }
    """.trimIndent()
}
