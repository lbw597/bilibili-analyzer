package com.lbw597.bilibilianalyzer

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.lbw597.bilibilianalyzer.data.remote.BilibiliApi
import com.lbw597.bilibilianalyzer.data.remote.BilibiliApiException
import com.lbw597.bilibilianalyzer.data.remote.BilibiliLoginStatus
import com.lbw597.bilibilianalyzer.data.remote.BilibiliQrLoginException
import com.lbw597.bilibilianalyzer.data.remote.BilibiliQrLogin
import com.lbw597.bilibilianalyzer.data.remote.BilibiliQrPollResult
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySummary
import com.lbw597.bilibilianalyzer.data.analytics.ReportVideoRankingAnalytics
import com.lbw597.bilibilianalyzer.data.analytics.RankedVideo
import com.lbw597.bilibilianalyzer.data.analytics.toHistorySnapshot
import com.lbw597.bilibilianalyzer.data.security.SessionCredentialStore
import com.lbw597.bilibilianalyzer.data.security.SessdataNormalizer
import com.lbw597.bilibilianalyzer.data.store.MobileReportStore
import com.lbw597.bilibilianalyzer.data.store.ReportHistoryNavigation
import com.lbw597.bilibilianalyzer.data.store.ReportHistoryQuery
import com.lbw597.bilibilianalyzer.data.store.ReportHistorySortOrder
import com.lbw597.bilibilianalyzer.data.store.buildReportHistoryNavigation
import com.lbw597.bilibilianalyzer.data.store.queryReportHistory
import com.lbw597.bilibilianalyzer.data.store.StoredMobileReport
import com.lbw597.bilibilianalyzer.data.jobs.NativeCollectionJobs
import com.lbw597.bilibilianalyzer.data.jobs.NativeCommentStrategy
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.coroutines.coroutineContext
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

internal enum class NativeCollectionMode(val wireName: String) { TIME("time"), MAXIMIZED("maximized"), FULL("full") }

private fun createBilibiliApi(session: String): BilibiliApi = BilibiliApi(
    session.takeIf { it.isNotBlank() }?.let(SessdataNormalizer::normalize),
)

private val nativeBvidPattern = Regex("^BV[A-Za-z0-9]{1,32}$")

private const val MAX_HISTORY_SUMMARY_REPORTS = 20
private const val QR_POLL_INTERVAL_MILLIS = 2_000L
private const val QR_MAX_POLL_COUNT = 300
private val COMMENT_PAGE_BUDGET_OPTIONS = listOf(20, 50, 100)

private fun createQrBitmap(contents: String): Bitmap {
    val matrix = QRCodeWriter().encode(contents, BarcodeFormat.QR_CODE, 640, 640)
    val pixels = IntArray(matrix.width * matrix.height)
    for (y in 0 until matrix.height) {
        for (x in 0 until matrix.width) {
            pixels[y * matrix.width + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
        }
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}

private fun latestHistoryRows(history: List<StoredMobileReport>): List<StoredMobileReport> =
    history.sortedByDescending {
        runCatching { OffsetDateTime.parse(it.exportedAt).toInstant() }.getOrDefault(Instant.MIN)
    }.take(MAX_HISTORY_SUMMARY_REPORTS)

class NativeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val darkTheme = isSystemInDarkTheme()
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !darkTheme
                    isAppearanceLightNavigationBars = !darkTheme
                }
            }
            MaterialTheme(colorScheme = if (darkTheme) BilibiliDarkColorScheme else BilibiliLightColorScheme) {
                Surface(Modifier.fillMaxSize()) { NativeDashboard(this) }
            }
        }
    }
}

