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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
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
        setContent {
            MaterialTheme {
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
                    val result = withContext(Dispatchers.IO) { runCatching { credentials.save(session) } }
                    operationBusy = false
                    loginStatus = if (result.isSuccess) "SESSDATA 已加密保存" else "SESSDATA 无效或保存失败"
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
                    operationBusy = true
                    try {
                        val detail = withContext(Dispatchers.IO) {
                            val api = createBilibiliApi(session)
                            if (raw.startsWith("BV", true)) {
                                val bvid = "BV" + raw.drop(2)
                                require(nativeBvidPattern.matches(bvid)) { "BV 号格式无效" }
                                api.fetchVideoDetails(bvid = bvid)
                            } else {
                                val aid = raw.toLongOrNull()?.takeIf { it > 0 } ?: error("aid 格式无效")
                                api.fetchVideoDetails(aid = aid)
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

@Composable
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
    var advancedLoginSettingsOpen by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        item {
            Text("B站每周必看分析器", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Android 原生采集、分析、报告库")
            Button(
                onClick = onStartWebLogin,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("网页登录", maxLines = 1) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onStartQrLogin, enabled = !busy, modifier = Modifier.weight(1f)) {
                    Text("扫码登录（备用）", maxLines = 1)
                }
                TextButton(onClick = { advancedLoginSettingsOpen = true }, enabled = !busy) {
                    Text("高级设置")
                }
            }
            Text(loginStatus, style = MaterialTheme.typography.bodyMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onFetchSeries, enabled = !busy) { Text("读取每周必看") }
                Button(onClick = onImport, enabled = !busy) { Text("导入报告 JSON") }
            }
            OutlinedTextField(
                value = aidOrBvid,
                onValueChange = onAidOrBvidChanged,
                label = { Text("指定视频 aid / BV号") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(onClick = onLoadVideo, enabled = !busy) { Text("载入指定视频") }
            status?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
            if (busy) CircularProgressIndicator()
        }
        if (series.isNotEmpty()) {
            item { Text("选择期号", style = MaterialTheme.typography.titleMedium) }
            items(series.take(20), key = { "series-" + it.number }) { item ->
                Card(Modifier.fillMaxWidth().clickable { onSelectSeries(item) }) {
                    Text(
                        "第 " + item.number + " 期 · " + (item.name.ifBlank { item.subject }),
                        Modifier.padding(12.dp),
                        fontWeight = if (item.number == selectedSeries?.number) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
        if (activeWorkId != null) {
            item { Button(onClick = onCancelCollection) { Text("取消后台任务") } }
        }
        if (videos.isNotEmpty()) {
            item {
                Text("采集模式", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    NativeCollectionMode.entries.forEach { candidate ->
                        Button(onClick = { onModeChanged(candidate) }, enabled = !busy) {
                            Text(if (mode == candidate) "✓ " + candidate.wireName else candidate.wireName)
                        }
                    }
                }
                Text("每个排序最多评论页数", style = MaterialTheme.typography.titleSmall)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    COMMENT_PAGE_BUDGET_OPTIONS.forEachIndexed { index, pageCount ->
                        SegmentedButton(
                            selected = maxCommentPagesPerSort == pageCount,
                            onClick = { onCommentPagesPerSortChanged(pageCount) },
                            shape = SegmentedButtonDefaults.itemShape(index, COMMENT_PAGE_BUDGET_OPTIONS.size),
                            enabled = !busy && mode != NativeCollectionMode.FULL,
                        ) { Text("${pageCount}页") }
                    }
                }
                Text(
                    if (mode == NativeCollectionMode.FULL) {
                        "完整采集会忽略页数档设置。"
                    } else if (maxCommentPagesPerSort == 20) {
                        if (mode == NativeCollectionMode.TIME) {
                            "20页/每排序属于部分采样；TIME 单排序约需 1.3 分钟/视频（当前限速等待估算，不含网络 RTT）。"
                        } else {
                            "20页/每排序属于部分采样；MAXIMIZED 两排序约需 2.5 分钟/视频（当前限速等待估算，不含网络 RTT）。"
                        }
                    } else {
                        "每个排序最多采样 ${maxCommentPagesPerSort} 页；降低页数会缩短任务，但报告只覆盖采样范围。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(value = maxVideos, onValueChange = onMaxVideosChanged,
                    label = { Text("最多视频数（1–200）") }, enabled = !busy, singleLine = true)
                if (mode == NativeCollectionMode.FULL) {
                    Text("完整采集每个排序最多保留 20,000 条评论；达到本机存储上限时停止当前视频。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = onCollect, enabled = !busy) { Text("开始采集、分析并保存") }
            }
            items(videos, key = { "video-" + it.aid }) { item ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(item.title, fontWeight = FontWeight.SemiBold)
                        Text("UP：" + item.ownerName + " · 播放 " + item.views + " · 评论 " + item.replies)
                    }
                }
            }
        }
        if (history.isNotEmpty()) {
            item { Divider(); Text("本机报告历史", style = MaterialTheme.typography.titleMedium) }
            item {
                OutlinedTextField(
                    value = historySearch,
                    onValueChange = onHistorySearchChanged,
                    label = { Text("按期名、报告 ID 或状态搜索") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                TextButton(onClick = onToggleHistorySort, enabled = !busy) {
                    Text(if (historySortOrder == ReportHistorySortOrder.NEWEST_FIRST) "时间：最新优先" else "时间：最早优先")
                }
            }
            if (visibleHistory.isEmpty()) {
                item { Text("没有匹配的报告") }
            }
            items(visibleHistory, key = { it.storageKey }) { entry ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(entry.seriesName.ifBlank { entry.reportId }, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clickable { onOpenHistory(entry) })
                        Text("视频 " + entry.summary.videos + " · 评论 " + entry.summary.comments + " · " + entry.collectorStatus,
                            modifier = Modifier.clickable { onOpenHistory(entry) })
                        Button(onClick = { onDeleteHistory(entry) }, enabled = !busy) { Text("删除报告") }
                    }
                }
            }
        }
        item { IssueComparisonSection(historySummaries) }
        if (historySummaries.isNotEmpty()) {
            item { Divider(); Text("按期汇总（最近 20 份报告）", style = MaterialTheme.typography.titleMedium) }
            items(historySummaries, key = { it.groupKey }) { summary ->
                Card(Modifier.fillMaxWidth().clickable { onOpenHistorySummary(summary) }) {
                    Column(Modifier.padding(12.dp)) {
                        Text(summary.seriesName.ifBlank { summary.groupKey }, fontWeight = FontWeight.SemiBold)
                        Text("报告 " + summary.reportCount + " · 视频 " + summary.totalVideos +
                            " · 评论 " + summary.totalComments + " · 弹幕 " + summary.totalDanmaku)
                        Text("情感 正 " + summary.positive + " · 中 " + summary.neutral + " · 负 " + summary.negative)
                        val completion = if (summary.completedVideos != null && summary.plannedVideos != null) {
                            summary.completedVideos.toString() + "/" + summary.plannedVideos
                        } else "未知"
                        val label = when (summary.collectorStatus) {
                            "complete" -> "完成"
                            "partial" -> "部分"
                            else -> "未知"
                        }
                        Text("状态 " + label + " · 任务 " + completion + " · 最新 " + summary.latestExportedAt)
                        Text("点击打开最近报告", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
    if (advancedLoginSettingsOpen) {
        AlertDialog(
            onDismissRequest = { advancedLoginSettingsOpen = false },
            title = { Text("高级登录设置") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("平时使用网页登录或备用扫码；SESSDATA 仅在已有 Cookie 时手动设置。")
                    OutlinedTextField(
                        value = session,
                        onValueChange = onSessionChanged,
                        label = { Text("B 站 SESSDATA") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = onCheckLogin, enabled = !busy) { Text("检查登录状态") }
                }
            },
            confirmButton = {
                TextButton(onClick = onSaveSession, enabled = !busy) { Text("加密保存") }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onClearSession, enabled = !busy) { Text("清除本机登录") }
                    TextButton(onClick = { advancedLoginSettingsOpen = false }) { Text("关闭") }
                }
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
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onBack) { Text("返回") }
            Button(onClick = onExport, enabled = !busy) { Text("导出 JSON") }
        }
        Text(report.seriesName.ifBlank { "分析报告" }, style = MaterialTheme.typography.headlineSmall)
        Text(report.reportId + " · " + report.collectorStatus)
        Text("视频 " + report.summary.videos + " · 播放 " + report.summary.views + " · 评论 " + report.summary.comments + " · 弹幕 " + report.summary.danmaku)
        status?.let { Text(it) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                        Text("评论 " + video.metrics.comments + " · 弹幕 " + video.metrics.danmaku)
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
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Button(onClick = onBack) { Text("返回报告") }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text(video.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("UP：" + video.ownerName.ifBlank { "未知" })
                Text("采集：" + video.collectionStrategy + " / " + video.collectionCompleteness)
                Text("播放 " + video.metrics.views + " · 评论 " + video.metrics.comments + " · 回复 " + video.metrics.subReplies)
                Text("弹幕 " + video.metrics.danmaku + " · " + video.metrics.danmakuDensityPerMinute + " 条/分钟")
                Text("情感（" + video.sentiment.method + "）：正 " + video.sentiment.positive + " · 中 " + video.sentiment.neutral + " · 负 " + video.sentiment.negative)
                Text("覆盖 " + (video.sentiment.coverage * 100).toInt() + "% · 未处理 " + video.sentiment.unprocessed)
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
