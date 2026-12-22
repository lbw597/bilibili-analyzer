package com.lbw597.bilibilianalyzer

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

class MainActivity : ComponentActivity() {
    private var report by mutableStateOf<MobileReport?>(null)
    private var selectedAid by mutableStateOf<String?>(null)
    private var statusMessage by mutableStateOf<String?>(null)
    private var isImporting by mutableStateOf(false)

    private val openReport = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importReport(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    val current = report
                    val selected = current?.videos?.firstOrNull { it.aid == selectedAid }
                    when {
                        selected != null -> VideoDetail(video = selected, onBack = { selectedAid = null })
                        current != null -> ReportHome(
                            report = current,
                            statusMessage = statusMessage,
                            isImporting = isImporting,
                            onImport = { openReport.launch(arrayOf("application/json")) },
                            onSelectVideo = { selectedAid = it.aid },
                        )
                        else -> EmptyHome(
                            statusMessage = statusMessage,
                            isImporting = isImporting,
                            onImport = { openReport.launch(arrayOf("application/json")) },
                        )
                    }
                    BackHandler(selectedAid != null) { selectedAid = null }
                }
            }
        }
    }

    private fun importReport(uri: Uri) {
        if (isImporting) return
        isImporting = true
        statusMessage = "正在读取并校验报告…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val input = contentResolver.openInputStream(uri) ?: error("无法打开所选文件")
                    input.use { stream ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > MobileReportDecoder.MAX_BYTES) {
                                throw MobileReportFormatException("文件超过 8 MiB")
                            }
                            output.write(buffer, 0, count)
                        }
                        MobileReportDecoder.decode(output.toByteArray())
                    }
                }
            }
            isImporting = false
            result.onSuccess { imported ->
                report = imported
                selectedAid = null
                statusMessage = "导入成功：${imported.reportId}"
            }.onFailure { failure ->
                statusMessage = "导入失败：${failure.message ?: "文件无效"}"
            }
        }
    }
}

@Composable
private fun EmptyHome(statusMessage: String?, isImporting: Boolean, onImport: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("B站每周必看分析器", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("离线报告阅读器")
        Button(onClick = onImport, enabled = !isImporting) {
            Text(if (isImporting) "正在导入…" else "选择 JSON 报告")
        }
        statusMessage?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        Text("报告仅在本机打开；请先用桌面版 export_mobile_report.py 生成 v1 JSON。")
    }
}

@Composable
private fun ReportHome(
    report: MobileReport,
    statusMessage: String?,
    isImporting: Boolean,
    onImport: () -> Unit,
    onSelectVideo: (MobileVideo) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(report.seriesName.ifBlank { "每周必看报告" }, style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Button(onClick = onImport, enabled = !isImporting) { Text("导入") }
        }
        Text("运行 ${report.reportId} · ${statusLabel(report.collectorStatus)}")
        Text("视频 ${report.summary.videos}  ·  播放 ${report.summary.views}  ·  评论 ${report.summary.comments}  ·  弹幕 ${report.summary.danmaku}")
        statusMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        Divider(Modifier.padding(vertical = 8.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(report.videos, key = { it.aid }) { video ->
                Card(Modifier.fillMaxWidth().clickable { onSelectVideo(video) }) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(video.title, fontWeight = FontWeight.SemiBold)
                        Text("UP：${video.ownerName.ifBlank { "未知" }}")
                        Text("播放 ${video.metrics.views} · 评论 ${video.metrics.comments} · 弹幕 ${video.metrics.danmaku}")
                    }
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
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text(video.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("UP：${video.ownerName.ifBlank { "未知" }}")
                Text("采集策略：${video.collectionStrategy} · 评论完整性：${video.collectionCompleteness}")
                Text("播放 ${video.metrics.views} · 一级评论 ${video.metrics.comments} · 楼中楼 ${video.metrics.subReplies}")
                Text("弹幕 ${video.metrics.danmaku} · 密度 ${video.metrics.danmakuDensityPerMinute} 条/分钟")
                video.durationSeconds?.let { Text("时长 ${it.toLong()} 秒") }
                video.bilibiliUrl?.let { url ->
                    Button(onClick = { openExternal(context, url) }) { Text("在 Bilibili 打开") }
                }
                Text("情感（${video.sentiment.method}）")
                Text("正 ${video.sentiment.positive} · 中 ${video.sentiment.neutral} · 负 ${video.sentiment.negative}")
                Text("弃答 ${video.sentiment.abstained} · 未处理 ${video.sentiment.unprocessed} · 覆盖 ${(video.sentiment.coverage * 100).toInt()}%")
                Text("评论摘录")
            }
            items(video.topComments) { quote ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text(quote.text)
                        Text("赞 ${quote.likes} · 回复 ${quote.replies}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (video.peaks.isNotEmpty()) item { Text("弹幕高潮") }
            items(video.peaks) { peak ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp)) {
                        Text("${peak.second} 秒 · ${peak.densityPerSixSeconds} 条/6 秒")
                        peak.samples.forEach { Text(it) }
                        peak.bilibiliUrl?.let { url ->
                            Text("打开对应时刻", color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.clickable { openExternal(context, url) })
                        }
                    }
                }
            }
        }
    }
}

private fun openExternal(context: android.content.Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    } catch (_: ActivityNotFoundException) {
        // External link targets are optional.
    }
}

private fun statusLabel(value: String): String = when (value) {
    "complete" -> "采集完成"
    "partial" -> "部分完成"
    else -> "状态未知"
}
