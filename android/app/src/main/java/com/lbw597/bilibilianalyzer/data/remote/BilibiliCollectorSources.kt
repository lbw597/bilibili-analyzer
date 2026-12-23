package com.lbw597.bilibilianalyzer.data.remote

import com.lbw597.bilibilianalyzer.data.collector.CommentCursor
import com.lbw597.bilibilianalyzer.data.collector.CommentPage
import com.lbw597.bilibilianalyzer.data.collector.CommentPageSource
import com.lbw597.bilibilianalyzer.data.collector.CollectedComment
import com.lbw597.bilibilianalyzer.data.collector.CollectedCommentReply
import com.lbw597.bilibilianalyzer.data.collector.CollectedDanmaku
import com.lbw597.bilibilianalyzer.data.collector.CollectorRequestException
import com.lbw597.bilibilianalyzer.data.collector.CollectorRequestFailure
import com.lbw597.bilibilianalyzer.data.collector.DanmakuProtoFormatException
import com.lbw597.bilibilianalyzer.data.collector.DanmakuProtoReader
import com.lbw597.bilibilianalyzer.data.collector.DanmakuSegmentCheckpointStore
import com.lbw597.bilibilianalyzer.data.collector.EmptyDanmakuSegmentCheckpointStore
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.coroutines.delay
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPInputStream

data class DanmakuViewMetadata(
    val segmentCount: Long,
    val pageSize: Long,
    val hasSpecial: Boolean,
)

fun interface DanmakuRetrySleeper {
    suspend fun sleep(millis: Long)
}

private object CoroutineDanmakuRetrySleeper : DanmakuRetrySleeper {
    override suspend fun sleep(millis: Long) { delay(millis) }
}

/** Adapter for x/v2/reply/main. It maps only the domain page and never logs user text or Cookie. */
class BilibiliCommentPageSource(
    private val api: BilibiliApi,
) : CommentPageSource {
    override suspend fun fetchPage(
        oid: Long,
        commentType: Int,
        sortMode: Int,
        cursor: Long?,
    ): CommentPage {
        try {
            val query = linkedMapOf(
                "oid" to oid.toString(),
                "type" to commentType.toString(),
                "mode" to sortMode.toString(),
                "ps" to PAGE_SIZE.toString(),
                "pn" to "1",
            )
            cursor?.takeIf { it > 0 }?.let { query["next"] = it.toString() }
            val envelope = api.getEnvelope(
                COMMENT_MAIN_PATH,
                query,
                signed = true,
                allowApiErrors = true,
            )
            return BilibiliCollectorJson.parseCommentPage(envelope.toString(), fallbackOid = oid)
        } catch (error: BilibiliApiException) {
            throw error.toCollectorRequestException()
        } catch (error: CancellationException) {
            throw error
        } catch (error: CollectorRequestException) {
            throw error
        } catch (_: Exception) {
            // Do not retain response payloads, comment text or transport messages in collector errors.
            throw CollectorRequestException(CollectorRequestFailure.TRANSPORT)
        }
    }

    private companion object {
        const val COMMENT_MAIN_PATH = "/x/v2/reply/main"
        const val PAGE_SIZE = 20
    }
}

