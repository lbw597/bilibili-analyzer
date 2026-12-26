package com.lbw597.bilibilianalyzer.data.jobs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LiveData
import androidx.work.Constraints
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.lbw597.bilibilianalyzer.MobileReport
import com.lbw597.bilibilianalyzer.MobileReportEncoder
import com.lbw597.bilibilianalyzer.MobileReportDecoder
import com.lbw597.bilibilianalyzer.ReportSummary
import com.lbw597.bilibilianalyzer.data.analytics.AnalysisComment
import com.lbw597.bilibilianalyzer.data.analytics.AnalysisDanmaku
import com.lbw597.bilibilianalyzer.data.analytics.CollectedVideoAnalysis
import com.lbw597.bilibilianalyzer.data.analytics.NativeReportFactory
import com.lbw597.bilibilianalyzer.data.analytics.VideoAnalyzer
import com.lbw597.bilibilianalyzer.data.collector.AdaptiveRateLimiter
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionIncompleteException
import com.lbw597.bilibilianalyzer.data.collector.CollectionIncompleteReason
import com.lbw597.bilibilianalyzer.data.collector.CollectorRequestFailure
import com.lbw597.bilibilianalyzer.data.collector.CommentPager
import com.lbw597.bilibilianalyzer.data.collector.CommentPageCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.EmptyCommentPageCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.FileCommentPageCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.DanmakuSegmentCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.EmptyDanmakuSegmentCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.FileDanmakuSegmentCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.danmakuSegmentCount
import com.lbw597.bilibilianalyzer.data.remote.BilibiliApi
import com.lbw597.bilibilianalyzer.data.remote.BilibiliApiException
import com.lbw597.bilibilianalyzer.data.remote.BilibiliCommentPageSource
import com.lbw597.bilibilianalyzer.data.remote.BilibiliDanmakuSource
import com.lbw597.bilibilianalyzer.data.remote.BilibiliFailureKind
import com.lbw597.bilibilianalyzer.data.remote.BilibiliVideoDetails
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import com.lbw597.bilibilianalyzer.data.security.SessionCredentialStore
import com.lbw597.bilibilianalyzer.data.store.MobileReportStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class NativeCommentStrategy(val code: String) {
    TIME("time"), MAXIMIZED("maximized"), FULL("full");

    companion object {
        fun fromCode(code: String) = entries.firstOrNull { it.code == code }
            ?: throw InvalidCollectionRequestException("Unknown comment strategy")
    }
}

enum class NativeCollectionFailure {
    AUTHENTICATION, RATE_LIMITED, NETWORK, CANCELLED, NOT_FOUND, COLLECTION_INCOMPLETE, INVALID_REQUEST, STORAGE, UNKNOWN,
}

class InvalidCollectionRequestException(message: String = "Collection work input is invalid") : IllegalArgumentException(message)

data class NativeCollectionRequest(
    val seriesNumber: Long?,
    val maxVideos: Int,
    val strategy: NativeCommentStrategy,
    val directAid: Long? = null,
    val maxCommentPagesPerSort: Int = DEFAULT_COMMENT_PAGES_PER_SORT,
) {
    init {
        if (seriesNumber != null && seriesNumber <= 0) throw InvalidCollectionRequestException("Invalid series number")
        if (directAid != null && directAid <= 0) throw InvalidCollectionRequestException("Invalid video aid")
        if (seriesNumber != null && directAid != null) throw InvalidCollectionRequestException("Choose a series or one video")
        if (maxVideos !in 1..MAX_VIDEOS_PER_JOB) throw InvalidCollectionRequestException("Invalid video limit")
        if (maxCommentPagesPerSort !in COMMENT_PAGE_BUDGETS) {
            throw InvalidCollectionRequestException("Invalid comment page budget")
        }
    }

    companion object {
        const val MAX_VIDEOS_PER_JOB = 200
        const val KEY_SERIES_NUMBER = "series_number"
        const val KEY_MAX_VIDEOS = "max_videos"
        const val KEY_STRATEGY = "strategy"
        const val KEY_DIRECT_AID = "direct_aid"
        const val KEY_MAX_COMMENT_PAGES_PER_SORT = "max_comment_pages_per_sort"
        const val DEFAULT_COMMENT_PAGES_PER_SORT = 100
        val COMMENT_PAGE_BUDGETS = setOf(20, 50, 100)
    }
}

data class NativeCollectionProgress(
    val completedVideos: Int,
    val plannedVideos: Int,
    val currentIndex: Int,
    val stageCode: String,
) {
    fun stagePercent(): Int? {
        if (stageCode == "video_saved" || stageCode == "saving_report" || stageCode == "complete") return 100
        val (done, total) = stageUnits() ?: return if (stageCode == "details" || stageCode == "comments" || stageCode == "video") 0 else null
        if (total == null || total <= 0) return null
        return (done.toDouble() / total * 100.0).toInt().coerceIn(0, 100)
    }

    fun isDeterminate(): Boolean = plannedVideos > 0 && stageCode !in setOf("starting", "listing") &&
        !(stageCode.startsWith("comments:") && stageUnits()?.second == null)

    fun percent(): Int {
        if (stageCode == "complete") return 100
        if (plannedVideos <= 0) return 0
        val completed = completedVideos.coerceIn(0, plannedVideos).toDouble()
        val activeFraction = stageFraction() ?: 0.0
        // Reserve the final percentage point for the report store commit. A completed
        // collection can therefore still show "saving" instead of a premature 100%.
        return (((completed + activeFraction) / plannedVideos) * 99.0).toInt().coerceIn(0, 99)
    }

    private fun stageFraction(): Double? {
        val units = stageUnits()
        val local = units?.let { (done, total) -> if (total != null && total > 0) (done.toDouble() / total).coerceIn(0.0, 1.0) else null }
        return when {
            stageCode == "details" -> 0.0
            stageCode == "comments" -> 0.05
            stageCode.startsWith("comments:") -> local?.let { 0.05 + 0.50 * it } ?: 0.05
            stageCode == "comments_done" -> 0.55
            stageCode.startsWith("danmaku:") -> local?.let { 0.55 + 0.20 * it } ?: 0.55
            stageCode == "danmaku_done" -> 0.75
            stageCode.startsWith("analysis:") -> local?.let { 0.75 + 0.20 * it } ?: 0.75
            stageCode == "video_saved" || stageCode == "saving_report" -> 0.0
            stageCode == "complete" -> 1.0
            else -> 0.0
        }
    }

    private fun stageUnits(): Pair<Int, Int?>? {
        val match = Regex("^(?:comments|danmaku|analysis):(?:(\\d+)/(\\d+))$").matchEntire(stageCode) ?: return null
        val completed = match.groupValues[1].toIntOrNull() ?: return null
        val total = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 }
        val normalizedCompleted = if (stageCode.startsWith("danmaku:")) (completed - 1).coerceAtLeast(0) else completed
        return normalizedCompleted to total
    }
}

