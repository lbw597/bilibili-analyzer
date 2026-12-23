package com.lbw597.bilibilianalyzer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.dp

/** Bounded native charts for the optional insights carried by mobile-report v1.1. */
@Composable
internal fun VideoInsightsSection(
    insights: VideoInsights?,
    totalDanmaku: Long,
    totalComments: Long,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("补充分析", style = MaterialTheme.typography.titleMedium)
            if (insights == null) {
                Text("此旧版报告未采集高频片段、表情和时间分布。")
                return@Column
            }
            Text("高频文本片段", style = MaterialTheme.typography.titleSmall)
            CountedTextList(insights.frequentFragments)
            Text("表情符号", style = MaterialTheme.typography.titleSmall)
            CountedTextList(insights.emotes)
            val timeline = insights.danmakuTimeline
            Text("弹幕时间分布 · 每桶 ${timeline.bucketWidthSeconds} 秒")
            if (timeline.buckets.isEmpty()) {
                Text("无弹幕时间记录")
            } else {
                TimelineChart(timeline.buckets.map { it.startSecond to Triple(it.positive, it.neutral, it.negative) })
                val timelineEnd = timeline.buckets.last().startSecond + timeline.bucketWidthSeconds
                Text("0–${timelineEnd} 秒范围 · ${timeline.buckets.size} 个时间桶 · 共 $totalDanmaku 条")
            }
            val hours = insights.commentHours
            Text("评论小时分布 · ${hours.timezone}")
            if (hours.knownTimestampComments == 0L) {
                Text("没有可用的评论时间戳")
            } else {
                HourChart(hours.hours)
                Text("已知时间 ${hours.knownTimestampComments} 条 · 缺失时间 ${hours.missingTimestampComments} 条 · 共 $totalComments 条")
            }
        }
    }
}

@Composable
private fun CountedTextList(rows: List<CountedText>) {
    if (rows.isEmpty()) {
        Text("暂无可显示数据")
    } else {
        rows.take(8).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(row.text, modifier = Modifier.weight(1f), maxLines = 1)
                Text(row.count.toString(), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun TimelineChart(rows: List<Pair<Long, Triple<Long, Long, Long>>>) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(132.dp)) {
        drawStackedBars(
            values = rows.map { it.second },
            positiveColor = colors.primary,
            neutralColor = colors.tertiary,
            negativeColor = colors.error,
        )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("正向", color = colors.primary, style = MaterialTheme.typography.labelSmall)
        Text("中性", color = colors.tertiary, style = MaterialTheme.typography.labelSmall)
        Text("负向", color = colors.error, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun HourChart(hours: List<Long>) {
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.fillMaxWidth().height(112.dp)) {
        val maximum = (hours.maxOrNull() ?: 0L).coerceAtLeast(1).toFloat()
        val step = size.width / 24f
        val gap = 2.dp.toPx().coerceAtMost(step * 0.2f)
        hours.take(24).forEachIndexed { hour, count ->
            val barHeight = size.height * count / maximum
            val left = hour * step + gap / 2f
            drawRect(
                color = color,
                topLeft = Offset(left, size.height - barHeight),
                size = androidx.compose.ui.geometry.Size((step - gap).coerceAtLeast(0f), barHeight),
            )
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("00", style = MaterialTheme.typography.labelSmall)
        Text("06", style = MaterialTheme.typography.labelSmall)
        Text("12", style = MaterialTheme.typography.labelSmall)
        Text("18", style = MaterialTheme.typography.labelSmall)
        Text("23 时", style = MaterialTheme.typography.labelSmall)
    }
}

private fun DrawScope.drawStackedBars(
    values: List<Triple<Long, Long, Long>>,
    positiveColor: androidx.compose.ui.graphics.Color,
    neutralColor: androidx.compose.ui.graphics.Color,
    negativeColor: androidx.compose.ui.graphics.Color,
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
                drawRect(color, Offset(left, bottom - height), androidx.compose.ui.geometry.Size(width, height))
                bottom -= height
            }
        }
    }
}
