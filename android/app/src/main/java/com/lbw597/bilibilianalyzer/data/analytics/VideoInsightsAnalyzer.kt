package com.lbw597.bilibilianalyzer.data.analytics

import com.lbw597.bilibilianalyzer.CommentHourDistribution
import com.lbw597.bilibilianalyzer.CountedText
import com.lbw597.bilibilianalyzer.DanmakuTimeBucket
import com.lbw597.bilibilianalyzer.DanmakuTimeline
import com.lbw597.bilibilianalyzer.MobileReportDecoder
import com.lbw597.bilibilianalyzer.VideoInsights
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.TreeSet

object VideoInsightsAnalyzer {
    const val MAX_ITEMS = 20
    const val MAX_BUCKETS = 720
    /** Leaves parser-node budget for 200 full videos. */
    const val MAX_NATIVE_BUCKETS = MobileReportDecoder.MAX_INSIGHT_TIMELINE_BUCKETS
    private const val TERM_BATCH_SIZE = 4096
    private const val MAX_TEXT_CODE_POINTS = 40
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
    private val commentZone = ZoneId.of("Asia/Shanghai")

    fun analyze(comments: List<AnalysisComment>, danmaku: List<AnalysisDanmaku>): VideoInsights =
        VideoInsights(
            frequentFragments = exactTopCounts({ danmaku.asSequence().map { it.content } }, ::forEachFrequentFragment),
            emotes = exactTopCounts({ danmaku.asSequence().map { it.content } }, ::forEachEmote),
            danmakuTimeline = timeline(danmaku),
            commentHours = commentHours(comments),
        )

