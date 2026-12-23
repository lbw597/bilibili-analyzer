package com.lbw597.bilibilianalyzer

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Encodes v1 unless native insights require the additive v1.1 report contract. */
object MobileReportEncoder {
    private val json = Json { prettyPrint = false; explicitNulls = true }

    fun encode(report: MobileReport): ByteArray {
        val hasInsights = report.videos.any { it.insights != null }
        val root = buildJsonObject {
            put("schema_version", if (hasInsights) "1.1" else "1.0")
            put("kind", "bilibili-analyzer.mobile-report")
            put("report_id", report.reportId)
            put("exported_at", report.exportedAt)
            put("source", buildJsonObject {
                put("run_id", report.sourceRunId)
                put("series", buildJsonObject { put("number", report.seriesNumber); put("name", report.seriesName) })
                put("generated_at_raw", report.generatedAtRaw)
                put("timezone", report.sourceTimezone)
                put("collector_status", report.collectorStatus)
                put("completed_videos", report.completedVideos)
                put("planned_videos", report.plannedVideos)
            })
            put("summary", buildJsonObject {
                put("videos", report.summary.videos); put("comments", report.summary.comments)
                put("sub_replies", report.summary.subReplies); put("danmaku", report.summary.danmaku)
                put("views", report.summary.views)
            })
            put("videos", buildJsonArray { report.videos.forEach { add(encodeVideo(it, hasInsights)) } })
        }
        val bytes = json.encodeToString(JsonElement.serializer(), root).toByteArray(Charsets.UTF_8)
        require(bytes.size <= MobileReportDecoder.MAX_BYTES) { "Report exceeds 8 MiB" }
        MobileReportDecoder.decode(bytes)
        return bytes
    }

    private fun encodeVideo(video: MobileVideo, includeInsights: Boolean) = buildJsonObject {
        put("aid", video.aid); put("bvid", video.bvid); put("title", video.title); put("owner_name", video.ownerName)
        put("bilibili_url", video.bilibiliUrl); put("duration_seconds", video.durationSeconds)
        put("collection", buildJsonObject {
            put("strategy", video.collectionStrategy); put("completeness", video.collectionCompleteness)
            put("reported_total", video.reportedTotal)
        })
        put("metrics", buildJsonObject {
            put("views", video.metrics.views); put("comments", video.metrics.comments)
            put("sub_replies", video.metrics.subReplies); put("danmaku", video.metrics.danmaku)
            put("danmaku_density_per_minute", video.metrics.danmakuDensityPerMinute)
        })
        put("sentiment", buildJsonObject {
            put("method", video.sentiment.method); put("model_id", video.sentiment.modelId)
            put("model_revision", video.sentiment.modelRevision); put("context", video.sentiment.context)
            put("counts", buildJsonObject {
                put("positive", video.sentiment.positive); put("neutral", video.sentiment.neutral); put("negative", video.sentiment.negative)
            })
            put("classified_comments", video.sentiment.classified); put("abstained_comments", video.sentiment.abstained)
            put("unprocessed_comments", video.sentiment.unprocessed); put("total_comments", video.sentiment.total)
            put("coverage_ratio", video.sentiment.coverage)
        })
        put("top_comments", buildJsonArray { video.topComments.take(3).forEach { quote -> add(buildJsonObject {
            put("text", quote.text.take(140)); put("likes", quote.likes); put("replies", quote.replies)
        }) } })
        put("peaks", buildJsonArray { video.peaks.take(5).forEach { peak -> add(buildJsonObject {
            put("second", peak.second); put("density_per_6_seconds", peak.densityPerSixSeconds)
            put("samples", buildJsonArray { peak.samples.take(4).forEach { add(kotlinx.serialization.json.JsonPrimitive(it.take(24))) } })
            put("bilibili_url", peak.bilibiliUrl)
        }) } })
        if (includeInsights) put("insights", video.insights?.let(::encodeInsights) ?: kotlinx.serialization.json.JsonNull)
    }

    private fun encodeInsights(insights: VideoInsights) = buildJsonObject {
        put("frequent_fragments", encodeCounts(insights.frequentFragments))
        put("emotes", encodeCounts(insights.emotes))
        put("danmaku_timeline", buildJsonObject {
            put("bucket_width_seconds", insights.danmakuTimeline.bucketWidthSeconds)
            put("buckets", buildJsonArray { insights.danmakuTimeline.buckets.forEach { bucket -> add(buildJsonObject {
                put("start_second", bucket.startSecond); put("count", bucket.count)
                put("positive", bucket.positive); put("neutral", bucket.neutral); put("negative", bucket.negative)
            }) } })
        })
        put("comment_hours", buildJsonObject {
            put("timezone", insights.commentHours.timezone)
            put("hours", buildJsonArray { insights.commentHours.hours.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("known_timestamp_comments", insights.commentHours.knownTimestampComments)
            put("missing_timestamp_comments", insights.commentHours.missingTimestampComments)
        })
    }

    private fun encodeCounts(rows: List<CountedText>) = buildJsonArray {
        rows.forEach { row -> add(buildJsonObject { put("text", row.text); put("count", row.count) }) }
    }
}