/** Adapter for the danmaku view metadata and binary six-minute protobuf segment endpoints. */
class BilibiliDanmakuSource(
    private val api: BilibiliApi,
    private val retrySleeper: DanmakuRetrySleeper = CoroutineDanmakuRetrySleeper,
    private val checkpointStore: DanmakuSegmentCheckpointStore = EmptyDanmakuSegmentCheckpointStore,
) {
    suspend fun fetchView(oid: Long): DanmakuViewMetadata {
        require(oid > 0) { "oid must be positive" }
        try {
            val envelope = api.getEnvelope(
                DANMAKU_VIEW_PATH,
                mapOf("oid" to oid.toString()),
                signed = false,
                allowApiErrors = true,
            )
            return BilibiliCollectorJson.parseDanmakuView(envelope.toString())
        } catch (error: BilibiliApiException) {
            throw error
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili danmaku metadata is invalid")
        }
    }

    suspend fun fetchSegment(oid: Long, segmentIndex: Int): List<CollectedDanmaku> {
        require(oid > 0) { "oid must be positive" }
        require(segmentIndex > 0) { "segmentIndex must be positive" }
        return fetchParsedSegment(oid, segmentIndex).items
    }

    /** Worker-aware path: a valid cached result avoids the network request entirely. */
    suspend fun fetchSegment(
        workId: UUID,
        videoAid: Long,
        cid: Long,
        segmentIndex: Int,
    ): List<CollectedDanmaku> {
        require(videoAid > 0 && cid > 0 && segmentIndex > 0) { "segment identity must be positive" }
        checkpointStore.load(workId, videoAid, cid, segmentIndex)?.let { return it }
        val fetched = fetchParsedSegment(cid, segmentIndex)
        if (fetched.persistable) checkpointStore.save(workId, videoAid, cid, segmentIndex, fetched.items)
        return fetched.items
    }

    /** Lets the worker skip rate-limit delay as well as network work for an already restored segment. */
    fun loadCheckpointedSegment(workId: UUID, videoAid: Long, cid: Long, segmentIndex: Int): List<CollectedDanmaku>? {
        require(videoAid > 0 && cid > 0 && segmentIndex > 0) { "segment identity must be positive" }
        return checkpointStore.load(workId, videoAid, cid, segmentIndex)
    }

    private suspend fun fetchParsedSegment(oid: Long, segmentIndex: Int): ParsedSegment {
        val response = fetchSegmentBytesWithRetry(oid, segmentIndex)
        val raw = response.bytes
        if (raw.isEmpty()) return ParsedSegment(emptyList(), response.persistable)
        if (raw.first() == '{'.code.toByte()) {
            val error = BilibiliCollectorJson.parseBinaryError(raw)
            if (error != null) throw error
            return ParsedSegment(emptyList(), response.persistable)
        }
        val decoded = decodeBoundedSegment(raw)
        val items = try {
            DanmakuProtoReader(decoded).parseSegment()
        } catch (_: DanmakuProtoFormatException) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili danmaku segment is invalid")
        }
        return ParsedSegment(items, response.persistable)
    }

    private suspend fun fetchSegmentBytesWithRetry(oid: Long, segmentIndex: Int): SegmentResponse {
        val query = mapOf("oid" to oid.toString(), "type" to "1", "segment_index" to segmentIndex.toString())
        repeat(MAX_SEGMENT_ATTEMPTS) { attemptIndex ->
            try {
                return SegmentResponse(api.getBytes(DANMAKU_SEGMENT_PATH, query), persistable = true)
            } catch (error: BilibiliApiException) {
                if (error.httpStatus == 304 || error.httpStatus == 404) {
                    return SegmentResponse(byteArrayOf(), persistable = false)
                }
                if (!error.isTransientSegmentFailure() || attemptIndex == MAX_SEGMENT_ATTEMPTS - 1) throw error
                retrySleeper.sleep(RETRY_DELAYS_MILLIS[attemptIndex])
            }
        }
        error("Unreachable segment retry state")
    }

    private data class SegmentResponse(val bytes: ByteArray, val persistable: Boolean)
    private data class ParsedSegment(val items: List<CollectedDanmaku>, val persistable: Boolean)

    private fun decodeBoundedSegment(raw: ByteArray): ByteArray {
        if (raw.size < 2 || raw[0] != GZIP_MAGIC_0 || raw[1] != GZIP_MAGIC_1) return raw
        try {
            GZIPInputStream(ByteArrayInputStream(raw)).use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (output.size() + count > MAX_DECOMPRESSED_SEGMENT_BYTES) {
                        throw BilibiliApiException(
                            BilibiliFailureKind.MALFORMED_RESPONSE,
                            "Danmaku segment exceeds the decompressed size limit",
                        )
                    }
                    output.write(buffer, 0, count)
                }
                return output.toByteArray()
            }
        } catch (error: BilibiliApiException) {
            throw error
        } catch (_: IOException) {
            // The desktop accepts uncompressed protobuf when gzip decoding fails.
            return raw
        }
    }

    private companion object {
        const val DANMAKU_VIEW_PATH = "/x/v2/dm/web/view"
        const val DANMAKU_SEGMENT_PATH = "/x/v2/dm/web/seg.so"
        const val GZIP_MAGIC_0: Byte = 0x1f
        const val GZIP_MAGIC_1: Byte = -117
        const val MAX_DECOMPRESSED_SEGMENT_BYTES = 8 * 1024 * 1024
        const val MAX_SEGMENT_ATTEMPTS = 3
        val RETRY_DELAYS_MILLIS = longArrayOf(1_000, 2_000)
    }
}

