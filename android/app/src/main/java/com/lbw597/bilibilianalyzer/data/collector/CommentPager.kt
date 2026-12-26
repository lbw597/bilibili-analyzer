package com.lbw597.bilibilianalyzer.data.collector

/** Bilibili x/v2/reply/main cursor pager; HTTP/WBI details live behind CommentPageSource. */
class CommentPager(
    private val source: CommentPageSource,
    private val requestExecutor: CollectorRequestExecutor = CollectorRequestExecutor(),
    private val pageLimiter: AdaptiveRateLimiter? = null,
    private val checkpointStore: CommentPageCheckpointStore = EmptyCommentPageCheckpointStore,
    private val workId: java.util.UUID? = null,
) {
    private val checkpointWorkId = workId.takeUnless { checkpointStore === EmptyCommentPageCheckpointStore }

    suspend fun collectTimeOnly(
        oid: Long,
        maxPages: Int = DEFAULT_MAX_PAGES,
        commentType: Int = VIDEO_COMMENT_TYPE,
        onProgress: ((CommentProgress) -> Unit)? = null,
        onSuspendProgress: (suspend (CommentProgress) -> Unit)? = null,
    ): CommentCollectionResult {
        require(maxPages > 0)
        val mode = fetchMode(oid, commentType, SORT_TIME, maxPages, onProgress, onSuspendProgress, expectedTotalPages = maxPages)
        if (mode.unavailable) return unavailableResult(CommentCollectionStrategy.TIME, mode.stats)
        return CommentCollectionResult(
            comments = mode.comments,
            reportedTotal = maxOf(mode.reportedTotal ?: 0, mode.comments.size.toLong()),
            strategy = CommentCollectionStrategy.TIME,
            // A bounded one-sort collection remains a sample even if that sort reached its end.
            completeness = if (mode.comments.isEmpty() && !mode.stats.endedByExplicitCursor) {
                CollectionCompleteness.UNKNOWN
            } else CollectionCompleteness.PARTIAL,
            modeStats = listOf(mode.stats),
        )
    }

    suspend fun collectMaximized(
        oid: Long,
        maxPagesPerMode: Int = DEFAULT_MAX_PAGES_PER_MODE,
        commentType: Int = VIDEO_COMMENT_TYPE,
        onProgress: ((CommentProgress) -> Unit)? = null,
        onSuspendProgress: (suspend (CommentProgress) -> Unit)? = null,
    ): CommentCollectionResult {
        require(maxPagesPerMode > 0)
        val expectedTotalPages = maxPagesPerMode * 2
        val initialProgress = CommentProgress(0, 0, SORT_TIME, expectedTotalPages = expectedTotalPages)
        onProgress?.invoke(initialProgress)
        onSuspendProgress?.invoke(initialProgress)
        val timeMode = fetchMode(oid, commentType, SORT_TIME, maxPagesPerMode, onProgress, onSuspendProgress, expectedTotalPages = expectedTotalPages)
        if (timeMode.unavailable) return unavailableResult(CommentCollectionStrategy.MAXIMIZED, timeMode.stats)
        val nextModeProgress = CommentProgress(timeMode.stats.commentsCollected, timeMode.reportedTotal ?: 0, SORT_POPULAR, timeMode.stats.pagesFetched, expectedTotalPages, timeMode.stats.pagesFetched)
        onProgress?.invoke(nextModeProgress)
        onSuspendProgress?.invoke(nextModeProgress)
        val popularMode = fetchMode(
            oid, commentType, SORT_POPULAR, maxPagesPerMode, onProgress, onSuspendProgress,
            pagesCompletedBeforeMode = timeMode.stats.pagesFetched,
            expectedTotalPages = expectedTotalPages,
        )
        if (popularMode.unavailable && timeMode.comments.isEmpty()) {
            return unavailableResult(CommentCollectionStrategy.MAXIMIZED, popularMode.stats)
        }

        val merged = mergeComments(timeMode.comments, popularMode.comments)
        val reportedTotal = maxOf(
            timeMode.reportedTotal ?: 0,
            popularMode.reportedTotal ?: 0,
            merged.size.toLong(),
        )
        val finishedProgress = CommentProgress(merged.size, reportedTotal, SORT_DONE, timeMode.stats.pagesFetched + popularMode.stats.pagesFetched, expectedTotalPages, timeMode.stats.pagesFetched + popularMode.stats.pagesFetched)
        onProgress?.invoke(finishedProgress)
        onSuspendProgress?.invoke(finishedProgress)
        return CommentCollectionResult(
            comments = merged,
            reportedTotal = reportedTotal,
            strategy = CommentCollectionStrategy.MAXIMIZED,
            completeness = if (merged.isEmpty() && !timeMode.stats.endedByExplicitCursor &&
                !popularMode.stats.endedByExplicitCursor
            ) CollectionCompleteness.UNKNOWN else CollectionCompleteness.PARTIAL,
            modeStats = listOf(timeMode.stats, popularMode.stats),
        )
    }

    /** Full collection refuses success unless Bilibili explicitly returns cursor.is_end=true. */
    suspend fun collectFull(
        oid: Long,
        commentType: Int = VIDEO_COMMENT_TYPE,
        maxPages: Int = FULL_MAX_PAGES,
        onProgress: ((CommentProgress) -> Unit)? = null,
        onSuspendProgress: (suspend (CommentProgress) -> Unit)? = null,
    ): CommentCollectionResult {
        require(maxPages > 0)
        val mode = fetchMode(oid, commentType, SORT_TIME, maxPages, onProgress, onSuspendProgress)
        if (mode.unavailable) return unavailableResult(CommentCollectionStrategy.FULL, mode.stats)
        if (!mode.stats.endedByExplicitCursor) {
            throw CommentCollectionIncompleteException(
                mode.stats.incompleteReason ?: CollectionIncompleteReason.CURSOR_MISSING,
                mode.comments.size,
            )
        }
        val total = mode.reportedTotal ?: 0
        val subReplies = mode.comments.sumOf { it.rcount }
        val covered = mode.comments.size.toLong() + subReplies
        if (total >= FULL_CHECK_MIN_TOTAL && covered < total * FULL_MIN_COVERAGE) {
            throw CommentCollectionIncompleteException(CollectionIncompleteReason.LOW_COVERAGE, mode.comments.size)
        }
        return CommentCollectionResult(
            comments = mode.comments,
            reportedTotal = maxOf(total, mode.comments.size.toLong()),
            strategy = CommentCollectionStrategy.FULL,
            completeness = CollectionCompleteness.COMPLETE,
            modeStats = listOf(mode.stats),
        )
    }

    private suspend fun fetchMode(
        oid: Long,
        commentType: Int,
        sortMode: Int,
        maxPages: Int,
        onProgress: ((CommentProgress) -> Unit)?,
        onSuspendProgress: (suspend (CommentProgress) -> Unit)?,
        pagesCompletedBeforeMode: Int = 0,
        expectedTotalPages: Int? = null,
    ): ModeResult {
        val restored = checkpointWorkId?.let { checkpointStore.load(it, oid, commentType, sortMode) }
        val commentsById = linkedMapOf<Long, CollectedComment>().apply {
            restored?.comments?.forEach { put(it.rpid, it) }
        }
        var cursor: Long? = restored?.nextCursor
        var reportedTotal: Long? = restored?.reportedTotal
        var pages = restored?.pagesFetched ?: 0
        var endedExplicitly = restored?.endedExplicitly ?: false
        var reason: CollectionIncompleteReason? = null
        var unavailable = false
        suspend fun publishProgress() {
            val estimatedPages = expectedTotalPages ?: reportedTotal?.let { total ->
                (total / COMMENTS_PER_PAGE + if (total % COMMENTS_PER_PAGE == 0L) 0L else 1L)
                    .coerceIn(1L, maxPages.toLong())
                    .toInt()
                    .coerceAtLeast(pagesCompletedBeforeMode + pages)
            }
            onProgress?.invoke(
                CommentProgress(
                    commentsById.size, reportedTotal ?: 0, sortMode,
                    pagesFetched = pagesCompletedBeforeMode + pages,
                    expectedTotalPages = estimatedPages,
                    pagesCompletedBeforeMode = pagesCompletedBeforeMode,
                ),
            )
            onSuspendProgress?.invoke(
                CommentProgress(
                    commentsById.size, reportedTotal ?: 0, sortMode,
                    pagesFetched = pagesCompletedBeforeMode + pages,
                    expectedTotalPages = estimatedPages,
                    pagesCompletedBeforeMode = pagesCompletedBeforeMode,
                ),
            )
        }
        publishProgress()

        while (!endedExplicitly && pages < maxPages) {
            if (pages > 0) pageLimiter?.waitBeforeNext()
            val page = try {
                requestExecutor.execute(pageLimiter) {
                    source.fetchPage(oid, commentType, sortMode, cursor)
                }
            } catch (failure: CollectorRequestException) {
                throw CommentCollectionIncompleteException(
                    CollectionIncompleteReason.RETRIES_EXHAUSTED,
                    commentsById.size,
                    requestFailure = failure.failure,
                )
            }
            if (page.unavailable && commentsById.isEmpty()) {
                unavailable = true
                reason = CollectionIncompleteReason.API_ERROR
                break
            }
            if (page.code != 0) {
                throw CommentCollectionIncompleteException(CollectionIncompleteReason.API_ERROR, commentsById.size)
            }
            pages++
            if (reportedTotal == null) {
                reportedTotal = page.reportedTotal ?: page.cursor?.allCount
            }

            val before = commentsById.size
            page.replies.forEach { comment ->
                val existing = commentsById[comment.rpid]
                commentsById[comment.rpid] = if (existing == null) comment else preferComment(existing, comment)
            }
            if (page.replies.isNotEmpty() && commentsById.size == before) {
                reason = CollectionIncompleteReason.DUPLICATE_PAGE
                break
            }
            val pageCursor = page.cursor
            val next = pageCursor?.next
            val pageEnded = pageCursor?.isEnd == true
            val canAdvance = next != null && next > 0 && next != cursor
            val durableNext = if (pageEnded) null else next?.takeIf { it > 0 }
            if ((pageEnded || canAdvance) && checkpointWorkId != null) {
                val saved = checkpointStore.save(
                    checkpointWorkId,
                    oid,
                    commentType,
                    sortMode,
                    CommentPageCheckpoint(
                        nextCursor = durableNext,
                        reportedTotal = reportedTotal,
                        pagesFetched = pages,
                        endedExplicitly = pageEnded,
                        comments = commentsById.values.sortedByDescending { it.ctime },
                    ),
                )
                if (!saved) {
                    throw CommentCollectionIncompleteException(
                        CollectionIncompleteReason.CHECKPOINT_WRITE_FAILED,
                        commentsById.size,
                    )
                }
            }
            publishProgress()

            if (pageEnded) {
                endedExplicitly = true
                break
            }
            if (pageCursor == null) {
                reason = CollectionIncompleteReason.CURSOR_MISSING
                break
            }
            if (next == null || next <= 0) {
                reason = CollectionIncompleteReason.CURSOR_MISSING
                break
            }
            if (cursor != null && next == cursor) {
                reason = CollectionIncompleteReason.CURSOR_STALLED
                break
            }
            cursor = next
        }

        if (!endedExplicitly && reason == null) reason = CollectionIncompleteReason.PAGE_LIMIT_REACHED
        val completeness = when {
            unavailable -> CollectionCompleteness.UNKNOWN
            endedExplicitly -> CollectionCompleteness.COMPLETE
            commentsById.isEmpty() && reason == CollectionIncompleteReason.CURSOR_MISSING -> CollectionCompleteness.UNKNOWN
            else -> CollectionCompleteness.PARTIAL
        }
        val ordered = commentsById.values.sortedByDescending { it.ctime }
        val stats = CommentModeStats(
            sortMode = sortMode,
            pagesFetched = pages,
            commentsCollected = ordered.size,
            reportedTotal = reportedTotal,
            endedByExplicitCursor = endedExplicitly,
            completeness = completeness,
            incompleteReason = reason,
        )
        return ModeResult(ordered, reportedTotal, stats, unavailable)
    }

    private fun unavailableResult(strategy: CommentCollectionStrategy, stats: CommentModeStats) =
        CommentCollectionResult(
            comments = emptyList(),
            reportedTotal = stats.reportedTotal ?: 0,
            strategy = strategy,
            completeness = CollectionCompleteness.UNKNOWN,
            modeStats = listOf(stats),
            unavailable = true,
        )

    private data class ModeResult(
        val comments: List<CollectedComment>,
        val reportedTotal: Long?,
        val stats: CommentModeStats,
        val unavailable: Boolean,
    )

    private companion object {
        const val VIDEO_COMMENT_TYPE = 1
        const val SORT_TIME = 2
        const val SORT_POPULAR = 3
        const val SORT_DONE = 0
        const val DEFAULT_MAX_PAGES = 100
        const val DEFAULT_MAX_PAGES_PER_MODE = 100
        const val FULL_MAX_PAGES = 100_000
        const val FULL_CHECK_MIN_TOTAL = 100
        const val FULL_MIN_COVERAGE = 0.5
        const val COMMENTS_PER_PAGE = 20L
    }
}

data class CommentProgress(
    val collected: Int,
    val reportedTotal: Long,
    val sortMode: Int,
    val pagesFetched: Int = 0,
    val expectedTotalPages: Int? = null,
    val pagesCompletedBeforeMode: Int = 0,
)

/** Same de-dup preference as comments._dedup_comments: larger rcount/reply preview, OR UP reply. */
fun mergeComments(vararg lists: List<CollectedComment>): List<CollectedComment> {
    val merged = linkedMapOf<Long, CollectedComment>()
    lists.forEach { list ->
        list.forEach { incoming ->
            val existing = merged[incoming.rpid]
            merged[incoming.rpid] = if (existing == null) incoming else preferComment(existing, incoming)
        }
    }
    return merged.values.sortedByDescending { it.ctime }
}

private fun preferComment(existing: CollectedComment, incoming: CollectedComment): CollectedComment {
    val keepIncoming = incoming.rcount > existing.rcount || incoming.replies.size > existing.replies.size
    val chosen = if (keepIncoming) incoming else existing
    return if (chosen.upReplied == (existing.upReplied || incoming.upReplied)) chosen
    else chosen.copy(upReplied = existing.upReplied || incoming.upReplied)
}