    private fun forEachFrequentFragment(text: String, emit: (String) -> Unit) {
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            if (cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code || cp in '0'.code..'9'.code) {
                val start = offset
                var length = 0
                while (offset < text.length) {
                    val next = text.codePointAt(offset)
                    if (next !in 'A'.code..'Z'.code && next !in 'a'.code..'z'.code && next !in '0'.code..'9'.code) break
                    length++
                    offset += Character.charCount(next)
                }
                if (length in 1..MAX_TEXT_CODE_POINTS) emit(text.substring(start, offset).lowercase(Locale.ROOT))
                continue
            }
            if (isHan(cp)) {
                val runStart = offset
                var runEnd = offset
                var length = 0
                while (runEnd < text.length) {
                    val next = text.codePointAt(runEnd)
                    if (!isHan(next)) break
                    length++
                    runEnd += Character.charCount(next)
                }
                for (startPoint in 0 until length) for (size in 2..4) {
                    if (startPoint + size > length) break
                    val start = text.offsetByCodePoints(runStart, startPoint)
                    emit(text.substring(start, text.offsetByCodePoints(start, size)))
                }
                offset = runEnd
                continue
            }
            offset += Character.charCount(cp)
        }
    }

    private fun forEachEmote(text: String, emit: (String) -> Unit) {
        var offset = 0
        while (offset < text.length) {
            if (text[offset] == '[') {
                val end = text.indexOf(']', offset + 1)
                if (end > offset + 1 && end - offset <= MAX_TEXT_CODE_POINTS * 2 && text.indexOf('[', offset + 1).let { it < 0 || it > end }) {
                    val candidate = text.substring(offset, end + 1)
                    if (candidate.codePointCount(0, candidate.length) <= MAX_TEXT_CODE_POINTS) emit(candidate)
                    offset = end + 1
                    continue
                }
            }
            val end = emojiEnd(text, offset)
            if (end == null) offset += Character.charCount(text.codePointAt(offset))
            else {
                val candidate = text.substring(offset, end)
                if (candidate.codePointCount(0, candidate.length) <= MAX_TEXT_CODE_POINTS) emit(candidate)
                offset = end
            }
        }
    }

    private fun emojiEnd(text: String, start: Int): Int? {
        val first = text.codePointAt(start)
        val firstEnd = start + Character.charCount(first)
        if (first == '#'.code || first == '*'.code || first in '0'.code..'9'.code) {
            var cursor = firstEnd
            if (cursor < text.length && text.codePointAt(cursor) == 0xFE0F) cursor += Character.charCount(0xFE0F)
            if (cursor < text.length && text.codePointAt(cursor) == 0x20E3) return cursor + Character.charCount(0x20E3)
        }
        if (first in 0x1F1E6..0x1F1FF) {
            if (firstEnd < text.length && text.codePointAt(firstEnd) in 0x1F1E6..0x1F1FF) return firstEnd + Character.charCount(text.codePointAt(firstEnd))
            return null
        }
        if (!isEmojiBase(first)) return null
        var cursor = consumeEmojiExtensions(text, firstEnd)
        while (cursor < text.length && text.codePointAt(cursor) == 0x200D) {
            val joined = cursor + Character.charCount(0x200D)
            if (joined >= text.length || !isEmojiBase(text.codePointAt(joined))) break
            cursor = consumeEmojiExtensions(text, joined + Character.charCount(text.codePointAt(joined)))
        }
        return cursor
    }

    private fun consumeEmojiExtensions(text: String, start: Int): Int {
        var cursor = start
        while (cursor < text.length) {
            val cp = text.codePointAt(cursor)
            if (cp == 0xFE0E || cp == 0xFE0F || cp in 0x1F3FB..0x1F3FF || cp in 0xE0020..0xE007E || cp == 0xE007F) cursor += Character.charCount(cp)
            else break
        }
        return cursor
    }

    private fun isEmojiBase(cp: Int) = cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27FF || cp in 0x2300..0x23FF || cp in setOf(0x00A9, 0x00AE, 0x203C, 0x2049, 0x2122, 0x2139, 0x3030, 0x303D, 0x3297, 0x3299)
    private fun isHan(cp: Int) = cp == 0x3007 || cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF || cp in 0x20000..0x3134F

    /** Lexically batches at most 4096 candidates and recounts each batch for exact global frequencies. */
    private fun exactTopCounts(texts: () -> Sequence<String>, tokenize: (String, (String) -> Unit) -> Unit): List<CountedText> {
        var cursor: String? = null
        val top = mutableListOf<CountedText>()
        while (true) {
            val candidates = TreeSet<String>()
            val after = cursor
            for (text in texts()) tokenize(text) { token ->
                if ((after == null || token > after) && token !in candidates) {
                    if (candidates.size < TERM_BATCH_SIZE) candidates.add(token)
                    else if (token < candidates.last()) { candidates.pollLast(); candidates.add(token) }
                }
            }
            if (candidates.isEmpty()) break
            val counts = candidates.associateWith { 0L }.toMutableMap()
            for (text in texts()) tokenize(text) { token ->
                val count = counts[token]
                if (count != null) { require(count < MAX_SAFE_INTEGER); counts[token] = count + 1 }
            }
            for ((term, count) in counts) if (count > 0) {
                top += CountedText(term, count)
                top.sortWith(compareByDescending<CountedText> { it.count }.thenBy { it.text })
                if (top.size > MAX_ITEMS) top.removeAt(top.lastIndex)
            }
            cursor = candidates.last()
        }
        return top
    }

    private fun timeline(items: List<AnalysisDanmaku>): DanmakuTimeline {
        if (items.isEmpty()) return DanmakuTimeline(1, emptyList())
        val maxSecond = items.maxOf { it.progressMillis.coerceAtLeast(0) / 1000 }
        // Count bucket zero as well: ceil((maxSecond + 1) / MAX_BUCKETS), without Long overflow.
        val width = maxSecond / MAX_NATIVE_BUCKETS + 1
        val acc = Array((maxSecond / width + 1).toInt()) { longArrayOf(0, 0, 0, 0) }
        for (item in items) {
            val row = acc[(item.progressMillis.coerceAtLeast(0) / 1000 / width).toInt()]
            row[0] = Math.addExact(row[0], 1L)
            when (SentimentClassifier.classify(item.content)) {
                "positive" -> row[1] = Math.addExact(row[1], 1L)
                "negative" -> row[3] = Math.addExact(row[3], 1L)
                else -> row[2] = Math.addExact(row[2], 1L)
            }
        }
        return DanmakuTimeline(width, acc.mapIndexed { i, b -> DanmakuTimeBucket(i * width, b[0], b[1], b[2], b[3]) })
    }

    private fun commentHours(comments: List<AnalysisComment>): CommentHourDistribution {
        val hours = MutableList(24) { 0L }
        var known = 0L
        var missing = 0L
        for (comment in comments) {
            val timestamp = comment.createdAtSeconds
            if (timestamp == null || timestamp <= 0) { missing = Math.addExact(missing, 1L); continue }
            val hour = try { Instant.ofEpochSecond(timestamp).atZone(commentZone).hour } catch (_: RuntimeException) { missing = Math.addExact(missing, 1L); continue }
            hours[hour] = Math.addExact(hours[hour], 1L)
            known = Math.addExact(known, 1L)
        }
        return CommentHourDistribution("Asia/Shanghai", hours, known, missing)
    }
}
