package com.lbw597.bilibilianalyzer

import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.OffsetDateTime

class MobileReportFormatException(message: String) : IllegalArgumentException(message)

object MobileReportDecoder {
    const val MAX_BYTES = 8 * 1024 * 1024
    const val MAX_VIDEOS = 2000
    const val MAX_INSIGHT_TIMELINE_BUCKETS = 160
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
    private val reportIdPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$")
    private val runIdPattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$")
    private val aidPattern = Regex("^[1-9][0-9]{0,23}$")
    private val bvidPattern = Regex("^BV[A-Za-z0-9]{1,32}$")
    private val bilibiliUrlPattern = Regex(
        """^https://www\.bilibili\.com/video/BV[A-Za-z0-9]+(?:\?t=[0-9]+|\?p=[1-9][0-9]*&t=[0-9]+)?$""",
    )

    fun decode(bytes: ByteArray): MobileReport {
        if (bytes.size > MAX_BYTES) fail("File exceeds 8 MiB")
        val text = try {
            StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: Exception) {
            throw MobileReportFormatException("Invalid UTF-8: " + error.message)
        }
        val root = StrictJsonParser(text).parse().asObject("root", ROOT_KEYS)
        val version = root.requiredString("schema_version")
        if (version !in setOf("1.0", "1.1")) fail("Unsupported report version")
        if (root.requiredString("kind") != "bilibili-analyzer.mobile-report") fail("Not a complete report")
        val reportId = root.requiredString("report_id").also {
            if (!reportIdPattern.matches(it)) fail("Invalid report_id")
        }
        val exportedAt = root.requiredString("exported_at").also {
            try {
                OffsetDateTime.parse(it)
            } catch (_: Exception) {
                fail("exported_at must be RFC 3339 with an offset")
            }
        }
        val source = root.requiredObject("source", SOURCE_KEYS)
        val runId = source.requiredString("run_id", maxCodePoints = 96).also {
            if (!runIdPattern.matches(it)) fail("Invalid source.run_id")
        }
        val generatedAtRaw = source.nullableString("generated_at_raw", maxCodePoints = 80)
        val sourceTimezone = source.nullableString("timezone", maxCodePoints = 128)?.also {
            if (it.isEmpty()) fail("source.timezone cannot be empty")
        }
        val series = source.requiredObject("series", SERIES_KEYS)
        val seriesNumber = series.nullableInteger("number", minimum = 1)
        val seriesName = series.requiredString("name", maxCodePoints = 256)
        val status = source.requiredString("collector_status")
        if (status !in setOf("complete", "partial", "unknown")) fail("Invalid collector_status")
        val completed = source.nullableInteger("completed_videos")
        val planned = source.nullableInteger("planned_videos")
        if (completed != null && planned != null && completed > planned) fail("Completed count exceeds plan")
        if (status == "complete" && (completed == null || planned == null || completed != planned)) {
            fail("Complete status requires matching completed and planned counts")
        }
        val summary = parseSummary(root.requiredObject("summary", SUMMARY_KEYS))
        val rawVideos = root.requiredArray("videos")
        if (rawVideos.size > MAX_VIDEOS) fail("More than 2000 videos")
        val videos = rawVideos.mapIndexed { index, raw -> parseVideo(raw, index, version) }
        validateTotals(summary, videos)
        return MobileReport(
            reportId = reportId,
            exportedAt = exportedAt,
            sourceRunId = runId,
            generatedAtRaw = generatedAtRaw,
            sourceTimezone = sourceTimezone,
            seriesNumber = seriesNumber,
            seriesName = seriesName,
            collectorStatus = status,
            completedVideos = completed,
            plannedVideos = planned,
            summary = summary,
            videos = videos,
        )
    }

    private fun parseSummary(obj: Map<String, Any?>): ReportSummary = ReportSummary(
        videos = obj.requiredInteger("videos"),
        comments = obj.requiredInteger("comments"),
        subReplies = obj.requiredInteger("sub_replies"),
        danmaku = obj.requiredInteger("danmaku"),
        views = obj.requiredInteger("views"),
    )