/** Keeps WorkManager writes bounded during very long FULL runs while publishing useful milestones. */
internal fun shouldPublishNativeCollectionProgress(
    previous: NativeCollectionProgress?,
    next: NativeCollectionProgress,
    nowEpochMillis: Long,
    lastPublishedEpochMillis: Long,
): Boolean {
    if (previous == null || next.stageCode in setOf("comments_done", "danmaku_done", "video_saved", "saving_report", "complete")) return true
    if (previous.stageCode.substringBefore(':') != next.stageCode.substringBefore(':')) return true
    val elapsed = nowEpochMillis - lastPublishedEpochMillis
    if (elapsed >= 5_000L) return true
    val oldStagePercent = previous.stagePercent()
    val newStagePercent = next.stagePercent()
    if (oldStagePercent != null && newStagePercent != null &&
        newStagePercent / 10 != oldStagePercent / 10 && elapsed >= 1_000L
    ) return true
    return next.percent() > previous.percent() && elapsed >= 2_000L
}

data class NativeCollectionResult(
    val report: MobileReport,
    val reportStorageKey: String?,
    val completedVideos: Int,
    val plannedVideos: Int,
    val failure: NativeCollectionFailure?,
)

interface NativeCollectionBackend {
    suspend fun latestSeries(): WeeklySeries?
    suspend fun seriesInfo(number: Long): WeeklySeries?
    suspend fun listVideos(number: Long): List<WeeklyVideo>
    suspend fun videoByAid(aid: Long): WeeklyVideo
    suspend fun collectVideo(video: WeeklyVideo, strategy: NativeCommentStrategy, onStage: suspend (String) -> Unit): CollectedVideoAnalysis

    /** Budget-aware extension keeps existing backend implementations source-compatible. */
    suspend fun collectVideo(
        video: WeeklyVideo,
        strategy: NativeCommentStrategy,
        maxCommentPagesPerSort: Int,
        onStage: suspend (String) -> Unit,
    ): CollectedVideoAnalysis = collectVideo(video, strategy, onStage)
}

fun interface NativeCollectionReportSink { fun save(report: MobileReport): String }

data class NativeCollectionCheckpoint(
    val fingerprint: String,
    val completedAids: Set<Long>,
    val report: MobileReport,
)

interface NativeCollectionCheckpointStore {
    fun load(workId: UUID, fingerprint: String): NativeCollectionCheckpoint?
    fun save(workId: UUID, checkpoint: NativeCollectionCheckpoint)
    fun clear(workId: UUID)
}

object EmptyNativeCollectionCheckpointStore : NativeCollectionCheckpointStore {
    override fun load(workId: UUID, fingerprint: String): NativeCollectionCheckpoint? = null
    override fun save(workId: UUID, checkpoint: NativeCollectionCheckpoint) = Unit
    override fun clear(workId: UUID) = Unit
}

/** App-private, atomic checkpoint store. It keeps only the bounded mobile report projection, never WorkManager Data. */
class FileNativeCollectionCheckpointStore(private val privateDirectory: File) : NativeCollectionCheckpointStore {
    private val directory: Path = privateDirectory.toPath().toAbsolutePath().normalize()

    override fun load(workId: UUID, fingerprint: String): NativeCollectionCheckpoint? {
        val path = pathFor(workId)
        if (!Files.exists(path)) return null
        return try {
            if (Files.size(path) > MAX_CHECKPOINT_BYTES) return null
            val fields = String(Files.readAllBytes(path), StandardCharsets.UTF_8).split('\n')
            if (fields.size != 5 || fields[0] != HEADER) return null
            val storedFingerprint = fields[1]
            if (storedFingerprint != fingerprint) return null
            val aids = fields[2].split(',').filter { it.isNotEmpty() }.map { it.toLong() }.toSet()
            if (aids.any { it <= 0 } || aids.size != fields[2].split(',').filter { it.isNotEmpty() }.size) return null
            val payload = Base64.getUrlDecoder().decode(fields[3])
            if (payload.size > MobileReportDecoder.MAX_BYTES) return null
            val report = MobileReportDecoder.decode(payload)
            val reportAids = report.videos.mapNotNull { it.aid.toLongOrNull()?.takeIf { aid -> aid > 0 } }.toSet()
            if (reportAids != aids || reportAids.size != report.videos.size) return null
            NativeCollectionCheckpoint(storedFingerprint, aids, report)
        } catch (_: Exception) {
            null
        }
    }

