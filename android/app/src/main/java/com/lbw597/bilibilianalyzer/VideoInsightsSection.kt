package com.lbw597.bilibilianalyzer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/** Bounded native charts for optional insights carried by mobile-report v1.1. */
@Composable
internal fun VideoInsightsSection(
    insights: VideoInsights?,
    totalDanmaku: Long,
    totalComments: Long,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "内容洞察",
                    modifier = Modifier.semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                InsightMetadata("高频片段、表情与讨论时间分布")
            }
            if (insights == null) {
                InsightMetadata("此旧版报告未采集高频片段、表情和时间分布。")
                return@Column
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InsightHeading("高频文本片段")
                InsightMetadata("按出现次数排列，最多显示 8 项；文本片段不代表话题结论。")
                CountedTextList(insights.frequentFragments)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InsightHeading("表情符号")
                CountedTextList(insights.emotes)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            val timeline = insights.danmakuTimeline
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InsightHeading("弹幕时间分布")
                InsightMetadata("每 " + timeline.bucketWidthSeconds + " 秒汇总；柱高表示弹幕条数，颜色表示情感分类。")
                if (timeline.buckets.isEmpty()) {
                    InsightMetadata("无弹幕时间记录")
                } else {
                    val timelineEnd = timeline.buckets.last().startSecond + timeline.bucketWidthSeconds
                    TimelineChart(
                        rows = timeline.buckets.map { it.startSecond to Triple(it.positive, it.neutral, it.negative) },
                        bucketWidthSeconds = timeline.bucketWidthSeconds,
                        timelineEnd = timelineEnd,
                    )
                    InsightMetadata("0–" + timelineEnd + " 秒范围 · " + timeline.buckets.size + " 个时间段 · 共 " + totalDanmaku + " 条弹幕")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            val hours = insights.commentHours
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InsightHeading("评论小时分布")
                InsightMetadata(hours.timezone + " · 横轴为评论发布小时，柱高表示评论条数。")
                if (hours.knownTimestampComments == 0L) {
                    InsightMetadata("没有可用的评论时间戳")
                } else {
                    HourChart(hours.hours)
                    InsightMetadata("已知时间 " + hours.knownTimestampComments + " 条 · 缺失时间 " + hours.missingTimestampComments + " 条 · 共 " + totalComments + " 条评论")
                }
            }
        }
    }
}

