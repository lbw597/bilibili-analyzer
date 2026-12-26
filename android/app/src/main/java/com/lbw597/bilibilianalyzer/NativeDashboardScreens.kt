package com.lbw597.bilibilianalyzer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySummary
import com.lbw597.bilibilianalyzer.data.analytics.ReportVideoRankings
import com.lbw597.bilibilianalyzer.data.remote.WeeklySeries
import com.lbw597.bilibilianalyzer.data.remote.WeeklyVideo
import com.lbw597.bilibilianalyzer.data.store.ReportHistorySortOrder
import com.lbw597.bilibilianalyzer.data.store.StoredMobileReport
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class NativeCollectionUiProgress(
    val percent: Int,
    val determinate: Boolean,
    val completedVideos: Int,
    val plannedVideos: Int,
    val currentIndex: Int,
    val stageCode: String,
    val stagePercent: Int,
    val startedAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NativeHomeContent(
    destination: NativeHomeDestination,
    onDestinationChanged: (NativeHomeDestination) -> Unit,
    source: NativeAnalysisSource,
    onSourceChanged: (NativeAnalysisSource) -> Unit,
    busy: Boolean,
    status: String?,
    collectionProgress: NativeCollectionUiProgress?,
    session: String,
    onManageAccount: () -> Unit,
    series: List<WeeklySeries>,
    selectedSeries: WeeklySeries?,
    videos: List<WeeklyVideo>,
    history: List<StoredMobileReport>,
    visibleHistory: List<StoredMobileReport>,
    historySearch: String,
    historySortOrder: ReportHistorySortOrder,
    historySummaries: List<ReportHistorySummary>,
    aidOrBvid: String,
    onAidOrBvidChanged: (String) -> Unit,
    maxVideos: String,
    onMaxVideosChanged: (String) -> Unit,
    mode: NativeCollectionMode,
    onModeChanged: (NativeCollectionMode) -> Unit,
    pageBudget: Int,
    onPageBudgetChanged: (Int) -> Unit,
    activeWorkId: String?,
    onFetchSeries: () -> Unit,
    onChooseSeries: () -> Unit,
    onLoadVideo: () -> Unit,
    onCollect: () -> Unit,
    onCancelCollection: () -> Unit,
    onHistorySearchChanged: (String) -> Unit,
    onToggleHistorySort: () -> Unit,
    onImport: () -> Unit,
    onOpenHistory: (StoredMobileReport) -> Unit,
    onOpenHistorySummary: (ReportHistorySummary) -> Unit,
    onDeleteHistory: (StoredMobileReport) -> Unit,
) {
    val planned = maxVideos.toIntOrNull()?.coerceIn(1, 200) ?: videos.size.coerceAtLeast(1)
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BilibiliBrandMark()
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("B站内容实验室", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text(if (destination == NativeHomeDestination.ANALYSIS) "内容分析工作台" else "本机报告与趋势", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                },
                actions = {
                    if (destination == NativeHomeDestination.REPORTS) TextButton(onClick = onImport, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Text("导入") }
                    Surface(
                        modifier = Modifier.padding(end = 12.dp).heightIn(min = 48.dp)
                            .clickable(enabled = !busy, role = Role.Button, onClick = onManageAccount)
                            .semantics { contentDescription = "打开账号登录设置" },
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(100.dp),
                    ) {
                        Row(Modifier.padding(horizontal = 11.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(7.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
                            Text(if (session.isBlank()) "登录" else "账号", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                },
            )
        },
        bottomBar = {
            Column {
                if (destination == NativeHomeDestination.ANALYSIS) {
                    Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp) {
                        Button(onClick = onCollect, enabled = !busy && videos.isNotEmpty(), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 52.dp), shape = RoundedCornerShape(16.dp)) {
                            Text(if (videos.isEmpty()) "先选择分析对象" else "开始分析 · " + minOf(videos.size, planned) + " 个视频")
                        }
                    }
                }
                NavigationBar(tonalElevation = 3.dp) {
                    NavigationBarItem(destination == NativeHomeDestination.ANALYSIS, { onDestinationChanged(NativeHomeDestination.ANALYSIS) }, { DashboardGlyphIcon(DashboardGlyph.ANALYSIS, destination == NativeHomeDestination.ANALYSIS) }, label = { Text("分析") })
                    NavigationBarItem(destination == NativeHomeDestination.REPORTS, { onDestinationChanged(NativeHomeDestination.REPORTS) }, { DashboardGlyphIcon(DashboardGlyph.REPORTS, destination == NativeHomeDestination.REPORTS) }, label = { Text("报告") })
                }
            }
        },
    ) { inset ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 18.dp, top = inset.calculateTopPadding() + 10.dp, end = 18.dp, bottom = inset.calculateBottomPadding() + 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (destination == NativeHomeDestination.ANALYSIS) {
                item(key = "analysis-hero") { AnalysisHero() }
                if (busy || !status.isNullOrBlank()) item(key = "analysis-status") { AnalysisStatusPanel(busy, status, activeWorkId != null, onCancelCollection, collectionProgress) }
                item(key = "analysis-target") { AnalysisTargetPanel(source, onSourceChanged, busy, series, selectedSeries, videos, aidOrBvid, onAidOrBvidChanged, onFetchSeries, onChooseSeries, onLoadVideo) }
                item(key = "analysis-settings") { CollectionSettingsPanel(mode, onModeChanged, pageBudget, onPageBudgetChanged, maxVideos, onMaxVideosChanged, busy) }
                item(key = "analysis-footnote") { Text("采样范围会写入报告；评论样本数不代表 B 站接口总数。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            } else {
                item(key = "report-intro") { ReportLibraryIntro(history.size) }
                if (busy || !status.isNullOrBlank()) item(key = "report-operation-status") { AnalysisStatusPanel(busy, status, activeWorkId != null, onCancelCollection, collectionProgress) }
                if (historySummaries.isNotEmpty()) item(key = "report-trends") { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { SectionHeading("跨期趋势", historySummaries.size.toString() + " 组"); IssueComparisonSection(historySummaries) } }
                item(key = "report-tools") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeading("全部报告", visibleHistory.size.toString() + " / " + history.size)
                        OutlinedTextField(historySearch, onHistorySearchChanged, label = { Text("搜索报告标题、编号或状态") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                        TextButton(onToggleHistorySort, enabled = !busy, modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp)) { Text(if (historySortOrder == ReportHistorySortOrder.NEWEST_FIRST) "按时间：最新优先" else "按时间：最早优先") }
                    }
                }
                if (history.isEmpty()) item(key = "report-empty") { EmptyReportLibrary { onDestinationChanged(NativeHomeDestination.ANALYSIS) } }
                else if (visibleHistory.isEmpty()) item(key = "report-empty-search") { Text("没有匹配的报告。试试报告标题、编号或任务状态。", Modifier.fillMaxWidth().padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                items(visibleHistory, key = { "report-" + it.storageKey }) { entry -> HistoryReportRow(entry, busy, { onOpenHistory(entry) }, { onDeleteHistory(entry) }) }
                if (historySummaries.isNotEmpty()) {
                    item(key = "report-period-heading") { SectionHeading("按期汇总", historySummaries.size.toString() + " 期") }
                    items(historySummaries, key = { "summary-" + it.groupKey }) { summary -> PeriodSummaryRow(summary, busy) { onOpenHistorySummary(summary) } }
                }
            }
        }
    }
}

@Composable
private fun AnalysisHero() {
    Surface(color = Color(0xFF172638), shape = RoundedCornerShape(24.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 17.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text("B 站内容分析", color = Color(0xFFFF9AB5), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                Text("从播放到讨论，\n看清视频表现。", color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("榜单、评论与弹幕", color = Color(0xFFD4DFEA), style = MaterialTheme.typography.bodySmall)
            }
            Canvas(Modifier.size(62.dp).semantics { contentDescription = "播放、评论与弹幕走势示意" }) {
                val blue = Color(0xFF8FCBF0)
                val pink = Color(0xFFFF8EAA)
                val baseY = size.height * 0.88f
                listOf(0.30f, 0.53f, 0.42f, 0.73f, 0.58f, 0.90f).forEachIndexed { index, factor ->
                    val width = size.width * 0.075f
                    val height = size.height * factor * 0.56f
                    drawRoundRect(if (index % 2 == 0) blue else pink, Offset(size.width * (0.13f + index * 0.14f), baseY - height), Size(width, height), CornerRadius(width))
                }
                val trend = Path().apply { moveTo(size.width * 0.12f, size.height * 0.57f); lineTo(size.width * 0.37f, size.height * 0.40f); lineTo(size.width * 0.60f, size.height * 0.49f); lineTo(size.width * 0.88f, size.height * 0.19f) }
                drawPath(trend, Color.White, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
            }
        }
    }
}

@Composable
private fun AnalysisStatusPanel(
    busy: Boolean,
    status: String?,
    hasWork: Boolean,
    onCancel: () -> Unit,
    progress: NativeCollectionUiProgress?,
) {
    val etaAt = progress?.let { estimatedCompletionAt(it, it.updatedAtEpochMillis) }
    Surface(modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = if (busy) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(17.dp), border = if (busy) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(if (busy) if (hasWork) "分析任务正在运行" else "正在准备" else "最近操作", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                    if (!status.isNullOrBlank()) Text(status, style = MaterialTheme.typography.bodyMedium)
                }
                if (hasWork && busy) TextButton(onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") }
            }
            if (busy && progress != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(collectionStageLabel(progress), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (progress.stagePercent >= 0) Text("阶段 " + progress.stagePercent + "%", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (progress.determinate) {
                    LinearProgressIndicator(
                        progress = { progress.percent / 100f },
                        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "任务估算进度 " + progress.percent + "%" },
                    )
                    Text("总进度（估算）" + progress.percent + "% · 视频 " + progress.completedVideos + "/" + progress.plannedVideos, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("已完成视频 " + progress.completedVideos + "/" + progress.plannedVideos + " · 正在确定总工作量", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                }
                val etaText = if (etaAt != null) {
                    val remaining = (etaAt - progress.updatedAtEpochMillis).coerceAtLeast(0)
                    "预计完成 " + SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(etaAt)) + " · 约剩 " + formatRemainingTime(remaining)
                } else if (progress.stageCode.startsWith("comments:") && progress.stagePercent < 0) {
                    "评论总页数尚未返回，正在采集用时样本"
                } else {
                    "正在采集用时样本，稍后显示预计完成时间"
                }
                Text(etaText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (hasWork && busy) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在准备采集进度…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal fun collectionStageLabel(progress: NativeCollectionUiProgress): String {
    val parts = progress.stageCode.split(':')
    return when (parts.firstOrNull()) {
        "starting", "listing" -> "正在获取任务规模"
        "video" -> "准备第 " + progress.currentIndex + " 个视频"
        "checkpoint" -> "恢复已完成视频"
        "details" -> "读取视频信息"
        "comments" -> if (parts.size > 1) {
            val units = parts[1].split('/')
            if (units.size == 2 && units[1] != "0") "采集评论 · " + units[0] + "/" + units[1] + " 页"
            else "采集评论 · 已请求 " + (units.firstOrNull() ?: "0") + " 页"
        } else "采集评论"
        "comments_done" -> "评论采集完成"
        "danmaku" -> if (parts.size > 1) {
            val units = parts[1].split('/')
            val completed = (units.firstOrNull()?.toIntOrNull()?.minus(1) ?: 0).coerceAtLeast(0)
            "采集弹幕分段 · " + completed + "/" + (units.getOrNull(1) ?: "?")
        } else "采集弹幕分段"
        "danmaku_done" -> "弹幕分段采集完成"
        "analysis" -> if (parts.size > 1) {
            val units = parts[1].split('/')
            "分析评论与弹幕 · " + (units.firstOrNull() ?: "0") + "/" + (units.getOrNull(1) ?: "?") + " 步"
        } else "分析评论与弹幕"
        "video_saved" -> "当前视频已采集并保存"
        "saving_report" -> "整理并保存报告"
        "complete" -> "采集与分析完成"
        else -> "正在处理视频"
    }
}

internal fun estimatedCompletionAt(progress: NativeCollectionUiProgress, observedAtEpochMillis: Long): Long? {
    if (!progress.determinate || progress.percent < 2 || progress.startedAtEpochMillis <= 0L) return null
    val elapsed = observedAtEpochMillis - progress.startedAtEpochMillis
    if (elapsed < 5_000L) return null
    val remainingDuration = elapsed.toDouble() * (100 - progress.percent) / progress.percent
    val projectedDuration = elapsed + remainingDuration
    if (projectedDuration > 7 * 24 * 60 * 60 * 1000.0) return null
    return progress.startedAtEpochMillis + projectedDuration.toLong()
}

internal fun formatRemainingTime(remainingMillis: Long): String {
    if (remainingMillis < 60_000L) return "不到 1 分钟"
    val roundedMinutes = (remainingMillis + 59_999L) / 60_000L
    val hours = roundedMinutes / 60L
    val minutes = roundedMinutes % 60L
    return when {
        hours <= 0 -> minutes.toString() + " 分钟"
        minutes == 0L -> hours.toString() + " 小时"
        else -> hours.toString() + " 小时 " + minutes + " 分钟"
    }
}

@Composable
private fun AnalysisTargetPanel(source: NativeAnalysisSource, onSource: (NativeAnalysisSource) -> Unit, busy: Boolean, series: List<WeeklySeries>, selected: WeeklySeries?, videos: List<WeeklyVideo>, aidOrBvid: String, onInput: (String) -> Unit, onFetch: () -> Unit, onChoose: () -> Unit, onLoad: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(23.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column { Text("分析对象", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold); Text("选择榜单或单个视频", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                Text(videos.size.toString() + " 个", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                SegmentedButton(source == NativeAnalysisSource.WEEKLY, { onSource(NativeAnalysisSource.WEEKLY) }, SegmentedButtonDefaults.itemShape(0, 2), enabled = !busy) { Text("每周必看", maxLines = 1) }
                SegmentedButton(source == NativeAnalysisSource.VIDEO, { onSource(NativeAnalysisSource.VIDEO) }, SegmentedButtonDefaults.itemShape(1, 2), enabled = !busy) { Text("单个视频", maxLines = 1) }
            }
            if (source == NativeAnalysisSource.WEEKLY) {
                if (series.isEmpty()) {
                    Text("读取最新一期榜单，浏览视频后选择分析范围。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onFetch, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = RoundedCornerShape(15.dp)) { Text("读取每周必看") }
                } else OutlinedButton(onChoose, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp), shape = RoundedCornerShape(15.dp)) { Text("第 " + (selected?.number ?: series.maxOf { it.number }) + " 期 · 更换期号") }
            } else {
                OutlinedTextField(aidOrBvid, onInput, label = { Text("视频 aid 或 BV 号") }, placeholder = { Text("例如 117748810126828") }, singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                Text("格式错误会显示在最近操作中。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onLoad, enabled = !busy && aidOrBvid.isNotBlank(), modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp)) { Text("载入视频") }
            }
            if (videos.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(if (source == NativeAnalysisSource.WEEKLY) "榜单预览" else "已载入视频", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                videos.take(3).forEachIndexed { index, video ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp)) { Text((index + 1).toString().padStart(2, '0'), Modifier.padding(horizontal = 9.dp, vertical = 7.dp), color = MaterialTheme.colorScheme.onSecondaryContainer, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold) }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(video.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(video.ownerName.ifBlank { "未知 UP 主" } + " · 播放 " + compact(video.views) + " · 评论 " + compact(video.replies), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                if (videos.size > 3) Text("其余 " + (videos.size - 3) + " 个视频会按数量上限参与分析。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun CollectionSettingsPanel(mode: NativeCollectionMode, onMode: (NativeCollectionMode) -> Unit, budget: Int, onBudget: (Int) -> Unit, maxVideos: String, onMaxVideos: (String) -> Unit, busy: Boolean) {
    var expanded by remember { mutableStateOf(false) }
    val modeText = when (mode) { NativeCollectionMode.TIME -> "按时间"; NativeCollectionMode.MAXIMIZED -> "综合采样"; NativeCollectionMode.FULL -> "完整采集" }
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(21.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 5.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).clickable(enabled = !busy, role = Role.Button) { expanded = !expanded }.padding(vertical = 7.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("采集设置", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(modeText + " · " + if (mode == NativeCollectionMode.FULL) "每视频最多 20,000 条" else "每排序 " + budget + " 页", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(if (expanded) "收起" else "调整", modifier = Modifier.padding(start = 10.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("采集方式", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        NativeCollectionMode.entries.forEachIndexed { index, candidate ->
                            val label = when (candidate) { NativeCollectionMode.TIME -> "时间"; NativeCollectionMode.MAXIMIZED -> "综合"; NativeCollectionMode.FULL -> "完整" }
                            SegmentedButton(candidate == mode, { onMode(candidate) }, SegmentedButtonDefaults.itemShape(index, NativeCollectionMode.entries.size), enabled = !busy) { Text(label) }
                        }
                    }
                    Text(when (mode) {
                        NativeCollectionMode.TIME -> "按时间顺序采样单个排序；20 页约 1.3 分钟/视频，网络耗时另计。"
                        NativeCollectionMode.MAXIMIZED -> "综合新旧与热度排序；20 页约 2.5 分钟/视频，网络耗时另计。"
                        NativeCollectionMode.FULL -> "尽可能完整采集可访问评论，耗时较长；每视频最多保留 20,000 条。"
                    }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (mode != NativeCollectionMode.FULL) {
                        Text("每个排序最多评论页数", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf(20, 50, 100).forEachIndexed { index, count -> SegmentedButton(count == budget, { onBudget(count) }, SegmentedButtonDefaults.itemShape(index, 3), enabled = !busy) { Text(count.toString() + " 页") } }
                        }
                    }
                    OutlinedTextField(maxVideos, onMaxVideos, label = { Text("最多分析视频数（1–200）") }, keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number), enabled = !busy, singleLine = true, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp))
                }
            }
        }
    }
}

@Composable
private fun ReportLibraryIntro(count: Int) {
    Surface(color = Color(0xFF172638), shape = RoundedCornerShape(22.dp)) {
        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("分析档案", style = MaterialTheme.typography.titleLarge, color = Color.White, fontWeight = FontWeight.Bold)
                Text("本机保存的报告与每周趋势", style = MaterialTheme.typography.bodySmall, color = Color(0xFFD4DFEA))
            }
            Text(count.toString(), style = MaterialTheme.typography.headlineMedium, color = Color(0xFFFF9AB5), fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SectionHeading(title: String, detail: String) {
    Row(Modifier.fillMaxWidth().padding(top = 3.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(detail, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun EmptyReportLibrary(onOpenAnalysis: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(21.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("报告还没有生成", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("完成一次采集后，报告会保存在本机；也可以导入已有 JSON。", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onOpenAnalysis, modifier = Modifier.heightIn(min = 48.dp)) { Text("去分析视频") }
        }
    }
}

@Composable
private fun HistoryReportRow(entry: StoredMobileReport, busy: Boolean, onOpen: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember(entry.storageKey) { mutableStateOf(false) }
    val tone = when (entry.collectorStatus) { "complete" -> DashboardStatusTone.SUCCESS; "partial" -> DashboardStatusTone.PARTIAL; else -> DashboardStatusTone.NEUTRAL }
    Surface(modifier = Modifier.fillMaxWidth().heightIn(min = 104.dp).clickable(enabled = !busy, role = Role.Button, onClick = onOpen), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(19.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Box(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(start = 15.dp, top = 13.dp, end = 58.dp, bottom = 13.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Text(entry.seriesName.ifBlank { "B站内容报告" }, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.width(7.dp))
                    DashboardStatusBadge(if (entry.collectorStatus == "complete") "已完成" else if (entry.collectorStatus == "partial") "部分" else "未知", tone)
                }
                Text(entry.summary.videos.toString() + " 个视频 · " + compact(entry.summary.comments) + " 条评论样本 · " + compact(entry.summary.danmaku) + " 条弹幕", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(entry.exportedAt, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton(onClick = { expanded = true }, enabled = !busy, modifier = Modifier.align(Alignment.TopEnd).heightIn(min = 48.dp).semantics { contentDescription = "报告操作：" + entry.seriesName }) { Text("更多") }
            DropdownMenu(expanded, { expanded = false }) { DropdownMenuItem(text = { Text("删除报告") }, onClick = { expanded = false; onDelete() }) }
        }
    }
}

@Composable
private fun PeriodSummaryRow(summary: ReportHistorySummary, busy: Boolean, onOpen: () -> Unit) {
    Surface(modifier = Modifier.fillMaxWidth().heightIn(min = 86.dp).clickable(enabled = !busy, role = Role.Button, onClick = onOpen), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(19.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(15.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(summary.seriesName.ifBlank { summary.groupKey }, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(summary.reportCount.toString() + " 份报告 · " + summary.totalVideos + " 个视频", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("评论 " + compact(summary.totalComments) + " · 弹幕 " + compact(summary.totalDanmaku) + " · 点按查看最近报告", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

private fun compact(value: Long): String = NumberFormat.getIntegerInstance(Locale.CHINA).format(value)

private enum class ReportMetric { VIEWS, COMMENTS, DANMAKU, NEGATIVE }
private data class DisplayRank(val aid: String, val title: String, val value: String, val score: Double?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModernNativeReportScreen(report: MobileReport, busy: Boolean, status: String?, onBack: () -> Unit, onExport: () -> Unit, onSelectVideo: (MobileVideo) -> Unit) {
    val rankings = remember(report.videos) { com.lbw597.bilibilianalyzer.data.analytics.ReportVideoRankingAnalytics.rank(report.videos) }
    val complete = report.videos.count { it.collectionCompleteness == "complete" }
    val partial = report.videos.count { it.collectionCompleteness == "partial" }
    val unknown = report.videos.size - complete - partial
    val statusText = when (report.collectorStatus) { "complete" -> "任务完成"; "partial" -> "任务部分完成"; else -> "任务状态未知" }
    val statusTone = when (report.collectorStatus) { "complete" -> DashboardStatusTone.SUCCESS; "partial" -> DashboardStatusTone.PARTIAL; else -> DashboardStatusTone.NEUTRAL }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = { Text("分析报告", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) },
                navigationIcon = { TextButton(onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") } },
                actions = { TextButton(onExport, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).padding(end = 8.dp)) { Text("导出") } },
            )
        },
    ) { inset ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 17.dp, top = inset.calculateTopPadding() + 8.dp, end = 17.dp, bottom = inset.calculateBottomPadding() + 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item(key = "report-heading") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(report.seriesName.ifBlank { "内容分析" }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        DashboardStatusBadge(statusText, statusTone)
                        report.seriesNumber?.let { Text("第 " + it + " 期", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                    Text("本报告汇总视频播放与观众讨论样本。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item(key = "report-metrics") {
                Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        DashboardMetricTile("视频", compact(report.summary.videos), Modifier.weight(1f))
                        DashboardMetricTile("播放", compact(report.summary.views), Modifier.weight(1f))
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        DashboardMetricTile("评论样本", compact(report.summary.comments), Modifier.weight(1f))
                        DashboardMetricTile("弹幕", compact(report.summary.danmaku), Modifier.weight(1f))
                    }
                }
            }
            item(key = "report-coverage") {
                Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("评论采集范围", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            CoverageCount("已到末页", complete, Modifier.weight(1f), DashboardStatusTone.SUCCESS)
                            CoverageCount("部分采样", partial, Modifier.weight(1f), DashboardStatusTone.PARTIAL)
                            CoverageCount("未知", unknown, Modifier.weight(1f), DashboardStatusTone.NEUTRAL)
                        }
                        Text("评论样本数不代表接口总数；各视频会标明采集方式和范围。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (!status.isNullOrBlank()) item(key = "report-status") { Text(status, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            if (report.videos.isNotEmpty()) {
                item(key = "report-ranking") { ReportRankingSection(rankings, report.videos, onSelectVideo) }
                item(key = "report-video-list-title") { SectionHeading("视频明细", report.videos.size.toString() + " 个") }
                items(report.videos, key = { "video-" + it.aid }) { video -> CompactVideoRow(video) { onSelectVideo(video) } }
            } else {
                item(key = "report-empty") {
                    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Text("报告中没有视频明细。", Modifier.fillMaxWidth().padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Composable
private fun CoverageCount(label: String, value: Int, modifier: Modifier, tone: DashboardStatusTone) {
    val color = when (tone) {
        DashboardStatusTone.SUCCESS -> MaterialTheme.colorScheme.tertiary
        DashboardStatusTone.PARTIAL -> MaterialTheme.colorScheme.secondary
        DashboardStatusTone.NEUTRAL -> MaterialTheme.colorScheme.onSurfaceVariant
        DashboardStatusTone.ERROR -> MaterialTheme.colorScheme.error
    }
    Column(modifier.padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(value.toString(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = color)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReportRankingSection(rankings: ReportVideoRankings, videos: List<MobileVideo>, onSelectVideo: (MobileVideo) -> Unit) {
    var metric by remember { mutableStateOf(ReportMetric.COMMENTS) }
    val raw: List<DisplayRank> = when (metric) {
        ReportMetric.VIEWS -> rankings.views.map { DisplayRank(it.aid, it.title, compact(it.value), it.value.toDouble()) }
        ReportMetric.COMMENTS -> rankings.comments.map { DisplayRank(it.aid, it.title, compact(it.value), it.value.toDouble()) }
        ReportMetric.DANMAKU -> rankings.danmaku.map { DisplayRank(it.aid, it.title, compact(it.value), it.value.toDouble()) }
        ReportMetric.NEGATIVE -> rankings.negativeRate.map { row ->
            DisplayRank(row.aid, row.title, row.value?.let { String.format(Locale.CHINA, "%.1f%%", it * 100) } ?: "无分类", row.value)
        }
    }
    val maxScore = raw.mapNotNull { it.score }.maxOrNull()?.coerceAtLeast(0.0001) ?: 1.0
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(22.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("视频表现", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("点按查看详情", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(ReportMetric.VIEWS, ReportMetric.COMMENTS, ReportMetric.DANMAKU, ReportMetric.NEGATIVE).forEachIndexed { index, value ->
                    val label = when (value) { ReportMetric.VIEWS -> "播放"; ReportMetric.COMMENTS -> "评论"; ReportMetric.DANMAKU -> "弹幕"; ReportMetric.NEGATIVE -> "负面" }
                    SegmentedButton(metric == value, { metric = value }, SegmentedButtonDefaults.itemShape(index, 4), icon = {}) { Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                }
            }
            raw.forEachIndexed { index, row ->
                val video = videos.firstOrNull { it.aid == row.aid } ?: return@forEachIndexed
                RankingLine(index + 1, row, ((row.score ?: 0.0) / maxScore).toFloat().coerceIn(0f, 1f)) { onSelectVideo(video) }
            }
        }
    }
}

@Composable
private fun RankingLine(rank: Int, row: DisplayRank, fraction: Float, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(RoundedCornerShape(11.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 3.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(rank.toString().padStart(2, '0'), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(row.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(row.value, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            val trackColor = MaterialTheme.colorScheme.surfaceVariant
            val primaryColor = MaterialTheme.colorScheme.primary
            Canvas(Modifier.fillMaxWidth().height(4.dp)) {
                drawRoundRect(trackColor, cornerRadius = CornerRadius(size.height))
                drawRoundRect(primaryColor, size = Size(size.width * fraction, size.height), cornerRadius = CornerRadius(size.height))
            }
        }
    }
}

@Composable
private fun CompactVideoRow(video: MobileVideo, onClick: () -> Unit) {
    Surface(modifier = Modifier.fillMaxWidth().heightIn(min = 82.dp).clickable(role = Role.Button, onClick = onClick), color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(17.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.fillMaxWidth().padding(13.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp)) { Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Text("▶", color = MaterialTheme.colorScheme.onPrimaryContainer, style = MaterialTheme.typography.titleSmall) } }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(video.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(video.ownerName.ifBlank { "未知 UP 主" } + " · 评论样本 " + compact(video.metrics.comments) + " · 弹幕 " + compact(video.metrics.danmaku), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(collectionStatus(video), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ModernVideoDetail(video: MobileVideo, onBack: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background), title = { Text("视频详情", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }, navigationIcon = { TextButton(onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") } })
        },
    ) { inset ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, top = inset.calculateTopPadding() + 8.dp, end = 16.dp, bottom = inset.calculateBottomPadding() + 20.dp), verticalArrangement = Arrangement.spacedBy(13.dp)) {
            item(key = "video-heading") {
                Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(video.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                    Text("UP 主 · " + video.ownerName.ifBlank { "未知" }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    DashboardStatusBadge(collectionStatus(video), if (video.collectionCompleteness == "complete") DashboardStatusTone.SUCCESS else DashboardStatusTone.PARTIAL)
                    video.reportedTotal?.let { Text("B 站接口报告总评论 " + compact(it) + " 条", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    video.bilibiliUrl?.let { url -> OutlinedButton(onClick = { runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) } }, modifier = Modifier.heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp)) { Text("在 B 站打开视频") } }
                }
            }
            item(key = "video-metrics") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { DashboardMetricTile("播放", compact(video.metrics.views), Modifier.weight(1f)); DashboardMetricTile("评论样本", compact(video.metrics.comments), Modifier.weight(1f)) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { DashboardMetricTile("弹幕", compact(video.metrics.danmaku), Modifier.weight(1f)); DashboardMetricTile("已采集回复", compact(video.metrics.subReplies), Modifier.weight(1f)) }
                    Text("弹幕密度 " + String.format(Locale.CHINA, "%.1f", video.metrics.danmakuDensityPerMinute) + " 条/分钟", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item(key = "video-sentiment") {
                Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(19.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        Text("观众情绪", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(video.sentiment.method + " · 已分类 " + compact(video.sentiment.classified) + " 条 · 覆盖 " + (video.sentiment.coverage * 100).toInt() + "%", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) { DashboardMetricTile("正向", compact(video.sentiment.positive), Modifier.weight(1f)); DashboardMetricTile("中性", compact(video.sentiment.neutral), Modifier.weight(1f)); DashboardMetricTile("负向", compact(video.sentiment.negative), Modifier.weight(1f)) }
                        Text("未处理 " + compact(video.sentiment.unprocessed) + " 条 · 暂不判断 " + compact(video.sentiment.abstained) + " 条", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            item(key = "video-insights") { VideoInsightsSection(video.insights, video.metrics.danmaku, video.metrics.comments) }
            if (video.peaks.isNotEmpty()) {
                item(key = "video-peaks-heading") { SectionHeading("弹幕高峰", video.peaks.size.toString() + " 处") }
                items(video.peaks) { peak ->
                    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(17.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            Text(String.format(Locale.CHINA, "%02d:%02d", peak.second / 60, peak.second % 60), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text(peak.densityPerSixSeconds.toString() + " 条 / 6 秒", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            peak.samples.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                            peak.bilibiliUrl?.takeIf { it.startsWith("https://www.bilibili.com/video/BV") }?.let { url ->
                                TextButton(onClick = { runCatching { context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))) } }, modifier = Modifier.heightIn(min = 48.dp)) { Text("在 B 站查看这一刻") }
                            }
                        }
                    }
                }
            }
            if (video.topComments.isNotEmpty()) {
                item(key = "video-comments-heading") { SectionHeading("高赞评论", video.topComments.size.toString() + " 条") }
                items(video.topComments) { quote ->
                    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(17.dp), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(quote.text, style = MaterialTheme.typography.bodyMedium)
                            Text("赞 " + compact(quote.likes) + " · 回复 " + compact(quote.replies), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

private fun collectionStatus(video: MobileVideo): String {
    val strategy = when (video.collectionStrategy) { "time" -> "按时间采样"; "maximized" -> "综合采样"; "full" -> "完整遍历"; else -> "采集方式未知" }
    val completeness = when (video.collectionCompleteness) { "complete" -> "已到接口末页"; "partial" -> "部分采样"; else -> "范围未知" }
    return strategy + " · " + completeness
}