    override fun save(workId: UUID, checkpoint: NativeCollectionCheckpoint) {
        require(checkpoint.fingerprint.matches(FINGERPRINT_PATTERN)) { "Invalid checkpoint fingerprint" }
        require(checkpoint.completedAids.all { it > 0 }) { "Invalid checkpoint aid" }
        val payload = MobileReportEncoder.encode(checkpoint.report)
        val aids = checkpoint.completedAids.toList().sorted().joinToString(",")
        val text = buildString {
            append(HEADER).append('\n')
            append(checkpoint.fingerprint).append('\n')
            append(aids).append('\n')
            append(Base64.getUrlEncoder().withoutPadding().encodeToString(payload)).append('\n')
        }
        Files.createDirectories(directory)
        val temp = directory.resolve(workId.toString() + ".checkpoint.tmp")
        val target = pathFor(workId)
        try {
            FileOutputStream(temp.toFile()).use { output ->
                output.write(text.toByteArray(StandardCharsets.UTF_8))
                output.fd.sync()
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (error: AtomicMoveNotSupportedException) {
                throw IOException("Checkpoint storage does not support atomic replacement", error)
            }
        } catch (error: Exception) {
            try { Files.deleteIfExists(temp) } catch (_: Exception) { }
            throw error
        }
    }

    override fun clear(workId: UUID) {
        Files.deleteIfExists(pathFor(workId))
    }

    private fun pathFor(workId: UUID): Path = directory.resolve(workId.toString() + CHECKPOINT_SUFFIX)

    private companion object {
        const val HEADER = "bilibili-native-collection-checkpoint-v1"
        const val CHECKPOINT_SUFFIX = ".checkpoint.tsv"
        const val MAX_CHECKPOINT_BYTES = 16 * 1024 * 1024L
        val FINGERPRINT_PATTERN = Regex("^[0-9a-f]{64}$")
    }
}

internal fun nativeCollectionFingerprint(request: NativeCollectionRequest, videos: List<WeeklyVideo>): String {
    val canonical = buildString {
        append(request.seriesNumber ?: "-").append('|')
        append(request.directAid ?: "-").append('|')
        append(request.maxVideos).append('|').append(request.strategy.code).append('|')
        append(request.maxCommentPagesPerSort).append('|')
        videos.forEach { append(it.aid).append(',') }
    }
    return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
}

/** Sequential collection that persists completed videos as a partial report on a later failure. */
class NativeCollectionRunner(
    private val backend: NativeCollectionBackend,
    private val checkpointStore: NativeCollectionCheckpointStore = EmptyNativeCollectionCheckpointStore,
    private val workId: UUID? = null,
    private val shouldPersistReport: (NativeCollectionFailure?, Int, Int) -> Boolean = { _, _, _ -> true },
    private val sink: NativeCollectionReportSink,
) {
    /** Keeps checkpoint-aware positional construction source-compatible for tests and callers. */
    constructor(
        backend: NativeCollectionBackend,
        reportSink: NativeCollectionReportSink,
        store: NativeCollectionCheckpointStore,
        id: UUID?,
    ) : this(backend, store, id, sink = reportSink)

    /** Preserves the original checkpoint-aware public positional constructor. */
    constructor(
        backend: NativeCollectionBackend,
        checkpointStore: NativeCollectionCheckpointStore,
        workId: UUID?,
        reportSink: NativeCollectionReportSink,
    ) : this(backend, checkpointStore, workId, sink = reportSink)

    suspend fun run(request: NativeCollectionRequest, onProgress: suspend (NativeCollectionProgress) -> Unit = {}): NativeCollectionResult {
        var series: WeeklySeries? = null
        var videos = emptyList<WeeklyVideo>()
        val completed = mutableListOf<CollectedVideoAnalysis>()
        val completedAids = linkedSetOf<Long>()
        var resumedReport: MobileReport? = null
        var completedCount = 0
        var fingerprint: String? = null
        var currentIndex = 0
        var failure: NativeCollectionFailure? = null
        var cancellation: CancellationException? = null
        try {
            onProgress(NativeCollectionProgress(0, request.maxVideos, 0, "listing"))
            if (request.directAid != null) {
                videos = listOf(backend.videoByAid(request.directAid))
            } else {
                series = if (request.seriesNumber == null) backend.latestSeries() else backend.seriesInfo(request.seriesNumber)
                val number = request.seriesNumber ?: series?.number ?: throw InvalidCollectionRequestException("No series available")
                videos = backend.listVideos(number).take(request.maxVideos)
            }
            fingerprint = nativeCollectionFingerprint(request, videos)
            if (workId != null) {
                val checkpoint = checkpointStore.load(workId, fingerprint!!)
                val knownAids = checkpoint?.report?.videos?.mapNotNull { it.aid.toLongOrNull()?.takeIf { aid -> aid > 0 } }?.toSet().orEmpty()
                if (checkpoint != null && knownAids.all { aid -> videos.any { it.aid == aid } }) {
                    resumedReport = checkpoint.report
                    completedAids += checkpoint.completedAids
                    completedCount = completedAids.size
                }
            }
            for ((index, video) in videos.withIndex()) {
                currentIndex = index + 1
                if (video.aid in completedAids) {
                    onProgress(NativeCollectionProgress(completedCount, videos.size, currentIndex, "checkpoint"))
                    continue
                }
                try {
                    onProgress(NativeCollectionProgress(completedCount, videos.size, currentIndex, "video"))
                    val analysis = backend.collectVideo(video, request.strategy, request.maxCommentPagesPerSort) { stage ->
                        onProgress(NativeCollectionProgress(completedCount, videos.size, currentIndex, stage.take(48)))
                    }
                    completed += analysis
                    completedAids += video.aid
                    completedCount = completedAids.size
                    val partial = mergeCollectionReports(
                        resumedReport,
                        NativeReportFactory.build(series, completed, completed.size, completed.size),
                        series,
                        videos.size,
                        completedCount,
                    )
                    // The terminal checkpoint is the durable source of truth if the process
                    // stops after the report sink commits but before WorkManager records success.
                    // Give that complete snapshot a Work-scoped ID so its replay is byte-identical.
                    val checkpointReport = if (workId != null && completedCount == videos.size) {
                        partial.copy(
                            reportId = completedReportId(workId),
                            sourceRunId = completedReportRunId(workId),
                        )
                    } else {
                        partial
                    }
                    resumedReport = checkpointReport
                    val currentFingerprint = requireNotNull(fingerprint)
                    if (workId != null) {
                        checkpointStore.save(workId, NativeCollectionCheckpoint(currentFingerprint, completedAids.toSet(), checkpointReport))
                    }
                    onProgress(NativeCollectionProgress(completedCount, videos.size, currentIndex, "video_saved"))
                } catch (cancelled: CancellationException) {
                    cancellation = cancelled
                    failure = NativeCollectionFailure.CANCELLED
                    break
                } catch (error: Exception) {
                    failure = classify(error)
                    break
                }
            }
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
            failure = NativeCollectionFailure.CANCELLED
        } catch (error: Exception) {
            failure = classify(error)
        }

        val assembledReport = if (workId != null && failure == null && videos.isNotEmpty() &&
            completedCount == videos.size && resumedReport != null
        ) {
            // Reuse the exact terminal checkpoint metadata (report ID, source run ID, and
            // exported timestamp). A retry after sink persistence then serializes the same JSON.
            resumedReport!!
        } else {
            mergeCollectionReports(
                resumedReport,
                if (completed.isEmpty()) null else NativeReportFactory.build(series, completed, completed.size, completed.size),
                series,
                videos.size,
                completedCount,
            )
        }
        val report = if (workId != null && failure == null && completedCount == videos.size) {
            // Empty successful collections have no per-video checkpoint, so assign their stable
            // identity here; non-empty collections already carry it from the terminal checkpoint.
            assembledReport.copy(
                reportId = completedReportId(workId),
                sourceRunId = completedReportRunId(workId),
            )
        } else {
            assembledReport
        }
        val willPersist = shouldPersistReport(failure, completedCount, videos.size)
        if (willPersist) onProgress(NativeCollectionProgress(completedCount, videos.size, currentIndex, "saving_report"))
        val storageKey = if (!willPersist) {
            null
        } else try { sink.save(report) } catch (_: Exception) {
            failure = NativeCollectionFailure.STORAGE
            null
        }
        if (willPersist && failure == null && completedCount == videos.size) {
            onProgress(NativeCollectionProgress(completedCount, videos.size, currentIndex, "complete"))
        }
        if (failure == null && completedCount == videos.size) {
            workId?.let { id -> runCatching { checkpointStore.clear(id) } }
        }
        cancellation?.let { throw it }
        return NativeCollectionResult(report, storageKey, completedCount, videos.size, failure)
    }

    private fun classify(error: Throwable): NativeCollectionFailure = when (error) {
        is InvalidCollectionRequestException -> NativeCollectionFailure.INVALID_REQUEST
        is CommentCollectionIncompleteException -> when (error.reason) {
            CollectionIncompleteReason.RETRIES_EXHAUSTED -> when (error.requestFailure) {
                CollectorRequestFailure.TRANSPORT -> NativeCollectionFailure.NETWORK
                CollectorRequestFailure.RATE_LIMIT_412, CollectorRequestFailure.BLOCKED_403 -> NativeCollectionFailure.RATE_LIMITED
                null -> NativeCollectionFailure.COLLECTION_INCOMPLETE
            }
            CollectionIncompleteReason.CHECKPOINT_WRITE_FAILED -> NativeCollectionFailure.STORAGE
            else -> NativeCollectionFailure.COLLECTION_INCOMPLETE
        }
        is BilibiliApiException -> when (error.kind) {
            BilibiliFailureKind.AUTHENTICATION -> NativeCollectionFailure.AUTHENTICATION
            BilibiliFailureKind.RATE_LIMITED -> NativeCollectionFailure.RATE_LIMITED
            BilibiliFailureKind.NETWORK, BilibiliFailureKind.SERVER -> NativeCollectionFailure.NETWORK
            BilibiliFailureKind.NOT_FOUND -> NativeCollectionFailure.NOT_FOUND
            else -> NativeCollectionFailure.UNKNOWN
        }
        is IOException -> NativeCollectionFailure.NETWORK
        else -> NativeCollectionFailure.UNKNOWN
    }
}

internal fun completedReportId(workId: UUID): String = "android-work-" + workId

private fun completedReportRunId(workId: UUID): String = "android-work-run-" + workId

private fun mergeCollectionReports(
    existing: MobileReport?,
    incoming: MobileReport?,
    series: WeeklySeries?,
    plannedVideos: Int,
    completedVideos: Int,
): MobileReport {
    val source = incoming ?: existing ?: NativeReportFactory.build(series, emptyList(), plannedVideos, 0)
    val videos = (existing?.videos.orEmpty() + incoming?.videos.orEmpty()).distinctBy { it.aid }
    val summary = ReportSummary(
        videos = videos.size.toLong(),
        comments = videos.sumOf { it.metrics.comments },
        subReplies = videos.sumOf { it.metrics.subReplies },
        danmaku = videos.sumOf { it.metrics.danmaku },
        views = videos.sumOf { it.metrics.views },
    )
    val status = when {
        plannedVideos <= 0 -> "unknown"
        completedVideos >= plannedVideos -> "complete"
        else -> "partial"
    }
    return source.copy(
        seriesNumber = series?.number ?: source.seriesNumber,
        seriesName = series?.name ?: source.seriesName,
        collectorStatus = status,
        completedVideos = completedVideos.toLong().takeIf { plannedVideos > 0 },
        plannedVideos = plannedVideos.toLong().takeIf { plannedVideos > 0 },
        summary = summary,
        videos = videos,
    )
}

class BilibiliNativeCollectionBackend(
    private val api: BilibiliApi,
    private val commentsLimiter: AdaptiveRateLimiter = AdaptiveRateLimiter.comments(),
    private val danmakuLimiter: AdaptiveRateLimiter = AdaptiveRateLimiter.danmaku(),
    private val danmakuCheckpointStore: DanmakuSegmentCheckpointStore = EmptyDanmakuSegmentCheckpointStore,
    private val segmentWorkId: UUID? = null,
    private val commentCheckpointStore: CommentPageCheckpointStore = EmptyCommentPageCheckpointStore,
) : NativeCollectionBackend {
    private val commentSource = BilibiliCommentPageSource(api)
    private val danmakuSource = BilibiliDanmakuSource(api, checkpointStore = danmakuCheckpointStore)

    override suspend fun latestSeries() = api.fetchLatestWeeklySeries()
    override suspend fun seriesInfo(number: Long) = api.fetchWeeklySeries().firstOrNull { it.number == number }
    override suspend fun listVideos(number: Long) = api.fetchWeeklyVideos(number)
    override suspend fun videoByAid(aid: Long): WeeklyVideo {
        val details = api.fetchVideoDetails(aid = aid)
        return WeeklyVideo(
            aid = details.aid,
            bvid = details.bvid,
            cid = details.pages.firstOrNull()?.cid ?: 0,
            title = details.title,
            ownerName = details.ownerName,
            ownerMid = details.ownerMid,
            views = details.views,
            danmaku = details.danmaku,
            replies = details.replies,
            favorites = details.favorites,
            coins = details.coins,
            shares = details.shares,
            likes = details.likes,
            durationSeconds = details.durationSeconds,
            coverUrl = details.coverUrl,
            publishedAtEpochSeconds = details.publishedAtEpochSeconds,
        )
    }

    override suspend fun collectVideo(video: WeeklyVideo, strategy: NativeCommentStrategy, onStage: suspend (String) -> Unit): CollectedVideoAnalysis =
        collectVideo(video, strategy, NativeCollectionRequest.DEFAULT_COMMENT_PAGES_PER_SORT, onStage)

    override suspend fun collectVideo(
        video: WeeklyVideo,
        strategy: NativeCommentStrategy,
        maxCommentPagesPerSort: Int,
        onStage: suspend (String) -> Unit,
    ): CollectedVideoAnalysis {
        require(maxCommentPagesPerSort in NativeCollectionRequest.COMMENT_PAGE_BUDGETS)
        onStage("details")
        val details = api.fetchVideoDetails(aid = video.aid)
        onStage("comments")
        val pager = CommentPager(
            commentSource,
            pageLimiter = commentsLimiter,
            checkpointStore = commentCheckpointStore,
            workId = segmentWorkId,
        )
        val pageBudget = commentPageBudgetForStrategy(strategy, maxCommentPagesPerSort)
        val collectionProgress: suspend (com.lbw597.bilibilianalyzer.data.collector.CommentProgress) -> Unit = { pageProgress ->
            onStage("comments:" + pageProgress.pagesFetched + "/" + (pageProgress.expectedTotalPages ?: 0))
        }
        val collection = when (strategy) {
            NativeCommentStrategy.TIME -> pager.collectTimeOnly(video.aid, maxPages = requireNotNull(pageBudget), onSuspendProgress = collectionProgress)
            NativeCommentStrategy.MAXIMIZED -> pager.collectMaximized(video.aid, maxPagesPerMode = requireNotNull(pageBudget), onSuspendProgress = collectionProgress)
            NativeCommentStrategy.FULL -> pager.collectFull(video.aid, onSuspendProgress = collectionProgress)
        }
        onStage("comments_done")
        val rawDanmaku = collectDanmaku(video, details, onStage)
        onStage("danmaku_done")
        val comments = collection.comments.map { item ->
            AnalysisComment(item.rpid, item.mid, item.content, item.like, item.rcount, item.upReplied,
                item.replies.map { it.mid }.filter { it > 0 }.toSet(), item.ctime.takeIf { it > 0 })
        }
        val danmaku = rawDanmaku.map { AnalysisDanmaku(it.progress, it.mode.toInt(), it.color.toInt(), it.pool.toInt(), it.content) }
        val duration = details.durationSeconds.takeIf { it > 0 } ?: video.durationSeconds
        val analysis = kotlinx.coroutines.coroutineScope {
            val analysisUpdates = kotlinx.coroutines.channels.Channel<Pair<Int, Int>>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val reporter = launch {
                for ((done, total) in analysisUpdates) onStage("analysis:" + done + "/" + total)
            }
            val analyzed = withContext(kotlinx.coroutines.Dispatchers.Default) {
                VideoAnalyzer.analyze(comments, danmaku, duration, details.ownerMid) { done, total ->
                    analysisUpdates.trySend(done to total)
                }
            }
            analysisUpdates.close()
            reporter.join()
            CollectedVideoAnalysis(video.copy(durationSeconds = duration), analyzed, collection)
        }
        // Keep comment cursors until the Worker has persisted the final report. Clearing here
        // loses the completed comment pages if the process dies before the Runner saves a video.
        return analysis
    }

    private suspend fun collectDanmaku(video: WeeklyVideo, details: BilibiliVideoDetails, onStage: suspend (String) -> Unit) = buildList {
        val pages = details.pages.filter { it.cid > 0 }.ifEmpty {
            if (video.cid <= 0) emptyList() else listOf(
                com.lbw597.bilibilianalyzer.data.remote.VideoPage(video.cid, 1, video.title,
                    details.durationSeconds.takeIf { it > 0 } ?: video.durationSeconds, details.width, details.height, ""),
            )
        }
        var offset = 0L
        var ordinal = 0
        val total = pages.sumOf { danmakuSegmentCount(it.durationSeconds) }
        for (page in pages) {
            val count = danmakuSegmentCount(page.durationSeconds)
            for (index in 1..count) {
                ordinal++
                onStage("danmaku:" + ordinal + "/" + total)
                val restored = segmentWorkId?.let { workId ->
                    danmakuSource.loadCheckpointedSegment(workId, video.aid, page.cid, index)
                }
                val segment = if (restored != null) restored else {
                    if (ordinal > 1) danmakuLimiter.waitBeforeNext()
                    val fetched = segmentWorkId?.let { workId ->
                        danmakuSource.fetchSegment(workId, video.aid, page.cid, index)
                    } ?: danmakuSource.fetchSegment(page.cid, index)
                    danmakuLimiter.recordSuccess()
                    fetched
                }
                addAll(segment.map { it.copy(progress = it.progress + offset) })
            }
            offset += page.durationSeconds * 1000L
        }
    }
}

internal fun commentPageBudgetForStrategy(strategy: NativeCommentStrategy, requestedBudget: Int): Int? {
    if (requestedBudget !in NativeCollectionRequest.COMMENT_PAGE_BUDGETS) {
        throw InvalidCollectionRequestException("Invalid comment page budget")
    }
    return when (strategy) {
        NativeCommentStrategy.TIME, NativeCommentStrategy.MAXIMIZED -> requestedBudget
        NativeCommentStrategy.FULL -> null
    }
}

/** Stable public job API. Cookie, user text, and comment payloads never enter WorkManager Data/notifications. */
object NativeCollectionJobs {
    private const val UNIQUE_NAME = "bilibili-native-series-collection"
    internal const val OUTPUT_REPORT_STORAGE_KEY = "report_storage_key"
    internal const val OUTPUT_FAILURE = "failure_kind"
    internal const val OUTPUT_RETRYABLE = "retryable"
    internal const val PROGRESS_COMPLETED = "completed_videos"
    internal const val PROGRESS_PLANNED = "planned_videos"
    internal const val PROGRESS_CURRENT = "current_index"
    internal const val PROGRESS_STAGE = "stage_code"
    internal const val PROGRESS_PERCENT = "progress_percent"
    internal const val PROGRESS_STAGE_PERCENT = "stage_percent"
    internal const val PROGRESS_DETERMINATE = "progress_determinate"
    internal const val PROGRESS_STARTED_AT = "progress_started_at_epoch_ms"
    internal const val MAX_WORKER_ATTEMPTS = 3
    private const val NO_SERIES = Long.MIN_VALUE