    private fun parseVideo(raw: Any?, index: Int, version: String): MobileVideo {
        val path = "videos[$index]"
        val video = raw.asObject(path, if (version == "1.1") VIDEO_KEYS_V11 else VIDEO_KEYS)
        val aid = video.requiredString("aid").also {
            if (!aidPattern.matches(it)) fail("Invalid aid at $path")
        }
        val bvid = video.nullableString("bvid")?.also {
            if (!bvidPattern.matches(it)) fail("Invalid bvid at $path")
        }
        val url = video.nullableUrl("bilibili_url", path)
        val duration = video.nullableNumber("duration_seconds")
        val collection = video.requiredObject("collection", COLLECTION_KEYS)
        val strategy = collection.requiredString("strategy")
        val completeness = collection.requiredString("completeness")
        if (strategy !in setOf("full", "maximized", "time", "unknown")) fail("Invalid collection strategy")
        if (completeness !in setOf("complete", "partial", "unknown")) fail("Invalid collection completeness")
        val metricsObj = video.requiredObject("metrics", METRICS_KEYS)
        val metrics = VideoMetrics(
            views = metricsObj.requiredInteger("views"),
            comments = metricsObj.requiredInteger("comments"),
            subReplies = metricsObj.requiredInteger("sub_replies"),
            danmaku = metricsObj.requiredInteger("danmaku"),
            danmakuDensityPerMinute = metricsObj.requiredNumber("danmaku_density_per_minute"),
        )
        val sentiment = parseSentiment(video.requiredObject("sentiment", SENTIMENT_KEYS), metrics.comments, path)
        val quotes = video.requiredArray("top_comments")
        if (quotes.size > 3) fail("Too many top comments at $path")
        val topComments = quotes.mapIndexed { quoteIndex, rawQuote ->
            val quote = rawQuote.asObject("$path.top_comments[$quoteIndex]", QUOTE_KEYS)
            CommentQuote(quote.requiredString("text", maxCodePoints = 140),
                quote.requiredInteger("likes"), quote.requiredInteger("replies"))
        }
        val rawPeaks = video.requiredArray("peaks")
        if (rawPeaks.size > 5) fail("Too many peaks at $path")
        val peaks = rawPeaks.mapIndexed { peakIndex, rawPeak ->
            val peak = rawPeak.asObject("$path.peaks[$peakIndex]", PEAK_KEYS)
            val samplesRaw = peak.requiredArray("samples")
            if (samplesRaw.size > 4) fail("Too many danmaku samples")
            DanmakuPeak(
                second = peak.requiredInteger("second"),
                densityPerSixSeconds = peak.requiredInteger("density_per_6_seconds"),
                samples = samplesRaw.mapIndexed { sampleIndex, sample ->
                    sample.asString("sample[$sampleIndex]", 24)
                },
                bilibiliUrl = peak.nullableUrl("bilibili_url", path),
            )
        }
        val insights = if (version == "1.1") parseInsights(video["insights"], metrics.danmaku, metrics.comments, path) else null
        return MobileVideo(
            aid = aid,
            bvid = bvid,
            title = video.requiredString("title", maxCodePoints = 512),
            ownerName = video.requiredString("owner_name", maxCodePoints = 128),
            bilibiliUrl = url,
            durationSeconds = duration,
            collectionStrategy = strategy,
            collectionCompleteness = completeness,
            reportedTotal = collection.nullableInteger("reported_total"),
            metrics = metrics,
            sentiment = sentiment,
            topComments = topComments,
            peaks = peaks,
            insights = insights,
        )
    }