@Composable
private fun InsightHeading(title: String) {
    Text(
        title,
        modifier = Modifier.semantics { heading() },
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun InsightMetadata(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun CountedTextList(rows: List<CountedText>) {
    if (rows.isEmpty()) {
        InsightMetadata("暂无可显示数据")
    } else {
        rows.take(8).forEach { row ->
            Row(
                Modifier.fillMaxWidth().padding(vertical = 3.dp).semantics(mergeDescendants = true) {
                    contentDescription = row.text + "，" + row.count + " 次"
                },
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(row.text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Text(
                    row.count.toString() + " 次",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        }
    }
}

@Composable
private fun TimelineChart(
    rows: List<Pair<Long, Triple<Long, Long, Long>>>,
    bucketWidthSeconds: Long,
    timelineEnd: Long,
) {
    val colors = MaterialTheme.colorScheme
    var showValues by remember(rows) { mutableStateOf(false) }
    val peak = rows.maxByOrNull { it.second.first + it.second.second + it.second.third }
    val peakCount = peak?.second?.let { it.first + it.second + it.third } ?: 0L
    val peakStart = peak?.first ?: 0L
    val chartSummary =
        "弹幕分段堆叠柱状图，横轴为 0 至 " + timelineEnd + " 秒，纵轴为每段弹幕条数；" +
            "最高时间段从 " + peakStart + " 秒开始，共 " + peakCount + " 条。可展开查看逐段数据。"

    Canvas(Modifier.fillMaxWidth().height(132.dp).semantics { contentDescription = chartSummary }) {
        drawHorizontalGuides(colors.outlineVariant)
        drawStackedBars(
            values = rows.map { it.second },
            positiveColor = colors.primary,
            neutralColor = colors.tertiary,
            negativeColor = colors.error,
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        InsightMetadata("0 秒")
        InsightMetadata(timelineEnd.toString() + " 秒")
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        ChartLegend("正向", colors.primary)
        ChartLegend("中性", colors.tertiary)
        ChartLegend("负向", colors.error)
    }
    InsightMetadata("最高区间：" + peakStart + "–" + (peakStart + bucketWidthSeconds) + " 秒，共 " + peakCount + " 条")
    TextButton(
        onClick = { showValues = !showValues },
        modifier = Modifier.fillMaxWidth().semantics {
            stateDescription = if (showValues) "已展开" else "已收起"
        },
    ) {
        Text(if (showValues) "收起逐段数据" else "查看逐段数据")
    }
    if (showValues) {
        rows.forEach { (start, counts) ->
            InsightMetadata(
                start.toString() + "–" + (start + bucketWidthSeconds) + " 秒：正向 " +
                    counts.first + " · 中性 " + counts.second + " · 负向 " + counts.third,
            )
        }
    }
}

@Composable
private fun ChartLegend(label: String, color: Color) {
    Text(label, color = color, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun HourChart(hours: List<Long>) {
    val scheme = MaterialTheme.colorScheme
    var showValues by remember(hours) { mutableStateOf(false) }
    val peakHour = hours.indices.maxByOrNull { hours[it] } ?: 0
    val peakCount = hours.getOrElse(peakHour) { 0L }
    val chartSummary =
        "评论发布时间柱状图，横轴为 0 至 23 时，纵轴为各小时评论条数；" +
            peakHour + " 时最多，共 " + peakCount + " 条。可展开查看逐小时数据。"

    Canvas(Modifier.fillMaxWidth().height(112.dp).semantics { contentDescription = chartSummary }) {
        drawHorizontalGuides(scheme.outlineVariant)
        val maximum = (hours.maxOrNull() ?: 0L).coerceAtLeast(1).toFloat()
        val step = size.width / 24f
        val gap = 2.dp.toPx().coerceAtMost(step * 0.2f)
        hours.take(24).forEachIndexed { hour, count ->
            val barHeight = size.height * count / maximum
            val left = hour * step + gap / 2f
            drawRect(
                color = scheme.primary,
                topLeft = Offset(left, size.height - barHeight),
                size = Size((step - gap).coerceAtLeast(0f), barHeight),
            )
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        InsightMetadata("00")
        InsightMetadata("06")
        InsightMetadata("12")
        InsightMetadata("18")
        InsightMetadata("23 时")
    }
    InsightMetadata("评论最多：" + peakHour + " 时，共 " + peakCount + " 条")
    TextButton(
        onClick = { showValues = !showValues },
        modifier = Modifier.fillMaxWidth().semantics {
            stateDescription = if (showValues) "已展开" else "已收起"
        },
    ) {
        Text(if (showValues) "收起逐小时数据" else "查看逐小时数据")
    }
    if (showValues) {
        hours.take(24).forEachIndexed { hour, count ->
            InsightMetadata(hour.toString().padStart(2, '0') + " 时：" + count + " 条评论")
        }
    }
}

private fun DrawScope.drawHorizontalGuides(color: Color) {
    for (index in 1..3) {
        val y = size.height * index / 4f
        drawLine(color.copy(alpha = 0.45f), Offset(0f, y), Offset(size.width, y), strokeWidth = 1.dp.toPx())
    }
}

private fun DrawScope.drawStackedBars(
    values: List<Triple<Long, Long, Long>>,
    positiveColor: Color,
    neutralColor: Color,
    negativeColor: Color,
) {
    val maximum = (values.maxOfOrNull { it.first + it.second + it.third } ?: 0L).coerceAtLeast(1).toFloat()
    if (values.isEmpty()) return
    val step = size.width / values.size
    val gap = 1.dp.toPx().coerceAtMost(step * 0.15f)
    values.forEachIndexed { index, (positive, neutral, negative) ->
        var bottom = size.height
        val left = index * step + gap / 2f
        val width = (step - gap).coerceAtLeast(0.5f)
        listOf(positive to positiveColor, neutral to neutralColor, negative to negativeColor).forEach { (count, color) ->
            val height = size.height * count / maximum
            if (height > 0f) {
                drawRect(color, Offset(left, bottom - height), Size(width, height))
                bottom -= height
            }
        }
    }
}