    fun schedule(context: Context, seriesNumber: Long? = null, maxVideos: Int = 20,
                 strategy: NativeCommentStrategy = NativeCommentStrategy.MAXIMIZED, directAid: Long? = null,
                 maxCommentPagesPerSort: Int = NativeCollectionRequest.DEFAULT_COMMENT_PAGES_PER_SORT): UUID {
        val input = NativeCollectionRequest(seriesNumber, maxVideos, strategy, directAid, maxCommentPagesPerSort)
        val work = OneTimeWorkRequestBuilder<NativeCollectionWorker>()
            .setInputData(workDataOf(
                NativeCollectionRequest.KEY_SERIES_NUMBER to (input.seriesNumber ?: NO_SERIES),
                NativeCollectionRequest.KEY_MAX_VIDEOS to input.maxVideos,
                NativeCollectionRequest.KEY_STRATEGY to input.strategy.code,
                NativeCollectionRequest.KEY_DIRECT_AID to (input.directAid ?: 0L),
                NativeCollectionRequest.KEY_MAX_COMMENT_PAGES_PER_SORT to input.maxCommentPagesPerSort,
            ))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_NAME + "-" + work.id.toString(), ExistingWorkPolicy.KEEP, work)
        return work.id
    }

    fun cancel(context: Context, workId: UUID) {
        val appContext = context.applicationContext
        val segmentCheckpointStore = FileDanmakuSegmentCheckpointStore(
            File(appContext.filesDir, "danmaku-segment-checkpoints"),
        )
        val checkpointStore = FileNativeCollectionCheckpointStore(
            File(appContext.filesDir, "collection-checkpoints"),
        )
        val commentCheckpointStore = FileCommentPageCheckpointStore(
            File(appContext.filesDir, "comment-page-checkpoints"),
        )
        segmentCheckpointStore.cancel(workId)
        commentCheckpointStore.cancel(workId)
        clearExplicitCancellationCheckpoints(segmentCheckpointStore, checkpointStore, workId, commentCheckpointStore)
        WorkManager.getInstance(appContext).cancelWorkById(workId)
    }