    private fun parseInsights(raw: Any?, danmaku: Long, comments: Long, path: String): VideoInsights? {
        if (raw == null) return null
        val obj = raw.asObject("$path.insights", INSIGHTS_KEYS)
        fun parseCounts(key: String): List<CountedText> {
            val array = obj.requiredArray(key)
            if (array.size > 20) fail("Too many $key at $path")
            val result = array.mapIndexed { index, value ->
                val item = value.asObject("$path.insights.$key[$index]", COUNTED_TEXT_KEYS)
                CountedText(item.requiredString("text", maxCodePoints = 40), item.requiredInteger("count", minimum = 1))
            }
            if (result.any { it.text.isEmpty() }) fail("Empty item in $key at $path")
            if (result.map { it.text }.toSet().size != result.size) fail("Duplicate item in $key at $path")
            return result
        }
        val timelineObj = obj.requiredObject("danmaku_timeline", TIMELINE_KEYS)
        val width = timelineObj.requiredInteger("bucket_width_seconds", minimum = 1)
        val rawBuckets = timelineObj.requiredArray("buckets")
        if (rawBuckets.size > MAX_INSIGHT_TIMELINE_BUCKETS) fail("Too many danmaku timeline buckets at $path")
        val buckets = rawBuckets.mapIndexed { index, value ->
            val item = value.asObject("$path.insights.danmaku_timeline.buckets[$index]", TIMELINE_BUCKET_KEYS)
            DanmakuTimeBucket(
                startSecond = item.requiredInteger("start_second"),
                count = item.requiredInteger("count"),
                positive = item.requiredInteger("positive"),
                neutral = item.requiredInteger("neutral"),
                negative = item.requiredInteger("negative"),
            )
        }
        var timelineTotal = 0L
        for ((index, bucket) in buckets.withIndex()) {
            val expectedStart = try { Math.multiplyExact(index.toLong(), width) } catch (_: ArithmeticException) { fail("Timeline start overflows at $path") }
            if (bucket.startSecond != expectedStart) fail("Timeline starts must be contiguous range starts at $path")
            val classTotal = safeSum(
                listOf(bucket.positive, bucket.neutral, bucket.negative),
                "$path timeline class counts",
            )
            if (classTotal != bucket.count) fail("Timeline class counts differ from bucket count at $path")
            timelineTotal = safeSum(timelineTotal, bucket.count, "$path timeline total")
        }
        if (timelineTotal != danmaku) fail("Timeline count differs from danmaku metric at $path")
        if (danmaku == 0L && buckets.isNotEmpty()) fail("Empty danmaku requires an empty timeline at $path")
        if (danmaku > 0L && (buckets.isEmpty() || buckets.last().count == 0L)) fail("Timeline must end in a populated bucket at $path")

        val hoursObj = obj.requiredObject("comment_hours", COMMENT_HOURS_KEYS)
        if (hoursObj.requiredString("timezone") != "Asia/Shanghai") fail("Comment hour timezone must be Asia/Shanghai at $path")
        val rawHours = hoursObj.requiredArray("hours")
        if (rawHours.size != 24) fail("Comment hour distribution must contain 24 buckets at $path")
        val hours = rawHours.mapIndexed { index, rawHour -> (rawHour as? BigDecimal ?: fail("Hour $index must be integer")).let {
            val exact = try { it.longValueExact() } catch (_: ArithmeticException) { fail("Hour $index must be integer") }
            if (exact < 0 || exact > MAX_SAFE_INTEGER) fail("Hour $index is out of range")
            exact
        } }
        val known = hoursObj.requiredInteger("known_timestamp_comments")
        val missing = hoursObj.requiredInteger("missing_timestamp_comments")
        if (safeSum(hours, "$path comment hours") != known) fail("Comment hour bins differ from known timestamps at $path")
        if (safeSum(known, missing, "$path comment timestamp counts") != comments) fail("Comment timestamp counts differ from comments metric at $path")
        return VideoInsights(parseCounts("frequent_fragments"), parseCounts("emotes"), DanmakuTimeline(width, buckets), CommentHourDistribution("Asia/Shanghai", hours, known, missing))
    }

    private fun safeSum(left: Long, right: Long, field: String): Long {
        if (left > MAX_SAFE_INTEGER - right) fail("$field exceeds safe integer range")
        return left + right
    }

    private fun safeSum(values: List<Long>, field: String): Long {
        var total = 0L
        for (value in values) total = safeSum(total, value, field)
        return total
    }