private fun BilibiliApiException.isTransientSegmentFailure(): Boolean = when (kind) {
    BilibiliFailureKind.NETWORK, BilibiliFailureKind.SERVER, BilibiliFailureKind.RATE_LIMITED -> true
    else -> httpStatus == 412 || httpStatus == 429 || httpStatus in 500..599
}

internal object BilibiliCollectorJson {
    fun parseCommentPage(json: String, fallbackOid: Long): CommentPage {
        val root = parseRoot(json)
        val code = root.requiredCode("comment page")
        if (code != 0) return CommentPage(code = code)
        val data = root.obj("data", "comment page")
        val page = data.optionalObj("page")
        val rawCursor = data.optionalObj("cursor")
        val cursor = rawCursor?.let {
            CommentCursor(
                next = it.optionalLong("next"),
                isEnd = it.optionalBoolean("is_end"),
                isBegin = it.optionalBoolean("is_begin"),
                allCount = it.optionalLong("all_count"),
            )
        }
        val replies = data.arrayOrEmpty("replies").mapIndexed { index, element ->
            parseComment(element, fallbackOid, index)
        }
        return CommentPage(
            code = code,
            replies = replies,
            reportedTotal = page?.optionalLong("count")?.takeIf { it > 0 } ?: cursor?.allCount,
            cursor = cursor,
        )
    }

    fun parseDanmakuView(json: String): DanmakuViewMetadata {
        val root = parseRoot(json)
        val code = root.requiredCode("danmaku view")
        if (code != 0) throw errorForCode(code)
        val data = root.obj("data", "danmaku view")
        val segment = data.optionalObj("dmSge")
        return DanmakuViewMetadata(
            segmentCount = segment?.optionalLong("total") ?: 0,
            pageSize = segment?.optionalLong("pageSize") ?: 0,
            hasSpecial = data.optionalArray("specialDms")?.isNotEmpty() == true,
        )
    }

    fun parseBinaryError(bytes: ByteArray): BilibiliApiException? {
        val text = bytes.toString(Charsets.UTF_8)
        val root = try {
            parseRoot(text)
        } catch (_: BilibiliApiException) {
            return BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili returned an invalid danmaku response")
        }
        val code = root.requiredCode("danmaku segment")
        return if (code == 0) null else errorForCode(code)
    }