    fun observe(context: Context, workId: UUID): LiveData<WorkInfo?> =
        WorkManager.getInstance(context.applicationContext).getWorkInfoByIdLiveData(workId)

    internal fun requestFrom(input: Data): NativeCollectionRequest {
        val value = input.getLong(NativeCollectionRequest.KEY_SERIES_NUMBER, NO_SERIES)
        val aid = input.getLong(NativeCollectionRequest.KEY_DIRECT_AID, 0L)
        return NativeCollectionRequest(
            value.takeUnless { it == NO_SERIES },
            input.getInt(NativeCollectionRequest.KEY_MAX_VIDEOS, 20),
            NativeCommentStrategy.fromCode(input.getString(NativeCollectionRequest.KEY_STRATEGY) ?: "maximized"),
            aid.takeIf { it > 0 },
            input.getInt(
                NativeCollectionRequest.KEY_MAX_COMMENT_PAGES_PER_SORT,
                NativeCollectionRequest.DEFAULT_COMMENT_PAGES_PER_SORT,
            ),
        )
    }
}

internal fun shouldRetryNativeCollection(failure: NativeCollectionFailure?, runAttemptCount: Int): Boolean =
    failure in setOf(NativeCollectionFailure.NETWORK, NativeCollectionFailure.RATE_LIMITED) &&
        runAttemptCount < NativeCollectionJobs.MAX_WORKER_ATTEMPTS - 1

