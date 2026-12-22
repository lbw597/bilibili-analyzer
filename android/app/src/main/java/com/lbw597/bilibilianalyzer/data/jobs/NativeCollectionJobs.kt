package com.lbw597.bilibilianalyzer.data.jobs

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LiveData
import androidx.work.Constraints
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
import com.lbw597.bilibilianalyzer.data.analytics.AnalysisComment
import com.lbw597.bilibilianalyzer.data.analytics.AnalysisDanmaku
import com.lbw597.bilibilianalyzer.data.analytics.CollectedVideoAnalysis
import com.lbw597.bilibilianalyzer.data.analytics.NativeReportFactory
import com.lbw597.bilibilianalyzer.data.analytics.VideoAnalyzer
import com.lbw597.bilibilianalyzer.data.collector.AdaptiveRateLimiter
import com.lbw597.bilibilianalyzer.data.collector.CommentCollectionIncompleteException
import com.lbw597.bilibilianalyzer.data.collector.CommentPager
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
import java.io.File
import java.io.IOException
import java.util.UUID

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
) {
    init {
        if (seriesNumber != null && seriesNumber <= 0) throw InvalidCollectionRequestException("Invalid series number")
        if (directAid != null && directAid <= 0) throw InvalidCollectionRequestException("Invalid video aid")
        if (seriesNumber != null && directAid != null) throw InvalidCollectionRequestException("Choose a series or one video")
        if (maxVideos !in 1..MAX_VIDEOS_PER_JOB) throw InvalidCollectionRequestException("Invalid video limit")
    }

    companion object {
        const val MAX_VIDEOS_PER_JOB = 200
        const val KEY_SERIES_NUMBER = "series_number"
        const val KEY_MAX_VIDEOS = "max_videos"
        const val KEY_STRATEGY = "strategy"
        const val KEY_DIRECT_AID = "direct_aid"
    }
}

data class NativeCollectionProgress(
    val completedVideos: Int,
    val plannedVideos: Int,
    val currentIndex: Int,
    val stageCode: String,
) {
    fun percent(): Int = if (plannedVideos <= 0) 0 else
        ((completedVideos.toDouble() / plannedVideos) * 100.0).toInt().coerceIn(0, 100)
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
}

fun interface NativeCollectionReportSink { fun save(report: MobileReport): String }

