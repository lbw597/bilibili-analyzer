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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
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

private enum class NativeCollectionMode(val wireName: String) { TIME("time"), MAXIMIZED("maximized"), FULL("full") }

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
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        setContent {
            MaterialTheme(colorScheme = BilibiliAnalyzerColors) {
                Surface(Modifier.fillMaxSize()) { NativeDashboard(this) }
            }
        }
    }
}

private val BilibiliAnalyzerColors = lightColorScheme(
    primary = ComposeColor(0xFFC12F53),
    onPrimary = ComposeColor.White,
    primaryContainer = ComposeColor(0xFFFFDCE5),
    onPrimaryContainer = ComposeColor(0xFF49111F),
    secondary = ComposeColor(0xFF51616B),
    onSecondary = ComposeColor.White,
    background = ComposeColor(0xFFFFFBFC),
    surface = ComposeColor(0xFFFFFBFC),
    surfaceVariant = ComposeColor(0xFFF3E9EC),
    onSurfaceVariant = ComposeColor(0xFF51454A),
)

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
                if (running) status = if (planned > 0) "后台采集 " + completed + "/" + planned + " · " + stage else "后台任务准备中"
                if (info.state.isFinished) {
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
        selectedVideo != null -> VideoDetail(video = selectedVideo, onBack = { selectedAid = null })
        currentReport != null -> NativeReportScreen(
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
            onSessionChanged = { session = it },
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

private enum class NativeHomeDestination { ANALYSIS, REPORTS }
private enum class NativeAnalysisSource { WEEKLY, VIDEO }

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun NativeHome(
    busy: Boolean,
    status: String?,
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
    var seriesPickerOpen by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<StoredMobileReport?>(null) }
    var expandedHistoryMenu by remember { mutableStateOf<String?>(null) }
    val plannedVideos = maxVideos.toIntOrNull()?.coerceIn(1, 200) ?: videos.size.coerceAtLeast(1)

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = destination == NativeHomeDestination.ANALYSIS,
                    onClick = { destination = NativeHomeDestination.ANALYSIS },
                    icon = {},
                    label = { Text("分析") },
                )
                NavigationBarItem(
                    selected = destination == NativeHomeDestination.REPORTS,
                    onClick = { destination = NativeHomeDestination.REPORTS },
                    icon = {},
                    label = { Text("报告") },
                )
            }
        },
    ) { scaffoldPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                top = scaffoldPadding.calculateTopPadding() + 12.dp,
                end = 16.dp,
                bottom = scaffoldPadding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "home-header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        if (destination == NativeHomeDestination.ANALYSIS) "开始分析" else "本机报告",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text("B站每周必看与视频评论、弹幕分析", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 64.dp)
                            .clickable(enabled = !busy) { advancedLoginSettingsOpen = true },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(if (session.isBlank()) "账号：尚未登录" else "账号：已配置会话", fontWeight = FontWeight.SemiBold)
                                Text(loginStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = { advancedLoginSettingsOpen = true }, enabled = !busy) {
                                Text("管理")
                            }
                        }
                    }
                    if (activeWorkId != null || (busy && status != null)) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text(if (activeWorkId != null) "分析任务进行中" else "正在处理", fontWeight = FontWeight.SemiBold)
                                    if (activeWorkId != null) {
                                        TextButton(onClick = onCancelCollection, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消任务") }
                                    }
                                }
                                if (activeWorkId != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                                status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            }
                        }
                    } else if (busy) {
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                            Text("正在准备…")
                        }
                    } else if (!status.isNullOrBlank()) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(
                                Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text("最近操作", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(status.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }

            if (destination == NativeHomeDestination.ANALYSIS) {
                item(key = "analysis-source") {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text("1 · 选择分析来源", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                SegmentedButton(
                                    selected = source == NativeAnalysisSource.WEEKLY,
                                    onClick = { source = NativeAnalysisSource.WEEKLY },
                                    shape = SegmentedButtonDefaults.itemShape(0, 2),
                                    enabled = !busy,
                                ) { Text("每周必看") }
                                SegmentedButton(
                                    selected = source == NativeAnalysisSource.VIDEO,
                                    onClick = { source = NativeAnalysisSource.VIDEO },
                                    shape = SegmentedButtonDefaults.itemShape(1, 2),
                                    enabled = !busy,
                                ) { Text("指定视频") }
                            }
                            if (source == NativeAnalysisSource.WEEKLY) {
                                if (series.isEmpty()) {
                                    Text("读取最新一期榜单，再选择要分析的视频。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Button(
                                        onClick = onFetchSeries,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) { Text("读取每周必看") }
                                } else {
                                    OutlinedButton(
                                        onClick = { seriesPickerOpen = true },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) {
                                        Text("${selectedSeries?.let { "第 ${it.number} 期" } ?: "选择期号"} · 更换期号")
                                    }
                                }
                            } else {
                                OutlinedTextField(
                                    value = aidOrBvid,
                                    onValueChange = onAidOrBvidChanged,
                                    label = { Text("视频 aid 或 BV 号") },
                                    singleLine = true,
                                    enabled = !busy,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(
                                    onClick = onLoadVideo,
                                    enabled = !busy && aidOrBvid.isNotBlank(),
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("载入视频") }
                            }
                        }
                    }
                }

                item(key = "analysis-preview") {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text("2 · 视频预览", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text("${videos.size} 个", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (videos.isEmpty()) {
                                Text("先读取周榜或载入指定视频，视频列表会显示在这里。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                val shownVideos = videos.take(3)
                                shownVideos.forEach { item ->
                                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                        Text(item.title, fontWeight = FontWeight.Medium, maxLines = 2)
                                        Text("UP：${item.ownerName} · 播放 ${item.views} · 评论 ${item.replies}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                if (videos.size > shownVideos.size) {
                                    Text("其余 ${videos.size - shownVideos.size} 个视频将一并按上限采集。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }

                item(key = "analysis-settings") {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = !busy) {
                                    settingsExpanded = !settingsExpanded
                                },
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("3 · 采集设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    if (!settingsExpanded) {
                                        val modeSummary = when (mode) {
                                            NativeCollectionMode.TIME -> "按时间"
                                            NativeCollectionMode.MAXIMIZED -> "综合采样"
                                            NativeCollectionMode.FULL -> "完整采集"
                                        }
                                        val pageSummary = if (mode == NativeCollectionMode.FULL) {
                                            "每视频最多 20,000 条"
                                        } else {
                                            "每排序 ${maxCommentPagesPerSort} 页"
                                        }
                                        Text("$modeSummary · $pageSummary · 最多 $maxVideos 个视频", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text(if (settingsExpanded) "收起" else "展开", color = MaterialTheme.colorScheme.primary)
                            }
                            if (settingsExpanded) {
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Text("采集方式", style = MaterialTheme.typography.titleSmall)
                                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                        NativeCollectionMode.entries.forEachIndexed { index, candidate ->
                                            val label = when (candidate) {
                                                NativeCollectionMode.TIME -> "按时间"
                                                NativeCollectionMode.MAXIMIZED -> "综合采样"
                                                NativeCollectionMode.FULL -> "完整采集"
                                            }
                                            SegmentedButton(
                                                selected = mode == candidate,
                                                onClick = { onModeChanged(candidate) },
                                                shape = SegmentedButtonDefaults.itemShape(index, NativeCollectionMode.entries.size),
                                                enabled = !busy,
                                            ) { Text(label, maxLines = 1) }
                                        }
                                    }
                                    Text(
                                        when (mode) {
                                            NativeCollectionMode.TIME -> "按时间顺序采样单个排序；20 页约 1.3 分钟/视频，网络耗时另计。"
                                            NativeCollectionMode.MAXIMIZED -> "综合新旧与热度排序；20 页约 2.5 分钟/视频，网络耗时另计。"
                                            NativeCollectionMode.FULL -> "尽可能完整地采集可访问评论，耗时较长；每视频最多保留 20,000 条。"
                                        },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (mode != NativeCollectionMode.FULL) {
                                        Text("每个排序最多评论页数", style = MaterialTheme.typography.titleSmall)
                                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                            COMMENT_PAGE_BUDGET_OPTIONS.forEachIndexed { index, pageCount ->
                                                SegmentedButton(
                                                    selected = maxCommentPagesPerSort == pageCount,
                                                    onClick = { onCommentPagesPerSortChanged(pageCount) },
                                                    shape = SegmentedButtonDefaults.itemShape(index, COMMENT_PAGE_BUDGET_OPTIONS.size),
                                                    enabled = !busy,
                                                ) { Text("${pageCount}页") }
                                            }
                                        }
                                        Text("页数越多，采样覆盖更广、采集时间也更长；报告会注明采集范围。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    OutlinedTextField(
                                        value = maxVideos,
                                        onValueChange = onMaxVideosChanged,
                                        label = { Text("最多分析视频数（1–200）") },
                                        enabled = !busy,
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }
                }

                item(key = "analysis-primary-action") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onCollect,
                            enabled = !busy && videos.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        ) {
                            Text(if (videos.isEmpty()) "先选择视频" else "开始分析 ${minOf(videos.size, plannedVideos)} 个视频")
                        }
                        if (status != null && activeWorkId == null && !busy) {
                            Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            } else {
                item(key = "report-actions") {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("报告与历史", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text("报告保存在本机，可随时打开或导入 JSON。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedButton(
                                onClick = onImport,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) { Text("导入报告 JSON") }
                        }
                    }
                }
                item(key = "report-trends") {
                    Text("跨期对比", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    IssueComparisonSection(historySummaries)
                }
                item(key = "report-history-heading") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("报告历史 · ${history.size}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        TextButton(
                            onClick = onToggleHistorySort,
                            enabled = !busy,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) { Text(if (historySortOrder == ReportHistorySortOrder.NEWEST_FIRST) "最新优先" else "最早优先") }
                    }
                }
                item(key = "report-history-search") {
                    OutlinedTextField(
                        value = historySearch,
                        onValueChange = onHistorySearchChanged,
                        label = { Text("搜索期名、报告 ID 或状态") },
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (history.isEmpty()) {
                    item(key = "report-empty") {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("还没有本机报告", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("完成一次分析后，报告会自动保存到这里。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                TextButton(onClick = { destination = NativeHomeDestination.ANALYSIS }, modifier = Modifier.heightIn(min = 48.dp)) { Text("开始分析") }
                            }
                        }
                    }
                } else if (visibleHistory.isEmpty()) {
                    item(key = "report-no-match") { Text("没有匹配的报告。", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                items(visibleHistory, key = { "report-" + it.storageKey }) { entry ->
                    Box {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !busy) { onOpenHistory(entry) },
                        ) {
                            Column(Modifier.fillMaxWidth().padding(start = 16.dp, top = 14.dp, end = 64.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(entry.seriesName.ifBlank { entry.reportId }, fontWeight = FontWeight.SemiBold, maxLines = 2)
                                Text("视频 ${entry.summary.videos} · 评论 ${entry.summary.comments} · ${entry.collectorStatus}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(entry.exportedAt, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        TextButton(
                            onClick = { expandedHistoryMenu = entry.storageKey },
                            enabled = !busy,
                            modifier = Modifier.align(Alignment.TopEnd).heightIn(min = 48.dp),
                        ) { Text("更多") }
                        DropdownMenu(
                            expanded = expandedHistoryMenu == entry.storageKey,
                            onDismissRequest = { expandedHistoryMenu = null },
                        ) {
                            DropdownMenuItem(
                                text = { Text("删除报告") },
                                onClick = { expandedHistoryMenu = null; deleteTarget = entry },
                            )
                        }
                    }
                }
                if (historySummaries.isNotEmpty()) {
                    item(key = "report-period-heading") { Text("按期汇总", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold) }
                    items(historySummaries, key = { "summary-" + it.groupKey }) { summary ->
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 72.dp)
                                .clickable(enabled = !busy) { onOpenHistorySummary(summary) },
                        ) {
                            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(summary.seriesName.ifBlank { summary.groupKey }, fontWeight = FontWeight.SemiBold)
                                Text("${summary.reportCount} 份报告 · ${summary.totalVideos} 个视频 · ${summary.totalComments} 条评论 · ${summary.totalDanmaku} 条弹幕")
                                Text("情感：正 ${summary.positive} · 中 ${summary.neutral} · 负 ${summary.negative}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("点按打开最近报告", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }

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
        AlertDialog(
            onDismissRequest = { advancedLoginSettingsOpen = false },
            title = { Text("B站账号") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(loginStatus, style = MaterialTheme.typography.bodyMedium)
                    Button(
                        onClick = { advancedLoginSettingsOpen = false; onStartWebLogin() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("网页登录") }
                    OutlinedButton(
                        onClick = { advancedLoginSettingsOpen = false; onStartQrLogin() },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("扫码登录") }
                    HorizontalDivider()
                    Text("已有 SESSDATA 时可手动设置；内容会加密保存在本机。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = session,
                        onValueChange = onSessionChanged,
                        label = { Text("B站 SESSDATA") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = onCheckLogin, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("检查登录状态") }
                }
            },
            confirmButton = {
                TextButton(onClick = onSaveSession, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("加密保存") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onClearSession, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("退出") }
                    TextButton(onClick = { advancedLoginSettingsOpen = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text("关闭") }
                }
            },
        )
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