internal fun shouldRetryCompletedReportLookup(runAttemptCount: Int): Boolean =
    runAttemptCount < NativeCollectionJobs.MAX_WORKER_ATTEMPTS - 1

/** Clears only after the runner reports a fully persisted successful report. */
internal fun clearDanmakuSegmentCheckpointOnSuccess(
    store: DanmakuSegmentCheckpointStore,
    workId: UUID,
    failure: NativeCollectionFailure?,
    completedVideos: Int,
    plannedVideos: Int,
): Boolean {
    if (failure != null || completedVideos != plannedVideos) return false
    store.clear(workId)
    return true
}

/** Explicit user cancellation owns cleanup even when WorkManager has not started the worker yet. */
internal fun clearNativeCheckpointOnExplicitCancel(
    store: NativeCollectionCheckpointStore,
    workId: UUID,
) {
    runCatching { store.clear(workId) }
}

/** Handles the race where cancellation happens while a worker is writing a checkpoint. */
internal fun clearExplicitCancellationCheckpoints(
    segmentStore: FileDanmakuSegmentCheckpointStore,
    nativeStore: NativeCollectionCheckpointStore,
    workId: UUID,
    commentStore: CommentPageCheckpointStore? = null,
): Boolean {
    val segmentCancelled = segmentStore.isExplicitlyCancelled(workId)
    val commentsCancelled = commentStore?.isExplicitlyCancelled(workId) == true
    if (!segmentCancelled && !commentsCancelled) return false
    if (segmentCancelled) segmentStore.clear(workId)
    if (commentsCancelled) commentStore?.clear(workId)
    clearNativeCheckpointOnExplicitCancel(nativeStore, workId)
    return true
}

