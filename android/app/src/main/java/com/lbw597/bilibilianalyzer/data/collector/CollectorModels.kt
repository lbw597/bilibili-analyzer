package com.lbw597.bilibilianalyzer.data.collector

/** Domain representation of Python comments.Comment, excluding transport JSON details. */
data class CollectedComment(
    val rpid: Long,
    val oid: Long,
    val mid: Long,
    val memberName: String,
    val content: String,
    val ctime: Long,
    val like: Long,
    val rcount: Long,
    val replies: List<CollectedCommentReply> = emptyList(),
    val upReplied: Boolean = false,
)

data class CollectedCommentReply(
    val rpid: Long,
    val mid: Long,
    val memberName: String,
    val content: String,
    val ctime: Long,
    val like: Long,
    val parentRpid: Long,
)

data class CommentCursor(
    val next: Long?,
    val isEnd: Boolean?,
    val isBegin: Boolean?,
    val allCount: Long? = null,
)

/** One decoded response from x/v2/reply/main. Raw JSON and user data stay outside errors/logs. */
data class CommentPage(
    val code: Int = 0,
    val replies: List<CollectedComment> = emptyList(),
    val reportedTotal: Long? = null,
    val cursor: CommentCursor? = null,
) {
    val unavailable: Boolean get() = code in UNAVAILABLE_COMMENT_CODES

    companion object {
        // Same codes as comments.COMMENTS_UNAVAILABLE_CODES.
        val UNAVAILABLE_COMMENT_CODES = setOf(12002, 12061, -404)
    }
}

fun interface CommentPageSource {
    /** cursor=null means the first page; sortMode 2=time and 3=popular. */
    suspend fun fetchPage(oid: Long, commentType: Int, sortMode: Int, cursor: Long?): CommentPage
}

enum class CommentCollectionStrategy { TIME, MAXIMIZED, FULL }
enum class CollectionCompleteness { COMPLETE, PARTIAL, UNKNOWN }

enum class CollectionIncompleteReason {
    PAGE_LIMIT_REACHED,
    CURSOR_MISSING,
    CURSOR_STALLED,
    DUPLICATE_PAGE,
    API_ERROR,
    RETRIES_EXHAUSTED,
    LOW_COVERAGE,
    CHECKPOINT_WRITE_FAILED,
}

data class CommentModeStats(
    val sortMode: Int,
    val pagesFetched: Int,
    val commentsCollected: Int,
    val reportedTotal: Long?,
    val endedByExplicitCursor: Boolean,
    val completeness: CollectionCompleteness,
    val incompleteReason: CollectionIncompleteReason? = null,
)

data class CommentCollectionResult(
    val comments: List<CollectedComment>,
    val reportedTotal: Long,
    val strategy: CommentCollectionStrategy,
    val completeness: CollectionCompleteness,
    val modeStats: List<CommentModeStats>,
    val unavailable: Boolean = false,
)

/** Safe error with no response body, comment text, Cookie, or transport exception message. */
class CommentCollectionIncompleteException(
    val reason: CollectionIncompleteReason,
    val collectedCount: Int,
    val requestFailure: CollectorRequestFailure? = null,
) : IllegalStateException("Comment collection incomplete: $reason ($collectedCount collected)")

enum class CollectorRequestFailure { RATE_LIMIT_412, BLOCKED_403, TRANSPORT }

/** Network adapters map failures to this type without attaching server response text. */
class CollectorRequestException(val failure: CollectorRequestFailure) : RuntimeException(failure.name)