    private fun parseComment(element: JsonElement, fallbackOid: Long, index: Int): CollectedComment {
        val path = "comment[$index]"
        val row = element.asObj(path)
        val rpid = row.requiredLong("rpid", path)
        val content = row.optionalObj("content")?.string("message").orEmpty()
        val member = row.optionalObj("member")
        val upAction = row.optionalObj("up_action")
        val replies = row.arrayOrEmpty("replies").mapIndexed { childIndex, childElement ->
            val childPath = "$path.reply[$childIndex]"
            val child = childElement.asObj(childPath)
            CollectedCommentReply(
                rpid = child.requiredLong("rpid", childPath),
                mid = child.optionalLong("mid") ?: 0,
                memberName = child.optionalObj("member")?.string("uname").orEmpty(),
                content = child.optionalObj("content")?.string("message").orEmpty(),
                ctime = child.optionalLong("ctime") ?: 0,
                like = child.optionalLong("like") ?: 0,
                parentRpid = rpid,
            )
        }
        return CollectedComment(
            rpid = rpid,
            oid = row.optionalLong("oid") ?: fallbackOid,
            mid = row.optionalLong("mid") ?: 0,
            memberName = member?.string("uname").orEmpty(),
            content = content,
            ctime = row.optionalLong("ctime") ?: 0,
            like = row.optionalLong("like") ?: 0,
            rcount = row.optionalLong("rcount") ?: 0,
            replies = replies,
            upReplied = upAction?.optionalLong("reply")?.let { it != 0L }
                ?: upAction?.optionalBoolean("reply")
                ?: false,
        )
    }

    private fun parseRoot(json: String): JsonObject = try {
        Json { ignoreUnknownKeys = true }.parseToJsonElement(json).asObj("response")
    } catch (error: BilibiliApiException) {
        throw error
    } catch (_: Exception) {
        throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili response is invalid")
    }

    private fun errorForCode(code: Int): BilibiliApiException {
        val kind = when (code.toLong()) {
            -352L, -412L, 429L -> BilibiliFailureKind.RATE_LIMITED
            -101L, -102L, -111L, -400L, -401L -> BilibiliFailureKind.AUTHENTICATION
            -404L, 12002L, 12061L -> BilibiliFailureKind.NOT_FOUND
            else -> BilibiliFailureKind.REMOTE
        }
        return BilibiliApiException(kind, "Bilibili API request failed", apiCode = code.toLong())
    }

    private fun JsonObject.requiredCode(path: String): Int {
        val code = optionalLong("code") ?: throw BilibiliApiException(
            BilibiliFailureKind.MALFORMED_RESPONSE,
            "Bilibili $path is missing code",
        )
        if (code !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path code is invalid")
        }
        return code.toInt()
    }
}

private fun JsonElement.asObj(path: String): JsonObject = this as? JsonObject
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path is not an object")

private fun JsonObject.obj(key: String, path: String): JsonObject = this[key] as? JsonObject
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path is missing $key")

private fun JsonObject.optionalObj(key: String): JsonObject? = when (val value = this[key]) {
    null, kotlinx.serialization.json.JsonNull -> null
    is JsonObject -> value
    else -> throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili response field $key is invalid")
}

private fun JsonObject.arrayOrEmpty(key: String): JsonArray = when (val value = this[key]) {
    null, kotlinx.serialization.json.JsonNull -> JsonArray(emptyList())
    is JsonArray -> value
    else -> throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili response field $key is invalid")
}

private fun JsonObject.optionalArray(key: String): JsonArray? = when (val value = this[key]) {
    null, kotlinx.serialization.json.JsonNull -> null
    is JsonArray -> value
    else -> throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili response field $key is invalid")
}

private fun JsonObject.optionalLong(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

private fun JsonObject.requiredLong(key: String, path: String): Long = optionalLong(key)
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path is missing $key")

private fun JsonObject.optionalBoolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun BilibiliApiException.toCollectorRequestException(): CollectorRequestException {
    val failure = when {
        httpStatus == 412 || kind == BilibiliFailureKind.RATE_LIMITED -> CollectorRequestFailure.RATE_LIMIT_412
        httpStatus == 403 || kind == BilibiliFailureKind.AUTHENTICATION -> CollectorRequestFailure.BLOCKED_403
        else -> CollectorRequestFailure.TRANSPORT
    }
    return CollectorRequestException(failure)
}