    private fun parseSentiment(obj: Map<String, Any?>, comments: Long, path: String): SentimentSummary {
        val method = obj.requiredString("method")
        if (method !in setOf("dictionary", "model", "unavailable")) fail("Invalid sentiment method")
        val context = obj.requiredString("context")
        if (context !in setOf("comment_only", "title_and_comment", "thread_and_comment", "unknown")) {
            fail("Invalid sentiment context")
        }
        val counts = obj.requiredObject("counts", COUNTS_KEYS)
        val sentiment = SentimentSummary(
            method = method,
            modelId = obj.nullableString("model_id", maxCodePoints = 256),
            modelRevision = obj.nullableString("model_revision", maxCodePoints = 160),
            context = context,
            positive = counts.requiredInteger("positive"),
            neutral = counts.requiredInteger("neutral"),
            negative = counts.requiredInteger("negative"),
            classified = obj.requiredInteger("classified_comments"),
            abstained = obj.requiredInteger("abstained_comments"),
            unprocessed = obj.requiredInteger("unprocessed_comments"),
            total = obj.requiredInteger("total_comments"),
            coverage = obj.requiredNumber("coverage_ratio", maximum = 1.0),
        )
        if (sentiment.total != comments) fail("Sentiment denominator differs from comments at $path")
        if (sentiment.positive + sentiment.neutral + sentiment.negative != sentiment.classified) fail("Sentiment class totals do not match")
        if (sentiment.classified + sentiment.abstained + sentiment.unprocessed != sentiment.total) fail("Sentiment resolved totals do not match")
        val expected = if (sentiment.total == 0L) 0.0 else sentiment.classified.toDouble() / sentiment.total
        if (kotlin.math.abs(sentiment.coverage - expected) > 1e-12) fail("Coverage ratio does not match")
        if (method == "dictionary" && sentiment.abstained != 0L) fail("Dictionary method cannot abstain")
        if (method == "unavailable" &&
            (sentiment.positive != 0L || sentiment.neutral != 0L || sentiment.negative != 0L ||
                sentiment.classified != 0L || sentiment.abstained != 0L ||
                sentiment.unprocessed != sentiment.total || sentiment.coverage != 0.0 ||
                sentiment.context != "unknown")
        ) fail("Unavailable sentiment must leave every comment unprocessed with unknown context")
        return sentiment
    }

    private fun validateTotals(summary: ReportSummary, videos: List<MobileVideo>) {
        if (summary.videos != videos.size.toLong()) fail("summary.videos differs from videos length")
        if (videos.map { it.aid }.toSet().size != videos.size) fail("Duplicate aid")
        fun sum(field: (MobileVideo) -> Long): BigDecimal = videos
            .fold(BigDecimal.ZERO) { acc, video -> acc + BigDecimal.valueOf(field(video)) }
        if (sum { it.metrics.comments } != BigDecimal.valueOf(summary.comments) ||
            sum { it.metrics.subReplies } != BigDecimal.valueOf(summary.subReplies) ||
            sum { it.metrics.danmaku } != BigDecimal.valueOf(summary.danmaku) ||
            sum { it.metrics.views } != BigDecimal.valueOf(summary.views)
        ) fail("Summary totals differ from video metrics")
    }

    private fun Map<String, Any?>.requiredString(key: String, maxCodePoints: Int? = null): String =
        get(key).asString(key, maxCodePoints)

    private fun Map<String, Any?>.nullableString(key: String, maxCodePoints: Int? = null): String? =
        if (get(key) == null) null else get(key).asString(key, maxCodePoints)

    private fun Any?.asString(path: String, maxCodePoints: Int? = null): String {
        val value = this as? String ?: fail("$path must be a string")
        if (maxCodePoints != null && value.codePointCount(0, value.length) > maxCodePoints) fail("$path too long")
        return value
    }

    private fun Map<String, Any?>.requiredObject(key: String, allowed: Set<String>): Map<String, Any?> =
        get(key).asObject(key, allowed)

