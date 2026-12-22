package com.lbw597.bilibilianalyzer

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** Encodes the immutable mobile-report-v1 wire contract used by Python and the Android importer. */
object MobileReportEncoder {
    private val json = Json { prettyPrint = false; explicitNulls = true }

    fun encode(report: MobileReport): ByteArray {
        val root = buildJsonObject {
            put("schema_version", "1.0")
            put("kind", "bilibili-analyzer.mobile-report")
            put("report_id", report.reportId)
            put("exported_at", report.exportedAt)
            put("source", buildJsonObject {
                put("run_id", report.sourceRunId)
                put("series", buildJsonObject {
                    report.seriesNumber?.let { put("number", it) } ?: put("number", kotlinx.serialization.json.JsonNull)
                    put("name", report.seriesName)
                })
                report.generatedAtRaw?.let { put("generated_at_raw", it) } ?: put("generated_at_raw", kotlinx.serialization.json.JsonNull)
                report.sourceTimezone?.let { put("timezone", it) } ?: put("timezone", kotlinx.serialization.json.JsonNull)
                put("collector_status", report.collectorStatus)
                report.completedVideos?.let { put("completed_videos", it) } ?: put("completed_videos", kotlinx.serialization.json.JsonNull)
                report.plannedVideos?.let { put("planned_videos", it) } ?: put("planned_videos", kotlinx.serialization.json.JsonNull)
            })
            put("summary", buildJsonObject {
                put("videos", report.summary.videos)
                put("comments", report.summary.comments)
                put("sub_replies", report.summary.subReplies)
                put("danmaku", report.summary.danmaku)
                put("views", report.summary.views)
            })
            put("videos", buildJsonArray { report.videos.forEach { add(encodeVideo(it)) } })
        }
        val encoded = json.encodeToString(JsonElement.serializer(), root)
        val bytes = encoded.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MobileReportDecoder.MAX_BYTES) { "Report exceeds 8 MiB" }
        // Keep model and wire contract aligned and reject programmer-created invalid reports.
        MobileReportDecoder.decode(bytes)
        return bytes
    }

    private fun encodeVideo(video: MobileVideo) = buildJsonObject {
        put("aid", video.aid)
        video.bvid?.let { put("bvid", it) } ?: put("bvid", kotlinx.serialization.json.JsonNull)
        put("title", video.title)
        put("owner_name", video.ownerName)
        video.bilibiliUrl?.let { put("bilibili_url", it) } ?: put("bilibili_url", kotlinx.serialization.json.JsonNull)
        video.durationSeconds?.let { put("duration_seconds", it) } ?: put("duration_seconds", kotlinx.serialization.json.JsonNull)
        put("collection", buildJsonObject {
            put("strategy", video.collectionStrategy)
            put("completeness", video.collectionCompleteness)
            video.reportedTotal?.let { put("reported_total", it) } ?: put("reported_total", kotlinx.serialization.json.JsonNull)
        })
        put("metrics", buildJsonObject {
            put("views", video.metrics.views)
            put("comments", video.metrics.comments)
            put("sub_replies", video.metrics.subReplies)
            put("danmaku", video.metrics.danmaku)
            put("danmaku_density_per_minute", video.metrics.danmakuDensityPerMinute)
        })
        put("sentiment", buildJsonObject {
            put("method", video.sentiment.method)
            video.sentiment.modelId?.let { put("model_id", it) } ?: put("model_id", kotlinx.serialization.json.JsonNull)
            video.sentiment.modelRevision?.let { put("model_revision", it) } ?: put("model_revision", kotlinx.serialization.json.JsonNull)
            put("context", video.sentiment.context)
            put("counts", buildJsonObject {
                put("positive", video.sentiment.positive)
                put("neutral", video.sentiment.neutral)
                put("negative", video.sentiment.negative)
            })
            put("classified_comments", video.sentiment.classified)
            put("abstained_comments", video.sentiment.abstained)
            put("unprocessed_comments", video.sentiment.unprocessed)
            put("total_comments", video.sentiment.total)
            put("coverage_ratio", video.sentiment.coverage)
        })
        put("top_comments", buildJsonArray {
            video.topComments.take(3).forEach { quote ->
                add(buildJsonObject {
                    put("text", quote.text.take(140))
                    put("likes", quote.likes)
                    put("replies", quote.replies)
                })
            }
        })
        put("peaks", buildJsonArray {
            video.peaks.take(5).forEach { peak ->
                add(buildJsonObject {
                    put("second", peak.second)
                    put("density_per_6_seconds", peak.densityPerSixSeconds)
                    put("samples", buildJsonArray { peak.samples.take(4).forEach { add(kotlinx.serialization.json.JsonPrimitive(it.take(24))) } })
                    peak.bilibiliUrl?.let { put("bilibili_url", it) } ?: put("bilibili_url", kotlinx.serialization.json.JsonNull)
                })
            }
        })
    }
}