/** Native collection, encrypted session setup, persistent report history and offline report viewer. */
@Composable
fun NativeDashboard(activity: ComponentActivity) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val credentials = remember { SessionCredentialStore(context.filesDir.resolve("secure")) }
    val reports = remember { MobileReportStore(context.filesDir.resolve("mobile-reports")) }
    val qrLogin = remember { BilibiliQrLogin() }
    var currentReport by remember { mutableStateOf<MobileReport?>(null) }
    var selectedAid by remember { mutableStateOf<String?>(null) }
    var session by remember { mutableStateOf("") }
    var loginStatus by remember { mutableStateOf("尚未检查登录") }
    var status by remember { mutableStateOf<String?>(null) }
    var collectionProgress by remember { mutableStateOf<NativeCollectionUiProgress?>(null) }
    var operationBusy by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(true) }
    var series by remember { mutableStateOf<List<WeeklySeries>>(emptyList()) }
    var selectedSeries by remember { mutableStateOf<WeeklySeries?>(null) }
    var videos by remember { mutableStateOf<List<WeeklyVideo>>(emptyList()) }
    var history by remember { mutableStateOf<List<StoredMobileReport>>(emptyList()) }
    var historySearch by remember { mutableStateOf("") }
    var historySortOrder by remember { mutableStateOf(ReportHistorySortOrder.NEWEST_FIRST) }
    var historyNavigation by remember { mutableStateOf(ReportHistoryNavigation()) }
    var qrAttempt by remember { mutableStateOf(0) }
    var qrChallenge by remember { mutableStateOf<com.lbw597.bilibilianalyzer.data.remote.BilibiliQrChallenge?>(null) }
    var qrBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var qrStatus by remember { mutableStateOf("") }
    var showWebLogin by remember { mutableStateOf(false) }
    var aidOrBvid by remember { mutableStateOf("") }
    var maxVideos by remember { mutableStateOf("5") }
    var maxCommentPagesPerSort by remember { mutableStateOf(20) }
    var mode by remember { mutableStateOf(NativeCollectionMode.MAXIMIZED) }
    var exportBytes by remember { mutableStateOf<ByteArray?>(null) }
    val jobPreferences = remember { context.getSharedPreferences("native_collection", android.content.Context.MODE_PRIVATE) }
    var activeWorkId by remember { mutableStateOf(jobPreferences.getString("active_work_id", null)) }
    val busy = operationBusy || restoring || activeWorkId != null
    val visibleHistory = remember(history, historySearch, historySortOrder) {
        queryReportHistory(history, ReportHistoryQuery(searchText = historySearch, sortOrder = historySortOrder))
    }

    suspend fun refreshHistory() {
        val rows = withContext(Dispatchers.IO) { reports.list() }
        val navigation = withContext(Dispatchers.IO) {
            buildReportHistoryNavigation(latestHistoryRows(rows)) { row ->
                try { reports.load(row.storageKey).toHistorySnapshot() }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { null }
            }
        }
        history = rows
        historyNavigation = navigation
    }

    DisposableEffect(activity, activeWorkId) {
        val parsedId = runCatching { activeWorkId?.let(UUID::fromString) }.getOrNull()
        if (parsedId == null) {
            if (activeWorkId != null) {
                jobPreferences.edit().remove("active_work_id").apply()
                activeWorkId = null
            }
            onDispose { }
        } else {
            val liveData = NativeCollectionJobs.observe(context, parsedId)
            val observer = Observer<WorkInfo?> { info ->
                if (info == null) return@Observer
                val running = info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.RUNNING ||
                    info.state == WorkInfo.State.BLOCKED
                val completed = info.progress.getInt("completed_videos", 0)
                val planned = info.progress.getInt("planned_videos", 0)
                val stage = info.progress.getString("stage_code").orEmpty()
                if (running) {
                    status = if (planned > 0) "后台采集 " + completed + "/" + planned + " 个视频" else "后台任务准备中"
                    val startedAt = info.progress.getLong(NativeCollectionJobs.PROGRESS_STARTED_AT, 0L)
                    collectionProgress = NativeCollectionUiProgress(
                        percent = info.progress.getInt(NativeCollectionJobs.PROGRESS_PERCENT, 0).coerceIn(0, 100),
                        determinate = info.progress.getBoolean(NativeCollectionJobs.PROGRESS_DETERMINATE, false),
                        completedVideos = completed,
                        plannedVideos = planned,
                        currentIndex = info.progress.getInt(NativeCollectionJobs.PROGRESS_CURRENT, 0),
                        stageCode = stage,
                        stagePercent = info.progress.getInt(NativeCollectionJobs.PROGRESS_STAGE_PERCENT, -1),
                        startedAtEpochMillis = startedAt,
                        updatedAtEpochMillis = System.currentTimeMillis(),
                    )
                }
                if (info.state.isFinished) {
                    collectionProgress = null
                    val storageKey = info.outputData.getString(NativeCollectionJobs.OUTPUT_REPORT_STORAGE_KEY)
                    scope.launch {
                        if (storageKey != null) {
                            runCatching { withContext(Dispatchers.IO) { reports.load(storageKey) } }
                                .onSuccess { currentReport = it; selectedAid = null }
                                .onFailure { status = "报告不可用：" + safeFailure(it) }
                        }
                        try { history = withContext(Dispatchers.IO) { reports.list() } }
                        catch (error: CancellationException) { throw error }
                        catch (error: Exception) { status = "报告历史不可用：" + safeFailure(error) }
                        try { refreshHistory() }
                        catch (error: CancellationException) { throw error }
                        catch (error: Exception) { status = "报告期汇总不可用：" + safeFailure(error) }
                    }
                    val failure = info.outputData.getString(NativeCollectionJobs.OUTPUT_FAILURE)
                    status = when {
                        info.state == WorkInfo.State.SUCCEEDED -> "后台采集、分析并保存完成"
                        info.state == WorkInfo.State.CANCELLED -> "后台采集已取消；已完成部分已尝试保存"
                        failure != null -> "后台任务结束：" + failure + " · 完成 " + completed + "/" + planned
                        else -> "后台任务结束：" + info.state.name
                    }
                    operationBusy = false
                    jobPreferences.edit().remove("active_work_id").apply()
                    activeWorkId = null
                }
            }
            liveData.observe(activity, observer)
            onDispose { liveData.removeObserver(observer) }
        }
    }

    val importReport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            operationBusy = true
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val input = context.contentResolver.openInputStream(uri) ?: error("无法打开所选文件")
                    input.use { stream ->
                        val output = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = stream.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > MobileReportDecoder.MAX_BYTES) throw MobileReportFormatException("文件超过 8 MiB")
                            output.write(buffer, 0, read)
                        }
                        output.toByteArray()
                    }
                }
                val stored = withContext(Dispatchers.IO) { reports.save(bytes) }
                currentReport = withContext(Dispatchers.IO) { reports.load(stored.storageKey) }
                history = withContext(Dispatchers.IO) { reports.list() }
                refreshHistory()
                selectedAid = null
                status = "报告已导入并保存到本机"
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                status = "导入失败：" + safeFailure(error)
            } finally { operationBusy = false }
        }
    }
    val createExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val payload = exportBytes
        exportBytes = null
        if (uri != null && payload != null) {
            scope.launch {
                operationBusy = true
                try {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(payload) }
                            ?: error("无法创建输出文件")
                    }
                    status = "报告 JSON 已导出"
                } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    status = "导出失败：" + safeFailure(error)
                } finally { operationBusy = false }
            }
        }
    }

    LaunchedEffect(Unit) {
        try {
            val restored = withContext(Dispatchers.IO) {
            val token = runCatching { credentials.load() }.getOrNull().orEmpty()
            val rows = runCatching { reports.list() }.getOrDefault(emptyList())
            val latest = rows.lastOrNull()?.let { row -> runCatching { reports.load(row.storageKey) }.getOrNull() }
            Triple(token, rows, latest)
        }
            session = restored.first
            history = restored.second
            currentReport = restored.third
            historyNavigation = withContext(Dispatchers.IO) {
                buildReportHistoryNavigation(latestHistoryRows(restored.second)) { row ->
                    try { reports.load(row.storageKey).toHistorySnapshot() }
                    catch (error: CancellationException) { throw error }
                    catch (_: Exception) { null }
                }
            }
        } finally { restoring = false }
    }

    LaunchedEffect(qrAttempt) {
        if (qrAttempt <= 0) return@LaunchedEffect
        val attempt = qrAttempt
        operationBusy = true
        qrStatus = "正在生成二维码…"
        qrChallenge = null
        qrBitmap = null
        var terminalResult = false
        try {
            val challenge = withContext(Dispatchers.IO) { qrLogin.start() }
            val bitmap = withContext(Dispatchers.Default) { createQrBitmap(challenge.url) }
            qrChallenge = challenge
            qrBitmap = bitmap
            qrStatus = "请使用哔哩哔哩 App 扫描二维码"
            var pollCount = 0
            while (pollCount < QR_MAX_POLL_COUNT) {
                delay(QR_POLL_INTERVAL_MILLIS)
                pollCount++
                when (val result = withContext(Dispatchers.IO) { qrLogin.poll(challenge) }) {
                    BilibiliQrPollResult.WaitingForScan -> qrStatus = "等待扫码…"
                    BilibiliQrPollResult.WaitingForConfirmation -> qrStatus = "已扫码，请在 App 中确认"
                    BilibiliQrPollResult.Expired -> {
                        terminalResult = true
                        qrStatus = "二维码已过期，请重新发起扫码"
                        break
                    }
                    is BilibiliQrPollResult.Success -> {
                        terminalResult = true
                        withContext(Dispatchers.IO) { credentials.save(result.sessdata) }
                        session = result.sessdata
                        loginStatus = "扫码登录成功，SESSDATA 已加密保存"
                        qrStatus = "登录成功"
                        break
                    }
                }
            }
            if (!terminalResult && pollCount >= QR_MAX_POLL_COUNT) {
                qrStatus = "二维码等待超时，请重新发起扫码"
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            terminalResult = true
            qrStatus = "扫码登录失败：" + safeFailure(error)
        } finally {
            qrChallenge = null
            qrBitmap = null
            if (qrAttempt == attempt) operationBusy = false
        }
    }

    BackHandler(enabled = selectedAid != null || currentReport != null) {
        if (selectedAid != null) selectedAid = null
        else { currentReport = null; status = null }
    }

    val selectedVideo = currentReport?.videos?.firstOrNull { it.aid == selectedAid }
    when {
        selectedVideo != null -> ModernVideoDetail(video = selectedVideo, onBack = { selectedAid = null })
        currentReport != null -> ModernNativeReportScreen(
            report = currentReport!!,
            busy = busy,
            status = status,
            onBack = { currentReport = null; status = null },
            onExport = {
                try {
                    exportBytes = MobileReportEncoder.encode(currentReport!!)
                    createExport.launch("mobile-report-v1.json")
                } catch (error: Throwable) {
                    status = "导出失败：" + safeFailure(error)
                }
            },
            onSelectVideo = { selectedAid = it.aid },
        )
        else -> NativeHome(
            busy = busy,
            status = status,
            collectionProgress = collectionProgress,
            session = session,
            loginStatus = loginStatus,
            series = series,
            selectedSeries = selectedSeries,
            videos = videos,
            history = history,
            visibleHistory = visibleHistory,
            historySearch = historySearch,
            historySortOrder = historySortOrder,
            aidOrBvid = aidOrBvid,
            maxVideos = maxVideos,
            mode = mode,
            maxCommentPagesPerSort = maxCommentPagesPerSort,
            activeWorkId = activeWorkId,
            historySummaries = historyNavigation.summaries,
            onSessionChanged = {
                session = it
                loginStatus = if (it.isBlank()) "输入已清空" else "SESSDATA 草稿尚未保存或验证"
            },
            onHistorySearchChanged = { historySearch = it.take(96) },
            onToggleHistorySort = {
                historySortOrder = if (historySortOrder == ReportHistorySortOrder.NEWEST_FIRST) {
                    ReportHistorySortOrder.OLDEST_FIRST
                } else ReportHistorySortOrder.NEWEST_FIRST
            },
            onSaveSession = {
                scope.launch {
                    operationBusy = true
                    try {
                        val saved = withContext(Dispatchers.IO) { runCatching { credentials.save(session) } }
                        if (saved.isFailure) {
                            loginStatus = "SESSDATA 无效或加密保存失败"
                            return@launch
                        }
                        val checked = withContext(Dispatchers.IO) {
                            runCatching { createBilibiliApi(session).checkLogin() }
                        }
                        checked.fold(
                            onSuccess = { result ->
                                when (result) {
                                    BilibiliLoginStatus.LOGGED_IN -> loginStatus = "登录有效，SESSDATA 已加密保存"
                                    BilibiliLoginStatus.LOGGED_OUT -> {
                                        val cleared = withContext(Dispatchers.IO) { runCatching { credentials.clear() } }
                                        session = ""
                                        loginStatus = if (cleared.isSuccess) {
                                            "SESSDATA 已失效，已清除本机凭证"
                                        } else {
                                            "SESSDATA 已失效，但本机凭证未能清除"
                                        }
                                    }
                                    BilibiliLoginStatus.NOT_CONFIGURED -> {
                                        loginStatus = "未检测到有效 SESSDATA，未保存登录状态"
                                    }
                                }
                            },
                            onFailure = { error ->
                                loginStatus = "SESSDATA 已加密保存，登录状态暂时无法验证（${safeFailure(error)}）"
                            },
                        )
                    } finally {
                        operationBusy = false
                    }
                }
            },
            onClearSession = {
                scope.launch {
                    operationBusy = true
                    val result = withContext(Dispatchers.IO) { runCatching { credentials.clear() } }
                    operationBusy = false
                    if (result.isSuccess) { session = ""; loginStatus = "已退出并清除本机 SESSDATA" }
                    else loginStatus = "无法清除本机凭证"
                }
            },
            onCheckLogin = {
                scope.launch {
                    operationBusy = true
                    val result = withContext(Dispatchers.IO) { runCatching { createBilibiliApi(session).checkLogin() } }
                    operationBusy = false
                    loginStatus = result.fold({ loginLabel(it) }, { safeFailure(it) })
                }
            },
            onStartQrLogin = {
                if (!busy) {
                    operationBusy = true
                    qrAttempt++
                }
            },
            onStartWebLogin = {
                if (!busy) showWebLogin = true
            },
            onCommentPagesPerSortChanged = { maxCommentPagesPerSort = it },
            onFetchSeries = {
                scope.launch {
                    operationBusy = true
                    status = "正在读取每周必看…"
                    try {
                        val result = withContext(Dispatchers.IO) { createBilibiliApi(session).fetchWeeklySeries() }
                        series = result
                        val latest = result.maxByOrNull { it.number }
                        selectedSeries = latest
                        videos = if (latest == null) emptyList() else withContext(Dispatchers.IO) {
                            createBilibiliApi(session).fetchWeeklyVideos(latest.number)
                        }
                        status = "已读取 " + result.size + " 期"
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        status = safeFailure(error)
                    } finally { operationBusy = false }
                }
            },
            onSelectSeries = { chosen ->
                scope.launch {
                    operationBusy = true
                    selectedSeries = chosen
                    try {
                        videos = withContext(Dispatchers.IO) { createBilibiliApi(session).fetchWeeklyVideos(chosen.number) }
                        status = "第 " + chosen.number + " 期：" + videos.size + " 个视频"
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        status = safeFailure(error)
                    } finally { operationBusy = false }
                }
            },
            onAidOrBvidChanged = { aidOrBvid = it.take(40) },
            onLoadVideo = {
                scope.launch {
                    val raw = aidOrBvid.trim()
                    if (raw.isEmpty()) { status = "请输入视频 aid 或 BV 号"; return@launch }
                    val bvid = raw.takeIf { it.startsWith("BV", true) }?.let { "BV" + it.drop(2) }
                    val aid = if (bvid == null) raw.toLongOrNull()?.takeIf { it > 0 } else null
                    if (bvid != null && !nativeBvidPattern.matches(bvid)) {
                        status = "BV 号格式无效"
                        return@launch
                    }
                    if (bvid == null && aid == null) {
                        status = "aid 格式无效"
                        return@launch
                    }
                    operationBusy = true
                    try {
                        val detail = withContext(Dispatchers.IO) {
                            val api = createBilibiliApi(session)
                            when {
                                bvid != null -> api.fetchVideoDetails(bvid = bvid)
                                aid != null -> api.fetchVideoDetails(aid = aid)
                                else -> error("aid 格式无效")
                            }
                        }
                        videos = listOf(WeeklyVideo(
                            detail.aid, detail.bvid, detail.pages.firstOrNull()?.cid ?: 0, detail.title,
                            detail.ownerName, detail.ownerMid, detail.views, detail.danmaku, detail.replies,
                            detail.favorites, detail.coins, detail.shares, detail.likes, detail.durationSeconds,
                            detail.coverUrl, detail.publishedAtEpochSeconds,
                        ))
                        selectedSeries = null
                        maxVideos = "1"
                        status = "已载入指定视频"
                    } catch (error: Throwable) {
                        if (error is CancellationException) throw error
                        status = safeFailure(error)
                    } finally { operationBusy = false }
                }
            },
            onModeChanged = { mode = it },
            onMaxVideosChanged = { maxVideos = it.filter(Char::isDigit).take(3) },
            onCollect = {
                if (videos.isEmpty()) { status = "请先载入周榜或指定视频"; return@NativeHome }
                val requested = maxVideos.toIntOrNull()
                if (requested == null || requested !in 1..200) {
                    status = "最多视频数必须是 1–200 的整数"
                    return@NativeHome
                }
                try {
                    val directAid = if (selectedSeries == null && videos.size == 1) videos.single().aid else null
                    val id = NativeCollectionJobs.schedule(
                        context = context,
                        seriesNumber = selectedSeries?.number,
                        maxVideos = requested,
                        strategy = NativeCommentStrategy.valueOf(mode.name),
                        directAid = directAid,
                        maxCommentPagesPerSort = maxCommentPagesPerSort,
                    )
                    activeWorkId = id.toString()
                    jobPreferences.edit().putString("active_work_id", id.toString()).apply()
                    operationBusy = true
                    status = "后台采集已排队；任务状态会在重启后恢复"
                } catch (error: Throwable) { status = "无法启动后台采集：" + safeFailure(error) }
            },
            onCancelCollection = {
                activeWorkId?.let { raw -> runCatching { UUID.fromString(raw) }.getOrNull()?.let { NativeCollectionJobs.cancel(context, it) } }
            },
            onOpenHistory = { entry ->
                scope.launch {
                    operationBusy = true
                    try { currentReport = withContext(Dispatchers.IO) { reports.load(entry.storageKey) }; status = "从本机报告库打开" }
                    catch (error: Throwable) { status = safeFailure(error) }
                    finally { operationBusy = false }
                }
            },
            onOpenHistorySummary = { summary ->
                val storageKey = historyNavigation.storageKeysByGroup[summary.groupKey]
                if (storageKey != null) {
                    scope.launch {
                        operationBusy = true
                        try {
                            currentReport = withContext(Dispatchers.IO) { reports.load(storageKey) }
                            status = "已打开最近报告"
                        } catch (error: Throwable) {
                            if (error is CancellationException) throw error
                            status = "无法打开报告：" + safeFailure(error)
                        } finally { operationBusy = false }
                    }
                }
            },
            onDeleteHistory = { entry ->
                scope.launch {
                    operationBusy = true
                    try {
                        withContext(Dispatchers.IO) { reports.delete(entry.storageKey) }
                        history = withContext(Dispatchers.IO) { reports.list() }
                        refreshHistory()
                        status = "本机报告已删除"
                    } catch (error: Throwable) { status = safeFailure(error) }
                    finally { operationBusy = false }
                }
            },
            onImport = { importReport.launch(arrayOf("application/json")) },
        )
    }

    if (qrAttempt > 0) {
        AlertDialog(
            onDismissRequest = {
                operationBusy = false
                qrAttempt = 0
                qrStatus = ""
            },
            title = { Text("哔哩哔哩扫码登录") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    qrBitmap?.let { bitmap ->
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "哔哩哔哩扫码登录二维码",
                            modifier = Modifier.size(240.dp),
                        )
                    } ?: CircularProgressIndicator()
                    Text(qrStatus.ifBlank { "正在准备二维码" })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    operationBusy = false
                    qrAttempt = 0
                    qrStatus = ""
                }) { Text("关闭") }
            },
            dismissButton = {
                if (!busy && qrChallenge == null && qrBitmap == null && qrStatus.isNotBlank()) {
                    TextButton(onClick = {
                        operationBusy = true
                        qrAttempt++
                    }) { Text("重新生成") }
                }
            },
        )
    }

    if (showWebLogin) {
        BilibiliPassportLoginDialog(
            onDismissRequest = { showWebLogin = false },
            onVerifySession = { candidate ->
                operationBusy = true
                var credentialSaved = false
                try {
                    withContext(Dispatchers.IO) { credentials.save(candidate) }
                    credentialSaved = true
                    val checked = withContext(Dispatchers.IO) { createBilibiliApi(candidate).checkLogin() }
                    if (checked == BilibiliLoginStatus.LOGGED_IN) {
                        session = candidate
                        loginStatus = "网页登录成功，登录状态已通过 B 站验证"
                        showWebLogin = false
                        PassportLoginVerification.VERIFIED
                    } else {
                        withContext(Dispatchers.IO) { credentials.clear() }
                        session = ""
                        loginStatus = loginLabel(checked)
                        PassportLoginVerification.REJECTED
                    }
                } catch (error: Throwable) {
                    if (error is CancellationException) {
                        if (credentialSaved) {
                            withContext(NonCancellable + Dispatchers.IO) { runCatching { credentials.clear() } }
                            session = ""
                        }
                        throw error
                    }
                    if (credentialSaved) session = candidate
                    loginStatus = if (credentialSaved) {
                        "会话已加密保存，但在线验证失败：" + safeFailure(error)
                    } else {
                        "无法安全保存网页登录会话：" + safeFailure(error)
                    }
                    if (credentialSaved) PassportLoginVerification.UNAVAILABLE else PassportLoginVerification.SAVE_FAILED
                } finally {
                    operationBusy = false
                }
            },
        )
    }
}