/** Sequential collection that persists completed videos as a partial report on a later failure. */
class NativeCollectionRunner(private val backend: NativeCollectionBackend, private val sink: NativeCollectionReportSink) {
    suspend fun run(request: NativeCollectionRequest, onProgress: suspend (NativeCollectionProgress) -> Unit = {}): NativeCollectionResult {
        var series: WeeklySeries? = null
        var videos = emptyList<WeeklyVideo>()
        val completed = mutableListOf<CollectedVideoAnalysis>()
        var currentIndex = 0
        var failure: NativeCollectionFailure? = null
        var cancellation: CancellationException? = null
        try {
            if (request.directAid != null) {
                videos = listOf(backend.videoByAid(request.directAid))
            } else {
                series = if (request.seriesNumber == null) backend.latestSeries() else backend.seriesInfo(request.seriesNumber)
                val number = request.seriesNumber ?: series?.number ?: throw InvalidCollectionRequestException("No series available")
                videos = backend.listVideos(number).take(request.maxVideos)
            }
            for ((index, video) in videos.withIndex()) {
                currentIndex = index + 1
                try {
                    onProgress(NativeCollectionProgress(completed.size, videos.size, currentIndex, "video"))
                    completed += backend.collectVideo(video, request.strategy) { stage ->
                        onProgress(NativeCollectionProgress(completed.size, videos.size, currentIndex, stage.take(48)))
                    }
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

        val report = try {
            NativeReportFactory.build(series, completed, videos.size, completed.size)
        } catch (_: Exception) {
            NativeReportFactory.build(null, emptyList(), 0, 0)
        }
        val storageKey = try { sink.save(report) } catch (_: Exception) {
            failure = NativeCollectionFailure.STORAGE
            null
        }
        cancellation?.let { throw it }
        return NativeCollectionResult(report, storageKey, completed.size, videos.size, failure)
    }

    private fun classify(error: Throwable): NativeCollectionFailure = when (error) {
        is InvalidCollectionRequestException -> NativeCollectionFailure.INVALID_REQUEST
        is CommentCollectionIncompleteException -> NativeCollectionFailure.COLLECTION_INCOMPLETE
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

class BilibiliNativeCollectionBackend(
    private val api: BilibiliApi,
    private val commentsLimiter: AdaptiveRateLimiter = AdaptiveRateLimiter.comments(),
    private val danmakuLimiter: AdaptiveRateLimiter = AdaptiveRateLimiter.danmaku(),
) : NativeCollectionBackend {
    private val commentSource = BilibiliCommentPageSource(api)
    private val danmakuSource = BilibiliDanmakuSource(api)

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

    override suspend fun collectVideo(video: WeeklyVideo, strategy: NativeCommentStrategy, onStage: suspend (String) -> Unit): CollectedVideoAnalysis {
        onStage("details")
        val details = api.fetchVideoDetails(aid = video.aid)
        onStage("comments")
        val pager = CommentPager(commentSource, pageLimiter = commentsLimiter)
        val collection = when (strategy) {
            NativeCommentStrategy.TIME -> pager.collectTimeOnly(video.aid)
            NativeCommentStrategy.MAXIMIZED -> pager.collectMaximized(video.aid)
            NativeCommentStrategy.FULL -> pager.collectFull(video.aid)
        }
        val rawDanmaku = collectDanmaku(video, details, onStage)
        val comments = collection.comments.map { item ->
            AnalysisComment(item.rpid, item.mid, item.content, item.like, item.rcount, item.upReplied,
                item.replies.map { it.mid }.filter { it > 0 }.toSet(), item.ctime.takeIf { it > 0 })
        }
        val danmaku = rawDanmaku.map { AnalysisDanmaku(it.progress, it.mode.toInt(), it.color.toInt(), it.pool.toInt(), it.content) }
        val duration = details.durationSeconds.takeIf { it > 0 } ?: video.durationSeconds
        return CollectedVideoAnalysis(
            video.copy(durationSeconds = duration),
            VideoAnalyzer.analyze(comments, danmaku, duration, details.ownerMid),
            collection,
        )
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
                if (ordinal > 0) danmakuLimiter.waitBeforeNext()
                ordinal++
                onStage("danmaku:" + ordinal + "/" + total)
                val segment = danmakuSource.fetchSegment(page.cid, index)
                danmakuLimiter.recordSuccess()
                addAll(segment.map { it.copy(progress = it.progress + offset) })
            }
            offset += page.durationSeconds * 1000L
        }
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
    private const val NO_SERIES = Long.MIN_VALUE

    fun schedule(context: Context, seriesNumber: Long? = null, maxVideos: Int = 20,
                 strategy: NativeCommentStrategy = NativeCommentStrategy.MAXIMIZED, directAid: Long? = null): UUID {
        val input = NativeCollectionRequest(seriesNumber, maxVideos, strategy, directAid)
        val work = OneTimeWorkRequestBuilder<NativeCollectionWorker>()
            .setInputData(workDataOf(
                NativeCollectionRequest.KEY_SERIES_NUMBER to (input.seriesNumber ?: NO_SERIES),
                NativeCollectionRequest.KEY_MAX_VIDEOS to input.maxVideos,
                NativeCollectionRequest.KEY_STRATEGY to input.strategy.code,
                NativeCollectionRequest.KEY_DIRECT_AID to (input.directAid ?: 0L),
            ))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(UNIQUE_NAME + "-" + work.id.toString(), ExistingWorkPolicy.KEEP, work)
        return work.id
    }

    fun cancel(context: Context, workId: UUID) { WorkManager.getInstance(context.applicationContext).cancelWorkById(workId) }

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
        )
    }
}

class NativeCollectionWorker(context: Context, parameters: androidx.work.WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val request = try { NativeCollectionJobs.requestFrom(inputData) } catch (_: RuntimeException) {
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.INVALID_REQUEST.name))
        }
        setForeground(foregroundInfo(NativeCollectionProgress(0, request.maxVideos, 0, "starting")))
        val credential = try {
            SessionCredentialStore(File(applicationContext.filesDir, "secure")).load()
        } catch (_: Exception) {
            return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.AUTHENTICATION.name))
        }
        val store = MobileReportStore(File(applicationContext.filesDir, "mobile-reports"))
        val runner = NativeCollectionRunner(BilibiliNativeCollectionBackend(BilibiliApi(credential))) { report ->
            store.save(MobileReportEncoder.encode(report)).storageKey
        }
        val result = try {
            runner.run(request) { progress ->
                if (!isStopped) {
                    setProgress(workDataOf(
                        NativeCollectionJobs.PROGRESS_COMPLETED to progress.completedVideos,
                        NativeCollectionJobs.PROGRESS_PLANNED to progress.plannedVideos,
                        NativeCollectionJobs.PROGRESS_CURRENT to progress.currentIndex,
                        NativeCollectionJobs.PROGRESS_STAGE to progress.stageCode.take(48),
                        NativeCollectionJobs.PROGRESS_PERCENT to progress.percent(),
                    ))
                    setForeground(foregroundInfo(progress))
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { return Result.failure(workDataOf(NativeCollectionJobs.OUTPUT_FAILURE to NativeCollectionFailure.UNKNOWN.name)) }
        val retryable = result.failure in setOf(NativeCollectionFailure.AUTHENTICATION, NativeCollectionFailure.RATE_LIMITED, NativeCollectionFailure.NETWORK)
        val output = Data.Builder()
            .putInt(NativeCollectionJobs.PROGRESS_COMPLETED, result.completedVideos)
            .putInt(NativeCollectionJobs.PROGRESS_PLANNED, result.plannedVideos)
            .putBoolean(NativeCollectionJobs.OUTPUT_RETRYABLE, retryable)
            .apply {
                result.reportStorageKey?.let { putString(NativeCollectionJobs.OUTPUT_REPORT_STORAGE_KEY, it) }
                result.failure?.let { putString(NativeCollectionJobs.OUTPUT_FAILURE, it.name) }
            }.build()
        return if (result.failure == null && result.completedVideos == result.plannedVideos) Result.success(output)
        else Result.failure(output)
    }

    private fun foregroundInfo(progress: NativeCollectionProgress): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, "视频采集", NotificationManager.IMPORTANCE_LOW))
        }
        val text = if (progress.plannedVideos > 0) "已完成 " + progress.completedVideos + "/" + progress.plannedVideos + " 个视频" else "正在准备采集"
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("B站分析采集")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(progress.plannedVideos.coerceAtLeast(0), progress.completedVideos.coerceAtLeast(0), progress.plannedVideos <= 0)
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