    private fun Any?.asObject(path: String, allowed: Set<String>): Map<String, Any?> {
        val value = this as? Map<*, *> ?: fail("$path must be an object")
        val objectValue = value.entries.associate { (key, item) ->
            if (key !is String) fail("$path has a non-string key")
            key to item
        }
        val missing = allowed - objectValue.keys
        val extra = objectValue.keys - allowed
        if (missing.isNotEmpty()) fail(path + " missing fields: " + missing.sorted().joinToString())
        if (extra.isNotEmpty()) fail(path + " has unknown fields: " + extra.sorted().joinToString())
        return objectValue
    }

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.requiredArray(key: String): List<Any?> =
        get(key) as? List<Any?> ?: fail("$key must be an array")

    private fun Map<String, Any?>.requiredInteger(key: String, minimum: Long = 0): Long = get(key).asInteger(key, minimum)
    private fun Map<String, Any?>.nullableInteger(key: String, minimum: Long = 0): Long? =
        if (get(key) == null) null else get(key).asInteger(key, minimum)

    private fun Any?.asInteger(path: String, minimum: Long): Long {
        val number = this as? BigDecimal ?: fail("$path must be an integer")
        val result = try { number.longValueExact() } catch (_: ArithmeticException) { fail("$path is outside integer range") }
        if (result < minimum || result > MAX_SAFE_INTEGER) fail("$path is outside supported range")
        return result
    }

    private fun Map<String, Any?>.requiredNumber(key: String, maximum: Double = Double.MAX_VALUE): Double =
        get(key).asNumber(key, maximum)
    private fun Map<String, Any?>.nullableNumber(key: String): Double? =
        if (get(key) == null) null else get(key).asNumber(key)

    private fun Any?.asNumber(path: String, maximum: Double = Double.MAX_VALUE): Double {
        val number = this as? BigDecimal ?: fail("$path must be a number")
        val result = number.toDouble()
        if (!result.isFinite() || result < 0 || result > maximum) fail("$path is outside supported range")
        return result
    }

    private fun Map<String, Any?>.nullableUrl(key: String, path: String): String? = nullableString(key, 256)?.also {
        if (!bilibiliUrlPattern.matches(it)) fail("$path.$key is not an allowed Bilibili HTTPS URL")
    }

    private fun fail(message: String): Nothing = throw MobileReportFormatException(message)
    private val ROOT_KEYS = setOf("schema_version", "kind", "report_id", "exported_at", "source", "summary", "videos")
    private val SOURCE_KEYS = setOf("run_id", "series", "generated_at_raw", "timezone", "collector_status", "completed_videos", "planned_videos")
    private val SERIES_KEYS = setOf("number", "name")
    private val SUMMARY_KEYS = setOf("videos", "comments", "sub_replies", "danmaku", "views")
    private val VIDEO_KEYS = setOf("aid", "bvid", "title", "owner_name", "bilibili_url", "duration_seconds", "collection", "metrics", "sentiment", "top_comments", "peaks")
    private val VIDEO_KEYS_V11 = VIDEO_KEYS + "insights"
    private val INSIGHTS_KEYS = setOf("frequent_fragments", "emotes", "danmaku_timeline", "comment_hours")
    private val COUNTED_TEXT_KEYS = setOf("text", "count")
    private val TIMELINE_KEYS = setOf("bucket_width_seconds", "buckets")
    private val TIMELINE_BUCKET_KEYS = setOf("start_second", "count", "positive", "neutral", "negative")
    private val COMMENT_HOURS_KEYS = setOf("timezone", "hours", "known_timestamp_comments", "missing_timestamp_comments")
    private val COLLECTION_KEYS = setOf("strategy", "completeness", "reported_total")
    private val METRICS_KEYS = setOf("views", "comments", "sub_replies", "danmaku", "danmaku_density_per_minute")
    private val SENTIMENT_KEYS = setOf("method", "model_id", "model_revision", "context", "counts", "classified_comments", "abstained_comments", "unprocessed_comments", "total_comments", "coverage_ratio")
    private val COUNTS_KEYS = setOf("positive", "neutral", "negative")
    private val QUOTE_KEYS = setOf("text", "likes", "replies")
    private val PEAK_KEYS = setOf("second", "density_per_6_seconds", "samples", "bilibili_url")
}