internal enum class NativeHomeDestination { ANALYSIS, REPORTS }
internal enum class NativeAnalysisSource { WEEKLY, VIDEO }

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun NativeHome(
    busy: Boolean,
    status: String?,
    collectionProgress: NativeCollectionUiProgress?,
    session: String,
    loginStatus: String,
    series: List<WeeklySeries>,
    selectedSeries: WeeklySeries?,
    videos: List<WeeklyVideo>,
    history: List<StoredMobileReport>,
    visibleHistory: List<StoredMobileReport>,
    historySearch: String,
    historySortOrder: ReportHistorySortOrder,
    historySummaries: List<ReportHistorySummary>,
    aidOrBvid: String,
    maxVideos: String,
    mode: NativeCollectionMode,
    maxCommentPagesPerSort: Int,
    activeWorkId: String?,
    onSessionChanged: (String) -> Unit,
    onHistorySearchChanged: (String) -> Unit,
    onToggleHistorySort: () -> Unit,
    onSaveSession: () -> Unit,
    onClearSession: () -> Unit,
    onCheckLogin: () -> Unit,
    onStartQrLogin: () -> Unit,
    onStartWebLogin: () -> Unit,
    onCommentPagesPerSortChanged: (Int) -> Unit,
    onFetchSeries: () -> Unit,
    onSelectSeries: (WeeklySeries) -> Unit,
    onAidOrBvidChanged: (String) -> Unit,
    onLoadVideo: () -> Unit,
    onModeChanged: (NativeCollectionMode) -> Unit,
    onMaxVideosChanged: (String) -> Unit,
    onCollect: () -> Unit,
    onCancelCollection: () -> Unit,
    onOpenHistory: (StoredMobileReport) -> Unit,
    onOpenHistorySummary: (ReportHistorySummary) -> Unit,
    onDeleteHistory: (StoredMobileReport) -> Unit,
    onImport: () -> Unit,
) {
    var destination by remember { mutableStateOf(NativeHomeDestination.ANALYSIS) }
    var source by remember { mutableStateOf(NativeAnalysisSource.WEEKLY) }
    var settingsExpanded by remember { mutableStateOf(false) }
    var advancedLoginSettingsOpen by remember { mutableStateOf(false) }
    var manualSessionExpanded by remember { mutableStateOf(false) }
    var seriesPickerOpen by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<StoredMobileReport?>(null) }
    var expandedHistoryMenu by remember { mutableStateOf<String?>(null) }
    val plannedVideos = maxVideos.toIntOrNull()?.coerceIn(1, 200) ?: videos.size.coerceAtLeast(1)

    NativeHomeContent(
        destination = destination,
        onDestinationChanged = { destination = it },
        source = source,
        onSourceChanged = { source = it },
        busy = busy,
        status = status,
        collectionProgress = collectionProgress,
        session = session,
        onManageAccount = { advancedLoginSettingsOpen = true },
        series = series,
        selectedSeries = selectedSeries,
        videos = videos,
        history = history,
        visibleHistory = visibleHistory,
        historySearch = historySearch,
        historySortOrder = historySortOrder,
        historySummaries = historySummaries,
        aidOrBvid = aidOrBvid,
        onAidOrBvidChanged = onAidOrBvidChanged,
        maxVideos = maxVideos,
        onMaxVideosChanged = onMaxVideosChanged,
        mode = mode,
        onModeChanged = onModeChanged,
        pageBudget = maxCommentPagesPerSort,
        onPageBudgetChanged = onCommentPagesPerSortChanged,
        activeWorkId = activeWorkId,
        onFetchSeries = onFetchSeries,
        onChooseSeries = { seriesPickerOpen = true },
        onLoadVideo = onLoadVideo,
        onCollect = onCollect,
        onCancelCollection = onCancelCollection,
        onHistorySearchChanged = onHistorySearchChanged,
        onToggleHistorySort = onToggleHistorySort,
        onImport = onImport,
        onOpenHistory = onOpenHistory,
        onOpenHistorySummary = onOpenHistorySummary,
        onDeleteHistory = { deleteTarget = it },
    )

    if (seriesPickerOpen) {
        ModalBottomSheet(onDismissRequest = { seriesPickerOpen = false }) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择每周必看期号", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("选择期号后，视频列表会更新。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(series, key = { "picker-" + it.number }) { item ->
                        TextButton(
                            onClick = { seriesPickerOpen = false; source = NativeAnalysisSource.WEEKLY; onSelectSeries(item) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) {
                            Text(
                                "第 ${item.number} 期 · ${item.name.ifBlank { item.subject }}",
                                modifier = Modifier.fillMaxWidth(),
                                fontWeight = if (item.number == selectedSeries?.number) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 2,
                            )
                        }
                    }
                }
            }
        }
    }

    if (advancedLoginSettingsOpen) {
        ModalBottomSheet(
            onDismissRequest = { advancedLoginSettingsOpen = false; manualSessionExpanded = false },
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 680.dp).verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("登录 B 站", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text("扫码适合手机；也可以打开网页登录。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { advancedLoginSettingsOpen = false; manualSessionExpanded = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("关闭") }
                }
                Surface(color = if (session.isBlank()) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            when {
                                loginStatus.contains("登录有效") -> "登录有效 · 会话已保存"
                                session.isBlank() -> "尚未配置会话"
                                else -> "SESSDATA 已输入，尚未确认有效"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(loginStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Button(
                    onClick = { advancedLoginSettingsOpen = false; manualSessionExpanded = false; onStartQrLogin() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    shape = RoundedCornerShape(15.dp),
                ) { Text("扫码登录") }
                OutlinedButton(
                    onClick = { advancedLoginSettingsOpen = false; manualSessionExpanded = false; onStartWebLogin() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
                    shape = RoundedCornerShape(15.dp),
                ) { Text("网页登录") }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(
                    onClick = { manualSessionExpanded = !manualSessionExpanded },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (manualSessionExpanded) "收起手动设置" else "已有 SESSDATA？手动设置") }
                if (manualSessionExpanded) {
                    Text("会话会加密保存在本机；粘贴后可先检查登录状态。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = session,
                        onValueChange = onSessionChanged,
                        label = { Text("B 站 SESSDATA") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onCheckLogin, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(13.dp)) { Text("检查") }
                        Button(onClick = onSaveSession, enabled = !busy, modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(13.dp)) { Text("加密保存") }
                    }
                }
                if (session.isNotBlank()) {
                    TextButton(
                        onClick = { onClearSession(); advancedLoginSettingsOpen = false; manualSessionExpanded = false },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) { Text("退出并清除本机凭证") }
                }
            }
        }
    }

    deleteTarget?.let { entry ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除这份报告？") },
            text = { Text("“${entry.seriesName.ifBlank { entry.reportId }}”将从本机报告库移除。") },
            confirmButton = {
                TextButton(
                    onClick = { deleteTarget = null; onDeleteHistory(entry) },
                    enabled = !busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text("保留") }
            },
        )
    }
}

@Composable
private fun NativeReportScreen(
    report: MobileReport,
    busy: Boolean,
    status: String?,
    onBack: () -> Unit,
    onExport: () -> Unit,
    onSelectVideo: (MobileVideo) -> Unit,
) {
    val rankings = remember(report.videos) { ReportVideoRankingAnalytics.rank(report.videos) }
    val taskLabel = when (report.collectorStatus) {
        "complete" -> "任务完成"
        "partial" -> "任务部分完成"
        else -> "任务状态未知"
    }
    val taskProgress = if (report.completedVideos != null && report.plannedVideos != null) {
        " · 视频任务 ${report.completedVideos}/${report.plannedVideos}"
    } else ""
    val completeSamples = report.videos.count { it.collectionCompleteness == "complete" }
    val partialSamples = report.videos.count { it.collectionCompleteness == "partial" }
    val unknownSamples = report.videos.size - completeSamples - partialSamples
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
            Button(onClick = onExport, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("导出 JSON") }
        }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(report.seriesName.ifBlank { "分析报告" }, style = MaterialTheme.typography.headlineSmall)
                Text(taskLabel + taskProgress)
                Text(report.reportId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("视频 " + report.summary.videos + " · 播放 " + report.summary.views + " · 评论样本 " + report.summary.comments + " · 弹幕 " + report.summary.danmaku)
                Text("评论范围：已到接口末页 $completeSamples · 部分采样 $partialSamples · 覆盖未知 $unknownSamples")
                Text("任务状态按视频处理进度统计；评论采集范围见各视频。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                status?.let { Text(it) }
            }
            if (report.videos.isNotEmpty()) {
                item { Text("视频对比排行", style = MaterialTheme.typography.titleMedium) }
                item {
                    VideoRankingCard("播放量", rankings.views, { it.toString() }) { aid ->
                        report.videos.firstOrNull { it.aid == aid }?.let(onSelectVideo)
                    }
                }
                item {
                    VideoRankingCard("评论数", rankings.comments, { it.toString() }) { aid ->
                        report.videos.firstOrNull { it.aid == aid }?.let(onSelectVideo)
                    }
                }
                item {
                    VideoRankingCard("弹幕数", rankings.danmaku, { it.toString() }) { aid ->
                        report.videos.firstOrNull { it.aid == aid }?.let(onSelectVideo)
                    }
                }
                item {
                    VideoRankingCard("负面占比（已分类评论）", rankings.negativeRate, { value ->
                        value?.let { ((it * 1000).toInt() / 10.0).toString() + "%" } ?: "不可用/无分类"
                    }) { aid ->
                        report.videos.firstOrNull { it.aid == aid }?.let(onSelectVideo)
                    }
                }
            }
            items(report.videos, key = { it.aid }) { video ->
                Card(Modifier.fillMaxWidth().clickable { onSelectVideo(video) }) {
                    Column(Modifier.padding(12.dp)) {
                        Text(video.title, fontWeight = FontWeight.SemiBold)
                        Text("评论样本 " + video.metrics.comments + " · 弹幕 " + video.metrics.danmaku)
                        Text(commentCollectionLabel(video), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> VideoRankingCard(
    title: String,
    rows: List<RankedVideo<T>>,
    formatValue: (T) -> String,
    onSelectAid: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            rows.forEachIndexed { index, row ->
                Column(Modifier.fillMaxWidth().clickable { onSelectAid(row.aid) }.padding(vertical = 4.dp)) {
                    Text((index + 1).toString() + ") " + row.title, fontWeight = FontWeight.SemiBold)
                    Text("aid " + row.aid + " · " + formatValue(row.value))
                }
            }
        }
    }
}

@Composable
private fun VideoDetail(video: MobileVideo, onBack: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
        Button(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回报告") }
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(video.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("UP：" + video.ownerName.ifBlank { "未知" })
                Text("评论采集：" + commentCollectionLabel(video))
                video.reportedTotal?.let { Text("接口报告评论总数：" + it) }
                Text("播放 " + video.metrics.views + " · 评论样本 " + video.metrics.comments + " · 已采集回复 " + video.metrics.subReplies)
                Text("弹幕 " + video.metrics.danmaku + " · " + video.metrics.danmakuDensityPerMinute + " 条/分钟")
                Text("情感（" + video.sentiment.method + "）：正 " + video.sentiment.positive + " · 中 " + video.sentiment.neutral + " · 负 " + video.sentiment.negative)
                Text("情感分析覆盖 " + (video.sentiment.coverage * 100).toInt() + "% · 未处理 " + video.sentiment.unprocessed)
                video.bilibiliUrl?.let { url -> Button(onClick = { openVideo(context, url) }) { Text("在 Bilibili 打开") } }
            }
            item {
                VideoInsightsSection(
                    insights = video.insights,
                    totalDanmaku = video.metrics.danmaku,
                    totalComments = video.metrics.comments,
                )
            }
            items(video.topComments) { quote ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(quote.text)
                        Text("赞 " + quote.likes + " · 回复 " + quote.replies)
                    }
                }
            }
            items(video.peaks) { peak ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(peak.second.toString() + " 秒 · " + peak.densityPerSixSeconds + " 条/6 秒")
                        peak.samples.forEach { Text(it) }
                    }
                }
            }
        }
    }
}

private fun commentCollectionLabel(video: MobileVideo): String {
    val strategy = when (video.collectionStrategy) {
        "time" -> "时间采样"
        "maximized" -> "综合采样"
        "full" -> "完整遍历"
        else -> "方式未知"
    }
    val completeness = when (video.collectionCompleteness) {
        "complete" -> "已到接口末页"
        "partial" -> "部分采样"
        else -> "覆盖未知"
    }
    return "$strategy · $completeness"
}

private fun openVideo(context: android.content.Context, url: String) {
    if (!url.startsWith("https://www.bilibili.com/video/BV")) return
    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    catch (_: ActivityNotFoundException) { }
}

private fun safeFailure(error: Throwable): String = when (error) {
    is BilibiliApiException -> error.kind.name
    is BilibiliQrLoginException -> error.kind.name
    else -> error::class.simpleName ?: "操作失败"
}

private fun loginLabel(status: BilibiliLoginStatus): String = when (status) {
    BilibiliLoginStatus.NOT_CONFIGURED -> "未设置 SESSDATA"
    BilibiliLoginStatus.LOGGED_IN -> "登录有效"
    BilibiliLoginStatus.LOGGED_OUT -> "SESSDATA 已失效或未登录"
}