internal fun completedReportSuccessData(report: MobileReport, storageKey: String): Data {
    val completed = report.completedVideos?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: report.videos.size
    val planned = report.plannedVideos?.coerceIn(0, Int.MAX_VALUE.toLong())?.toInt() ?: report.videos.size
    return Data.Builder()
        .putInt(NativeCollectionJobs.PROGRESS_COMPLETED, completed)
        .putInt(NativeCollectionJobs.PROGRESS_PLANNED, planned)
        .putBoolean(NativeCollectionJobs.OUTPUT_RETRYABLE, false)
        .putString(NativeCollectionJobs.OUTPUT_REPORT_STORAGE_KEY, storageKey)
        .build()
}

class NativeCollectionWorker(context: Context, private val workerParameters: androidx.work.WorkerParameters) : CoroutineWorker(context, workerParameters) {
    override suspend fun doWork(): Result {
        val segmentCheckpointStore = FileDanmakuSegmentCheckpointStore(
            File(applicationContext.filesDir, "danmaku-segment-checkpoints"),
        )
        val checkpointStore = FileNativeCollectionCheckpointStore(
            File(applicationContext.filesDir, "collection-checkpoints"),
        )
        val commentCheckpointStore = FileCommentPageCheckpointStore(
            File(applicationContext.filesDir, "comment-page-checkpoints"),
        )
        val request = try { NativeCollectionJobs.requestFrom(inputData) } catch (_: RuntimeException) {
            segmentCheckpointStore.clear(workerParameters.id)
            runCatching { checkpointStore.clear(workerParameters.id) }
            commentCheckpointStore.clear(workerParameters.id)
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.INVALID_REQUEST.name))
        }
        if (clearExplicitCancellationCheckpoints(segmentCheckpointStore, checkpointStore, workerParameters.id, commentCheckpointStore)) {
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.CANCELLED.name))
        }
        val store = MobileReportStore(File(applicationContext.filesDir, "mobile-reports"))
        val completedCollection = try {
            store.findCompletedCollection(
                completedReportId(workerParameters.id),
                completedReportRunId(workerParameters.id),
            )
        } catch (_: Exception) {
            // This is a read-only recovery probe. Keep every collection checkpoint if the report
            // store cannot be read, so a storage hiccup does not discard collected progress.
            return if (shouldRetryCompletedReportLookup(runAttemptCount)) {
                Result.retry()
            } else {
                Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.STORAGE.name))
            }
        }
        if (completedCollection != null) {
            if (clearExplicitCancellationCheckpoints(segmentCheckpointStore, checkpointStore, workerParameters.id, commentCheckpointStore)) {
                return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.CANCELLED.name))
            }
            runCatching { segmentCheckpointStore.clear(workerParameters.id) }
            runCatching { checkpointStore.clear(workerParameters.id) }
            runCatching { commentCheckpointStore.clear(workerParameters.id) }
            return Result.success(
                completedReportSuccessData(completedCollection.report, completedCollection.metadata.storageKey),
            )
        }
        val progressStartedAtEpochMillis = System.currentTimeMillis()
        try {
            val initialProgress = NativeCollectionProgress(0, request.maxVideos, 0, "starting")
            setProgress(workDataOf(
                NativeCollectionJobs.PROGRESS_COMPLETED to 0,
                NativeCollectionJobs.PROGRESS_PLANNED to request.maxVideos,
                NativeCollectionJobs.PROGRESS_CURRENT to 0,
                NativeCollectionJobs.PROGRESS_STAGE to "starting",
                NativeCollectionJobs.PROGRESS_PERCENT to initialProgress.percent(),
                NativeCollectionJobs.PROGRESS_STAGE_PERCENT to 0,
                NativeCollectionJobs.PROGRESS_DETERMINATE to false,
                NativeCollectionJobs.PROGRESS_STARTED_AT to progressStartedAtEpochMillis,
            ))
            setForeground(foregroundInfo(initialProgress))
        } catch (cancelled: CancellationException) {
            clearExplicitCancellationCheckpoints(segmentCheckpointStore, checkpointStore, workerParameters.id, commentCheckpointStore)
            throw cancelled
        } catch (_: Exception) {
            segmentCheckpointStore.clear(workerParameters.id)
            runCatching { checkpointStore.clear(workerParameters.id) }
            commentCheckpointStore.clear(workerParameters.id)
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.STORAGE.name))
        }
        val credential = try {
            SessionCredentialStore(File(applicationContext.filesDir, "secure")).load()
        } catch (_: Exception) {
            segmentCheckpointStore.clear(workerParameters.id)
            runCatching { checkpointStore.clear(workerParameters.id) }
            commentCheckpointStore.clear(workerParameters.id)
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.AUTHENTICATION.name))
        }
        val runner = NativeCollectionRunner(
            backend = BilibiliNativeCollectionBackend(
                api = BilibiliApi(credential),
                danmakuCheckpointStore = segmentCheckpointStore,
                segmentWorkId = workerParameters.id,
                commentCheckpointStore = commentCheckpointStore,
            ),
            sink = { report -> store.save(MobileReportEncoder.encode(report)).storageKey },
            checkpointStore = checkpointStore,
            workId = workerParameters.id,
            shouldPersistReport = { failure, _, _ ->
                !shouldRetryNativeCollection(failure, runAttemptCount)
            },
        )
        var lastPublishedProgress: NativeCollectionProgress? = null
        var lastPublishedProgressAt = 0L
        val result = try {
            runner.run(request) { progress ->
                val currentTime = System.currentTimeMillis()
                if (!isStopped && shouldPublishNativeCollectionProgress(
                        lastPublishedProgress,
                        progress,
                        currentTime,
                        lastPublishedProgressAt,
                    )
                ) {
                    setProgress(workDataOf(
                        NativeCollectionJobs.PROGRESS_COMPLETED to progress.completedVideos,
                        NativeCollectionJobs.PROGRESS_PLANNED to progress.plannedVideos,
                        NativeCollectionJobs.PROGRESS_CURRENT to progress.currentIndex,
                        NativeCollectionJobs.PROGRESS_STAGE to progress.stageCode.take(48),
                        NativeCollectionJobs.PROGRESS_PERCENT to progress.percent(),
                        NativeCollectionJobs.PROGRESS_STAGE_PERCENT to (progress.stagePercent() ?: -1),
                        NativeCollectionJobs.PROGRESS_DETERMINATE to progress.isDeterminate(),
                        NativeCollectionJobs.PROGRESS_STARTED_AT to progressStartedAtEpochMillis,
                    ))
                    setForeground(foregroundInfo(progress))
                    lastPublishedProgress = progress
                    lastPublishedProgressAt = currentTime
                }
            }
        } catch (cancelled: CancellationException) {
            // Preserve resume state for system stops. Explicit user cancellation is tombstoned in the segment store.
            clearExplicitCancellationCheckpoints(segmentCheckpointStore, checkpointStore, workerParameters.id, commentCheckpointStore)
            throw cancelled
        } catch (_: Exception) {
            // Unexpected terminal failures do not retry, so discard their segment cache.
            segmentCheckpointStore.clear(workerParameters.id)
            runCatching { checkpointStore.clear(workerParameters.id) }
            commentCheckpointStore.clear(workerParameters.id)
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.UNKNOWN.name))
        }
        if (clearExplicitCancellationCheckpoints(segmentCheckpointStore, checkpointStore, workerParameters.id, commentCheckpointStore)) {
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.CANCELLED.name))
        }
        val retryable = shouldRetryNativeCollection(result.failure, runAttemptCount)
        val output = Data.Builder()
            .putInt(NativeCollectionJobs.PROGRESS_COMPLETED, result.completedVideos)
            .putInt(NativeCollectionJobs.PROGRESS_PLANNED, result.plannedVideos)
            .putBoolean(NativeCollectionJobs.OUTPUT_RETRYABLE, retryable)
            .apply {
                result.reportStorageKey?.let { putString(NativeCollectionJobs.OUTPUT_REPORT_STORAGE_KEY, it) }
                result.failure?.let { putString(NativeCollectionJobs.OUTPUT_FAILURE, it.name) }
            }.build()
        return if (clearDanmakuSegmentCheckpointOnSuccess(
                segmentCheckpointStore,
                workerParameters.id,
                result.failure,
                result.completedVideos,
                result.plannedVideos,
            )
        ) {
            commentCheckpointStore.clear(workerParameters.id)
            Result.success(output)
        } else if (retryable) Result.retry() else {
            segmentCheckpointStore.clear(workerParameters.id)
            clearNativeCheckpointOnExplicitCancel(checkpointStore, workerParameters.id)
            commentCheckpointStore.clear(workerParameters.id)
            Result.failure(output)
        }
    }

    private fun foregroundInfo(progress: NativeCollectionProgress): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "视频采集", NotificationManager.IMPORTANCE_LOW))
        }
        val stage = when {
            progress.stageCode == "starting" || progress.stageCode == "listing" -> "正在获取任务规模"
            progress.stageCode == "details" -> "读取视频信息"
            progress.stageCode.startsWith("comments:") -> "采集评论页 " + progress.stageCode.substringAfter(':')
            progress.stageCode.startsWith("danmaku:") -> "采集弹幕分段 " + progress.stageCode.substringAfter(':')
            progress.stageCode.startsWith("analysis:") -> "分析评论与弹幕 " + progress.stageCode.substringAfter(':')
            progress.stageCode == "saving_report" -> "整理并保存报告"
            progress.stageCode == "complete" -> "采集与分析完成"
            else -> "处理视频"
        }
        val videoCount = if (progress.plannedVideos > 0) "视频 " + progress.completedVideos + "/" + progress.plannedVideos + " · " else ""
        val text = videoCount + stage + if (progress.isDeterminate()) " · " + progress.percent() + "%" else ""
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("B站分析采集")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress.percent(), !progress.isDeterminate())
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val CHANNEL_ID = "bilibili_collection"
        const val NOTIFICATION_ID = 8042
    }
}
