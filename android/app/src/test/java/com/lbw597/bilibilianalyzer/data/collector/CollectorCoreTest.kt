package com.lbw597.bilibilianalyzer.data.collector

import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class CollectorCoreTest {
    @Test
    fun commentProgressReportsActualPagesAndASeparateSortBudget() = runBlocking {
        val progress = mutableListOf<CommentProgress>()
        val source = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(comment(1)), reportedTotal = 20,
                cursor = CommentCursor(next = 0, isEnd = true, isBegin = true, allCount = 20))),
            Triple(3, null, CommentPage(replies = listOf(comment(2)), reportedTotal = 20,
                cursor = CommentCursor(next = 0, isEnd = true, isBegin = true, allCount = 20))),
        ))

        CommentPager(source).collectMaximized(42, maxPagesPerMode = 3, onProgress = progress::add)

        assertTrue(progress.any { it.sortMode == 2 && it.pagesFetched == 1 && it.expectedTotalPages == 6 })
        assertTrue(progress.any { it.sortMode == 3 && it.pagesFetched == 1 && it.pagesCompletedBeforeMode == 1 })
        assertEquals(2, progress.last().pagesFetched)
        assertEquals(6, progress.last().expectedTotalPages)
    }

    @Test
    fun fullCollectionEstimatesRemainingPagesOnlyAfterApiReportsTotal() = runBlocking {
        val progress = mutableListOf<CommentProgress>()
        val source = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(comment(1)), reportedTotal = 41,
                cursor = CommentCursor(next = 7, isEnd = false, isBegin = true, allCount = 41))),
            Triple(2, 7L, CommentPage(replies = listOf(comment(2)), reportedTotal = 41,
                cursor = CommentCursor(next = 0, isEnd = true, isBegin = false, allCount = 41))),
        ))

        CommentPager(source).collectFull(42, onProgress = progress::add)

        assertEquals(null, progress.first().expectedTotalPages)
        assertTrue(progress.any { it.pagesFetched == 1 && it.expectedTotalPages == 3 })
        assertEquals(2, progress.last().pagesFetched)
        assertEquals(3, progress.last().expectedTotalPages)
    }

    @Test
    fun fullCollectionUsesPythonCommentFieldsAndRequiresExplicitEndMarker() = runBlocking {
        val synthetic = comment(
            rpid = 1001,
            oid = 9001,
            mid = 77,
            memberName = "合成用户",
            content = "合成评论内容",
            ctime = 1_700_000_000,
            like = 9,
            rcount = 49,
            upReplied = true,
        )
        val source = QueuePageSource(listOf(
            Triple(2, null, CommentPage(
                replies = listOf(synthetic),
                reportedTotal = 100,
                cursor = CommentCursor(next = 0, isEnd = true, isBegin = true, allCount = 100),
            )),
        ))

        val result = CommentPager(source).collectFull(9001)

        assertEquals(CommentCollectionStrategy.FULL, result.strategy)
        assertEquals(CollectionCompleteness.COMPLETE, result.completeness)
        assertEquals(100L, result.reportedTotal)
        assertEquals(synthetic, result.comments.single())
        assertEquals(2, source.calls.single().sortMode)

        val unknownEnd = CommentPager(QueuePageSource(listOf(
            Triple(2, null, CommentPage(
                replies = listOf(synthetic), reportedTotal = 100,
                cursor = CommentCursor(next = 0, isEnd = null, isBegin = true, allCount = 100),
            )),
        )))
        val incomplete = assertThrows(CommentCollectionIncompleteException::class.java) {
            runBlocking { unknownEnd.collectFull(9001) }
        }
        assertEquals(CollectionIncompleteReason.CURSOR_MISSING, incomplete.reason)
        assertEquals(1, incomplete.collectedCount)
    }

    @Test
    fun maximizedCollectionMergesModesByRpidAndKeepsRicherPythonRecord() = runBlocking {
        val older = comment(1, ctime = 100, rcount = 2, upReplied = false)
        val richer = comment(1, ctime = 100, rcount = 5, upReplied = true,
            replies = listOf(reply(41, parentRpid = 1), reply(42, parentRpid = 1)))
        val timeOnly = comment(2, ctime = 200)
        val popularOnly = comment(3, ctime = 300)
        val source = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(older, timeOnly), reportedTotal = 20,
                cursor = CommentCursor(0, true, true, 20))),
            Triple(3, null, CommentPage(replies = listOf(richer, popularOnly), reportedTotal = 18,
                cursor = CommentCursor(0, true, true, 18))),
        ))

        val result = CommentPager(source).collectMaximized(oid = 42, maxPagesPerMode = 3)

        assertEquals(CommentCollectionStrategy.MAXIMIZED, result.strategy)
        assertEquals(CollectionCompleteness.PARTIAL, result.completeness)
        assertEquals(3, result.comments.size)
        assertEquals(listOf(3L, 2L, 1L), result.comments.mapNotNull { it.rpid.takeIf { id -> id != 0L } }
            .take(3))
        val merged = result.comments.single { it.rpid == 1L }
        assertEquals(5L, merged.rcount)
        assertEquals(2, merged.replies.size)
        assertTrue(merged.upReplied)
        assertEquals(2, result.modeStats.map { it.sortMode }.distinct().size)
        assertEquals(20L, result.reportedTotal)
    }

    @Test
    fun maximizedPageBudgetIsAppliedIndependentlyToBothSequentialSortModes() = runBlocking {
        var callCount = 0
        val source = CommentPageSource { _, _, sortMode, cursor ->
            callCount++
            CommentPage(
                replies = listOf(comment(rpid = sortMode.toLong() * 1_000 + callCount)),
                reportedTotal = 10_000,
                cursor = CommentCursor(
                    next = (cursor ?: 0L) + 1,
                    isEnd = false,
                    isBegin = cursor == null,
                    allCount = 10_000,
                ),
            )
        }

        val result = CommentPager(source).collectMaximized(oid = 42, maxPagesPerMode = 20)

        assertEquals(40, callCount)
        assertEquals(listOf(20, 20), result.modeStats.map { it.pagesFetched })
        assertEquals(listOf(2, 3), result.modeStats.map { it.sortMode })
        assertEquals(CollectionIncompleteReason.PAGE_LIMIT_REACHED, result.modeStats[0].incompleteReason)
        assertEquals(CollectionCompleteness.PARTIAL, result.completeness)
    }

    @Test
    fun timeSampleAndPageLimitNeverClaimComplete() = runBlocking {
        val first = CommentPage(
            replies = listOf(comment(1)),
            reportedTotal = 90,
            cursor = CommentCursor(next = 55, isEnd = false, isBegin = true, allCount = 90),
        )
        val result = CommentPager(QueuePageSource(listOf(Triple(2, null, first)))).collectTimeOnly(7, maxPages = 1)
        assertEquals(CollectionCompleteness.PARTIAL, result.completeness)
        assertEquals(CollectionIncompleteReason.PAGE_LIMIT_REACHED, result.modeStats.single().incompleteReason)
        assertFalse(result.modeStats.single().endedByExplicitCursor)
    }

    @Test
    fun pageCheckpointRestoresCursorAndCommentsAfterPagerRecreation() = runBlocking {
        val workId = UUID.randomUUID()
        val root = Files.createTempDirectory("comment-pager-resume-test").toFile()
        try {
            val store = FileCommentPageCheckpointStore(root)
            val firstComment = comment(101, oid = 9001, content = "first-page")
            val firstCalls = mutableListOf<Long?>()
            val interrupted = CommentPageSource { _, _, _, cursor ->
                firstCalls += cursor
                if (cursor == null) CommentPage(
                    replies = listOf(firstComment),
                    reportedTotal = 2,
                    cursor = CommentCursor(11, false, true, 2),
                ) else throw CollectorRequestException(CollectorRequestFailure.TRANSPORT)
            }
            val failure = assertThrows(CommentCollectionIncompleteException::class.java) {
                runBlocking {
                    CommentPager(
                        interrupted,
                        requestExecutor = CollectorRequestExecutor(CollectorSleeper { }),
                        checkpointStore = store,
                        workId = workId,
                    ).collectFull(9001)
                }
            }
            assertEquals(CollectionIncompleteReason.RETRIES_EXHAUSTED, failure.reason)
            assertEquals(CollectorRequestFailure.TRANSPORT, failure.requestFailure)
            assertEquals(listOf(null) + List(CollectorRetryPolicy.MAX_NETWORK_RETRIES + 1) { 11L }, firstCalls)

            val resumedCalls = mutableListOf<Long?>()
            val resumed = CommentPageSource { _, _, _, cursor ->
                resumedCalls += cursor
                assertEquals(11L, cursor)
                CommentPage(
                    replies = listOf(comment(102, oid = 9001, content = "second-page")),
                    reportedTotal = 2,
                    cursor = CommentCursor(0, true, false, 2),
                )
            }
            val result = CommentPager(
                resumed,
                checkpointStore = FileCommentPageCheckpointStore(root),
                workId = workId,
            ).collectFull(9001)

            assertEquals(listOf(11L), resumedCalls)
            assertEquals(listOf("second-page", "first-page"), result.comments.map { it.content })
            assertEquals(2, result.modeStats.single().pagesFetched)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun endedCheckpointDoesNotRestartFromTheFirstCommentPage() = runBlocking {
        val workId = UUID.randomUUID()
        val root = Files.createTempDirectory("comment-pager-ended-test").toFile()
        try {
            val store = FileCommentPageCheckpointStore(root)
            val saved = CommentPageCheckpoint(
                nextCursor = null,
                reportedTotal = 1,
                pagesFetched = 1,
                endedExplicitly = true,
                comments = listOf(comment(103, oid = 9001)),
            )
            assertTrue(store.save(workId, 9001, 1, 2, saved))
            var requests = 0
            val source = CommentPageSource { _, _, _, _ ->
                requests++
                throw AssertionError("Ended checkpoint must not fetch another page")
            }

            val result = CommentPager(source, checkpointStore = store, workId = workId).collectFull(9001)

            assertEquals(0, requests)
            assertEquals(listOf(103L), result.comments.map { it.rpid })
            assertEquals(CollectionCompleteness.COMPLETE, result.completeness)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun duplicateEndedPageDoesNotAdvanceTheDurableCursor() = runBlocking {
        val workId = UUID.randomUUID()
        val root = Files.createTempDirectory("comment-pager-duplicate-ended-test").toFile()
        try {
            val store = FileCommentPageCheckpointStore(root)
            val repeated = comment(104, oid = 9001)
            val source = QueuePageSource(listOf(
                Triple(2, null, CommentPage(replies = listOf(repeated), reportedTotal = 2,
                    cursor = CommentCursor(11, false, true, 2))),
                Triple(2, 11L, CommentPage(replies = listOf(repeated), reportedTotal = 2,
                    cursor = CommentCursor(0, true, false, 2))),
            ))

            val failure = assertThrows(CommentCollectionIncompleteException::class.java) {
                runBlocking { CommentPager(source, checkpointStore = store, workId = workId).collectFull(9001) }
            }

            assertEquals(CollectionIncompleteReason.DUPLICATE_PAGE, failure.reason)
            val durable = FileCommentPageCheckpointStore(root).load(workId, 9001, 1, 2)!!
            assertEquals(11L, durable.nextCursor)
            assertEquals(1, durable.pagesFetched)
            assertFalse(durable.endedExplicitly)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun emptyCheckpointStoreDisablesPersistenceEvenWithAnExistingWorkId() = runBlocking {
        val source = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(comment(106, oid = 9001)), reportedTotal = 1,
                cursor = CommentCursor(0, true, true, 1))),
        ))

        val result = CommentPager(source, workId = UUID.randomUUID()).collectFull(9001)

        assertEquals(CollectionCompleteness.COMPLETE, result.completeness)
        assertEquals(listOf(106L), result.comments.map { it.rpid })
        assertEquals(1, source.calls.size)
    }

    @Test
    fun checkpointWriteFailureStopsBeforeFetchingTheNextPage() = runBlocking {
        val source = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(comment(105, oid = 9001)), reportedTotal = 2,
                cursor = CommentCursor(11, false, true, 2))),
        ))

        val rejectingStore = object : CommentPageCheckpointStore by EmptyCommentPageCheckpointStore {
            override fun save(
                workId: UUID, videoAid: Long, commentType: Int, sortMode: Int, checkpoint: CommentPageCheckpoint,
            ) = false
        }
        val failure = assertThrows(CommentCollectionIncompleteException::class.java) {
            runBlocking {
                CommentPager(source, checkpointStore = rejectingStore, workId = UUID.randomUUID())
                    .collectFull(9001)
            }
        }

        assertEquals(CollectionIncompleteReason.CHECKPOINT_WRITE_FAILED, failure.reason)
        assertEquals(1, source.calls.size)
    }

    @Test
    fun duplicatePageStalledCursorAndClosedCommentsAreAccountedFor() = runBlocking {
        val repeated = comment(5)
        val duplicateSource = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(repeated), reportedTotal = 2,
                cursor = CommentCursor(11, false, true, 2))),
            Triple(2, 11L, CommentPage(replies = listOf(repeated), reportedTotal = 2,
                cursor = CommentCursor(11, false, false, 2))),
        ))
        val duplicate = CommentPager(duplicateSource).collectTimeOnly(1, maxPages = 5)
        assertEquals(CollectionIncompleteReason.DUPLICATE_PAGE, duplicate.modeStats.single().incompleteReason)
        assertEquals(1, duplicate.comments.size)

        val stalledSource = QueuePageSource(listOf(
            Triple(2, null, CommentPage(replies = listOf(repeated), reportedTotal = 1,
                cursor = CommentCursor(12, false, true, 1))),
            Triple(2, 12L, CommentPage(reportedTotal = 1,
                cursor = CommentCursor(12, false, false, 1))),
        ))
        val stalled = CommentPager(stalledSource).collectTimeOnly(1, maxPages = 5)
        assertEquals(CollectionIncompleteReason.CURSOR_STALLED, stalled.modeStats.single().incompleteReason)

        val unavailable = CommentPager(QueuePageSource(listOf(
            Triple(2, null, CommentPage(code = 12002)),
        ))).collectFull(1)
        assertTrue(unavailable.unavailable)
        assertEquals(CollectionCompleteness.UNKNOWN, unavailable.completeness)
    }

    @Test
    fun requestRetryUsesPythonBackoffWithoutSurfacingTransportText() = runBlocking {
        val waits = mutableListOf<Long>()
        val sleeper = CollectorSleeper { waits += it }
        var calls = 0
        val source = CommentPageSource { _, _, _, _ ->
            calls++
            if (calls == 1) throw CollectorRequestException(CollectorRequestFailure.TRANSPORT)
            CommentPage(replies = listOf(comment(9)), reportedTotal = 1,
                cursor = CommentCursor(0, true, true, 1))
        }
        val limiter = AdaptiveRateLimiter(baseDelayMillis = 500, jitterFraction = 0.0,
            sleeper = sleeper, randomUnit = { 0.5 })
        val result = CommentPager(source, CollectorRequestExecutor(sleeper), limiter).collectFull(8)

        assertEquals(2, calls)
        assertEquals(listOf(15_000L), waits)
        assertEquals(CollectionCompleteness.COMPLETE, result.completeness)
        assertEquals(1L, limiter.stats().totalFailures)
        assertEquals(1L, limiter.stats().totalSuccesses)
        assertEquals(500L, limiter.currentDelayMillis())
        assertNull(CollectorRetryPolicy.delayMillis(CollectorRequestFailure.TRANSPORT, 7))
        assertEquals(40_000L, CollectorRetryPolicy.delayMillis(CollectorRequestFailure.RATE_LIMIT_412, 1))
        assertEquals(20_000L, CollectorRetryPolicy.delayMillis(CollectorRequestFailure.BLOCKED_403, 1))
    }

    @Test
    fun protobufFieldNumbersWireTypesGzipAndSixMinuteBoundariesMatchPython() {
        val element = ByteArrayOutputStream().apply {
            write(varintField(1, 123))
            write(varintField(2, 456_789))
            write(varintField(3, 1))
            write(varintField(4, 25))
            write(varintField(5, 0x12ABEF))
            write(bytesField(6, "synthetic-mid-hash".toByteArray()))
            write(bytesField(7, "合成弹幕".toByteArray()))
            write(varintField(8, 1_700_000_001))
            write(varintField(9, 7))
            write(bytesField(10, "fade-in".toByteArray()))
            write(varintField(11, 2))
            write(varintField(12, 88)) // unknown varint must be skipped
            write(((13L shl 3) or 5L).let(::encodeVarint) + byteArrayOf(1, 2, 3, 4))
            write(((14L shl 3) or 1L).let(::encodeVarint) + ByteArray(8))
        }.toByteArray()
        val segment = bytesField(1, element)
        val parsed = DanmakuProtoReader(segment).parseSegment().single()

        assertEquals(123L, parsed.id)
        assertEquals(456_789L, parsed.progress)
        assertEquals(1L, parsed.mode)
        assertEquals(25L, parsed.fontsize)
        assertEquals(0x12ABEFL, parsed.color)
        assertEquals("synthetic-mid-hash", parsed.midHash)
        assertEquals("合成弹幕", parsed.content)
        assertEquals(1_700_000_001L, parsed.ctime)
        assertEquals(7L, parsed.weight)
        assertEquals("fade-in", parsed.action)
        assertEquals(2L, parsed.pool)

        val gzip = ByteArrayOutputStream().use { output ->
            GZIPOutputStream(output).use { it.write(segment) }
            output.toByteArray()
        }
        assertTrue(decodeDanmakuSegment(gzip)!!.contentEquals(segment))
        assertTrue(decodeDanmakuSegment(segment)!!.contentEquals(segment))
        assertNull(decodeDanmakuSegment("{\"code\":-412}".toByteArray()))
        assertNull(decodeDanmakuSegment(byteArrayOf()))
        assertEquals(1, danmakuSegmentCount(0))
        assertEquals(1, danmakuSegmentCount(360))
        assertEquals(2, danmakuSegmentCount(361))
        assertEquals(2, danmakuSegmentCount(720))
    }

    @Test
    fun malformedProtobufLengthAndVarintAreRejected() {
        assertThrows(DanmakuProtoFormatException::class.java) {
            DanmakuProtoReader(byteArrayOf(0x0A, 0x05, 0x01)).parseSegment()
        }
        assertThrows(DanmakuProtoFormatException::class.java) {
            DanmakuProtoReader(ByteArray(11) { 0x80.toByte() }).parseSegment()
        }
    }

    private fun comment(
        rpid: Long,
        oid: Long = 10,
        mid: Long = 20,
        memberName: String = "synthetic-user",
        content: String = "synthetic-comment-$rpid",
        ctime: Long = 1_000 + rpid,
        like: Long = 3,
        rcount: Long = 0,
        replies: List<CollectedCommentReply> = emptyList(),
        upReplied: Boolean = false,
    ) = CollectedComment(rpid, oid, mid, memberName, content, ctime, like, rcount, replies, upReplied)

    private fun reply(rpid: Long, parentRpid: Long) =
        CollectedCommentReply(rpid, 50, "synthetic-replier", "synthetic-reply", 2_000, 1, parentRpid)

    private class QueuePageSource(pages: List<Triple<Int, Long?, CommentPage>>) : CommentPageSource {
        private val responses = pages.toMutableList()
        val calls = mutableListOf<Call>()

        override suspend fun fetchPage(oid: Long, commentType: Int, sortMode: Int, cursor: Long?): CommentPage {
            calls += Call(oid, commentType, sortMode, cursor)
            val index = responses.indexOfFirst { it.first == sortMode && it.second == cursor }
            if (index < 0) throw AssertionError("Unexpected synthetic request mode=$sortMode cursor=$cursor")
            return responses.removeAt(index).third
        }
    }

    private data class Call(val oid: Long, val commentType: Int, val sortMode: Int, val cursor: Long?)

    private fun varintField(fieldNumber: Long, value: Long): ByteArray =
        encodeVarint(fieldNumber shl 3) + encodeVarint(value)

    private fun bytesField(fieldNumber: Long, value: ByteArray): ByteArray =
        encodeVarint((fieldNumber shl 3) or 2) + encodeVarint(value.size.toLong()) + value

    private fun encodeVarint(value: Long): ByteArray {
        val output = ByteArrayOutputStream()
        var remaining = value
        while ((remaining and -128L) != 0L) {
            output.write(((remaining and 0x7F) or 0x80).toInt())
            remaining = remaining ushr 7
        }
        output.write(remaining.toInt())
        return output.toByteArray()
    }
}
