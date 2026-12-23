package com.lbw597.bilibilianalyzer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.lbw597.bilibilianalyzer.data.analytics.IssueComparison
import com.lbw597.bilibilianalyzer.data.analytics.IssueComparisonAnalytics
import com.lbw597.bilibilianalyzer.data.analytics.IssuePeriodTrend
import com.lbw597.bilibilianalyzer.data.analytics.ReportHistorySummary
import java.util.Locale

@Composable
internal fun IssueComparisonSection(summaries: List<ReportHistorySummary>) {
    val comparisons = remember(summaries) { IssueComparisonAnalytics.compare(summaries) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("跨期趋势", style = MaterialTheme.typography.titleMedium)
            when {
                summaries.isEmpty() -> Text("暂无报告期数据")
                comparisons.isEmpty() -> {
                    val hasNumberedIssue = summaries.any { (it.seriesNumber ?: 0) > 0 }
                    Text(if (hasNumberedIssue) "至少需要两个不同期号的报告" else "没有带期号的报告，暂无法比较")
                }
                else -> {
                    val periods = listOf(comparisons.first().previous) + comparisons.map { it.current }
                    val colors = MaterialTheme.colorScheme
                    Text("平均评论数 / 视频")
                    IssueTrendLine(periods.map { it.averageCommentsPerVideo }, colors.primary)
                    Text("平均弹幕数 / 视频")
                    IssueTrendLine(periods.map { it.averageDanmakuPerVideo }, colors.tertiary)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("第" + periods.first().seriesNumber + "期", style = MaterialTheme.typography.labelSmall)
                        Text("第" + periods.last().seriesNumber + "期", style = MaterialTheme.typography.labelSmall)
                    }
                    comparisons.asReversed().take(MAX_VISIBLE_COMPARISONS).forEach { comparison ->
                        IssueComparisonCard(comparison)
                    }
                }
            }
        }
    }
}

@Composable
private fun IssueTrendLine(values: List<Double?>, color: Color) {
    Canvas(Modifier.fillMaxWidth().height(42.dp)) {
        val finite = values.filterNotNull()
        if (finite.isEmpty()) return@Canvas
        val maximum = (finite.maxOrNull() ?: 1.0).coerceAtLeast(1.0)
        val denominator = (values.size - 1).coerceAtLeast(1)
        val points = values.mapIndexed { index, value ->
            value?.let {
                Offset(
                    x = size.width * index / denominator,
                    y = size.height - size.height * (it / maximum).toFloat(),
                )
            }
        }
        for (index in 0 until points.lastIndex) {
            val start = points[index]
            val end = points[index + 1]
            if (start != null && end != null) drawLine(color, start, end, strokeWidth = 2.dp.toPx())
        }
        points.filterNotNull().forEach { drawCircle(color, radius = 3.dp.toPx(), center = it) }
    }
}

@Composable
private fun IssueComparisonCard(comparison: IssueComparison) {
    val previous = comparison.previous
    val current = comparison.current
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(periodLabel(previous) + " → " + periodLabel(current), style = MaterialTheme.typography.titleSmall)
        Text(
            "平均评论 " + formatValue(previous.averageCommentsPerVideo) + " → " +
                formatValue(current.averageCommentsPerVideo) + " 条/视频" +
                formatDelta(comparison.averageCommentsChange, " 条/视频"),
        )
        Text(
            "平均弹幕 " + formatValue(previous.averageDanmakuPerVideo) + " → " +
                formatValue(current.averageDanmakuPerVideo) + " 条/视频" +
                formatDelta(comparison.averageDanmakuChange, " 条/视频"),
        )
        Text(
            "负面占比 " + formatRate(previous) + " → " + formatRate(current) +
                formatDelta(comparison.negativeRateChangePercentagePoints, " 个百分点"),
        )
        Text(
            "采集状态：" + statusLabel(previous) + " → " + statusLabel(current),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

private fun periodLabel(period: IssuePeriodTrend): String =
    "第" + period.seriesNumber + "期" + period.seriesName.takeIf { it.isNotBlank() }?.let { " " + it }.orEmpty()

private fun statusLabel(period: IssuePeriodTrend): String {
    val status = when (period.collectorStatus.lowercase(Locale.ROOT)) {
        "complete" -> "完成"
        "partial" -> "部分"
        else -> "未知"
    }
    val count = if (period.completedVideos != null && period.plannedVideos != null) {
        " · " + period.completedVideos + "/" + period.plannedVideos + " 个视频"
    } else ""
    return status + count
}

private fun formatRate(period: IssuePeriodTrend): String = period.negativeRate?.let {
    String.format(Locale.ROOT, "%.1f%%", it * 100.0)
} ?: if (period.collectorStatus.equals("unknown", ignoreCase = true)) "无数据（状态未知）" else "无数据（无分类评论）"

private fun formatValue(value: Double?): String =
    value?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "无数据"

private fun formatDelta(value: Double?, suffix: String): String = value?.let {
    val sign = if (it >= 0.0) "+" else ""
    "（" + sign + String.format(Locale.ROOT, "%.1f", it) + suffix + "）"
}.orEmpty()

private const val MAX_VISIBLE_COMPARISONS = 5
