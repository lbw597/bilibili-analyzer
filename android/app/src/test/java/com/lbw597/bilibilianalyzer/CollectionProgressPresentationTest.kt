package com.lbw597.bilibilianalyzer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionProgressPresentationTest {
    @Test
    fun etaWaitsForSustainedDeterminateProgress() {
        val start = 1_000_000L
        val fiveSeconds = start + 5_000L
        val starting = progress(percent = 0, determinate = false, start = start, observed = fiveSeconds)
        val measuredTooSoon = progress(percent = 20, determinate = true, start = start, observed = start + 4_999L)
        val measured = progress(percent = 20, determinate = true, start = start, observed = fiveSeconds)

        assertNull(estimatedCompletionAt(starting, fiveSeconds))
        assertNull(estimatedCompletionAt(measuredTooSoon, start + 4_999L))
        assertEquals(start + 25_000L, estimatedCompletionAt(measured, fiveSeconds))
    }

    @Test
    fun stageCopyExplainsRealUnitsAndFullCommentUnknownWorkload() {
        val comments = progress(percent = 12, determinate = false, stage = "comments:7/0")
        val danmaku = progress(percent = 20, determinate = true, stage = "danmaku:4/10", stagePercent = 30)
        val analysis = progress(percent = 84, determinate = true, stage = "analysis:3/4", stagePercent = 75)

        assertEquals("采集评论 · 已请求 7 页", collectionStageLabel(comments))
        assertEquals("采集弹幕分段 · 3/10", collectionStageLabel(danmaku))
        assertEquals("分析评论与弹幕 · 3/4 步", collectionStageLabel(analysis))
    }

    @Test
    fun remainingTimeRoundsUpToReadableMinutes() {
        assertEquals("不到 1 分钟", formatRemainingTime(59_999))
        assertEquals("1 分钟", formatRemainingTime(60_000))
        assertEquals("1 小时 1 分钟", formatRemainingTime(3_660_000))
        assertTrue(formatRemainingTime(7_200_000).contains("2 小时"))
    }

    private fun progress(
        percent: Int,
        determinate: Boolean,
        stage: String = "comments:1/10",
        stagePercent: Int = -1,
        start: Long = 1_000_000L,
        observed: Long = start,
    ) = NativeCollectionUiProgress(
        percent, determinate, 0, 1, 1, stage, stagePercent, start, observed,
    )
}
