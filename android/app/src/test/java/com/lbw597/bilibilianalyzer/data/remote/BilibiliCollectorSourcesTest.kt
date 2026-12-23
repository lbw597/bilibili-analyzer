package com.lbw597.bilibilianalyzer.data.remote

import kotlinx.coroutines.runBlocking
import com.lbw597.bilibilianalyzer.data.collector.FileDanmakuSegmentCheckpointStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.nio.file.Files
import java.util.UUID
import java.util.zip.GZIPOutputStream

class BilibiliCollectorSourcesTest {
    @Test
    fun parsesCursorCommentAndNestedReplyFields() {
        val page = BilibiliCollectorJson.parseCommentPage(
            """{"code":0,"data":{"page":{"count":50},"cursor":{"next":12,"is_end":false,"is_begin":true,"all_count":51},"replies":[{"rpid":7,"oid":9,"mid":10,"member":{"uname":"评论者"},"content":{"message":"主评论"},"ctime":1700000000,"like":3,"rcount":1,"up_action":{"reply":1},"replies":[{"rpid":8,"mid":11,"member":{"uname":"回复者"},"content":{"message":"楼中楼"},"ctime":1700000010,"like":2}]}]}}""",
            fallbackOid = 0,
        )
        assertEquals(50L, page.reportedTotal)
        assertEquals(12L, page.cursor?.next)
        assertEquals(false, page.cursor?.isEnd)
        val comment = page.replies.single()
        assertEquals(9L, comment.oid)
        assertEquals("评论者", comment.memberName)
        assertEquals("主评论", comment.content)
        assertTrue(comment.upReplied)
        assertEquals("楼中楼", comment.replies.single().content)
        assertEquals(7L, comment.replies.single().parentRpid)
    }

    @Test
    fun unavailableCommentCodesRemainTypedAsUnavailablePages() {
        val page = BilibiliCollectorJson.parseCommentPage(
            """{"code":12002,"message":"comments are closed"}""",
            fallbackOid = 10,
        )
        assertTrue(page.unavailable)
        assertEquals(12002, page.code)
    }

    @Test
    fun signedCommentSourcePreservesCursorAndUsesSafeSessionInjection() = runBlocking {
        val transport = FakeTransport { path, query, cookie ->
            when (path) {
                "/x/frontend/finger/spi" -> BilibiliHttpResponse(200, """{"code":0,"data":{"b_3":"device"}}""")
                "/x/web-interface/nav" -> BilibiliHttpResponse(200, """{"code":0,"data":{"wbi_img":{"img_url":"https://x/abcdefghijklmnopqrstuvwxyz123456.png","sub_url":"https://x/ZYXWVUTSRQPONMLKJIHGFEDCBA654321.png"}}}""")
                "/x/v2/reply/main" -> {
                    assertEquals("42", query["oid"])
                    assertEquals("3", query["mode"])
                    assertEquals("77", query["next"])
                    assertTrue(cookie.orEmpty().contains("SESSDATA=private-test-cookie"))
                    BilibiliHttpResponse(200, """{"code":0,"data":{"cursor":{"next":78,"is_end":false,"all_count":2},"replies":[]}}""")
                }
                else -> error("Unexpected endpoint")
            }
        }
        val result = BilibiliCommentPageSource(BilibiliApi("private-test-cookie", transport))
            .fetchPage(42, commentType = 1, sortMode = 3, cursor = 77)
        assertEquals(78L, result.cursor?.next)
        assertEquals(2L, result.reportedTotal)
    }

    @Test
    fun parsesDanmakuViewMetadataAndBinarySegments() = runBlocking {
        val protobuf = byteArrayOf(
            0x0A, 0x09, // repeated field 1, nested message length 9
            0x08, 0x01, // id = 1
            0x10, 0xB0.toByte(), 0x09, // progress = 1200 ms
            0x3A, 0x02, 0x68, 0x69, // content = "hi"
        )
        val transport = FakeTransport { path, query, _ ->
            when (path) {
                "/x/v2/dm/web/view" -> {
                    assertEquals("55", query["oid"])
                    BilibiliHttpResponse(200, """{"code":0,"data":{"dmSge":{"pageSize":360,"total":2},"specialDms":[]}}""")
                }
                else -> error("Unexpected JSON endpoint")
            }
        }.also { it.binary = BilibiliBinaryHttpResponse(200, protobuf) }
        val source = BilibiliDanmakuSource(BilibiliApi(null, transport))
        assertEquals(DanmakuViewMetadata(2, 360, false), source.fetchView(55))
        val comments = source.fetchSegment(55, 1)
        assertEquals(1, comments.size)
        assertEquals(1200L, comments.single().progress)
        assertEquals("hi", comments.single().content)
    }

    @Test
    fun gunzipsDanmakuSegmentsAndMapsUnavailableBinaryResponse() = runBlocking {
        val raw = byteArrayOf() // a successful empty gzip segment decodes to no comments
        val compressed = ByteArrayOutputStream().also { output ->
            GZIPOutputStream(output).use { it.write(raw) }
        }.toByteArray()
        val transport = FakeTransport { path, _, _ ->
            if (path == "/x/v2/dm/web/view") {
                BilibiliHttpResponse(200, """{"code":0,"data":{}}""")
            } else error("Unexpected endpoint")
        }.also { it.binary = BilibiliBinaryHttpResponse(200, compressed) }
        val source = BilibiliDanmakuSource(BilibiliApi(null, transport))
        assertTrue(source.fetchSegment(5, 1).isEmpty())

        val notModified = FakeTransport { _, _, _ -> error("unused") }
            .also { it.binary = BilibiliBinaryHttpResponse(304, byteArrayOf()) }
        assertTrue(BilibiliDanmakuSource(BilibiliApi(null, notModified)).fetchSegment(5, 1).isEmpty())
    }

    @Test
    fun binaryTransportKeepsRawBytesForProtobuf() = runBlocking {
        val bytes = byteArrayOf(0x0A, 0x01, 0x00, 0xFF.toByte())
        val transport = FakeTransport { _, _, _ -> BilibiliHttpResponse(200, "unused") }
            .also { it.binary = BilibiliBinaryHttpResponse(200, bytes) }
        assertArrayEquals(bytes, BilibiliApi(null, transport).getBytes("/x/v2/dm/web/seg.so", mapOf("oid" to "1")))
    }

    @Test
    fun retriesTransientSegmentFailuresWithBoundedBackoff() = runBlocking {
        val protobuf = byteArrayOf(0x0A, 0x09, 0x08, 0x01, 0x10, 0xB0.toByte(), 0x09, 0x3A, 0x02, 0x68, 0x69)
        val transport = FakeTransport { _, _, _ -> error("unused") }
        transport.enqueueBinary(
            BilibiliBinaryHttpResponse(503, byteArrayOf()),
            BilibiliBinaryHttpResponse(503, byteArrayOf()),
            BilibiliBinaryHttpResponse(200, protobuf),
        )
        val sleeper = RecordingSleeper()

        val result = BilibiliDanmakuSource(BilibiliApi(null, transport), sleeper).fetchSegment(9, 2)

        assertEquals(1, result.size)
        assertEquals(3, transport.binaryCalls)
        assertEquals(listOf(1_000L, 2_000L), sleeper.delays)
    }

    @Test
    fun workerSegmentSourceRestoresBeforeNetworkAndCachesOnlySuccessfulResponses() = runBlocking {
        val protobuf = byteArrayOf(0x0A, 0x09, 0x08, 0x01, 0x10, 0xB0.toByte(), 0x09, 0x3A, 0x02, 0x68, 0x69)
        val transport = FakeTransport { _, _, _ -> error("unused") }
        transport.enqueueBinary(
            BilibiliBinaryHttpResponse(200, protobuf),
            BilibiliBinaryHttpResponse(404, byteArrayOf()),
            BilibiliBinaryHttpResponse(200, protobuf),
            BilibiliBinaryHttpResponse(200, protobuf),
            BilibiliBinaryHttpResponse(200, byteArrayOf(0)),
            BilibiliBinaryHttpResponse(200, protobuf),
        )
        val temp = Files.createTempDirectory("danmaku-source-resume-test").toFile()
        try {
            val store = FileDanmakuSegmentCheckpointStore(temp)
            val workId = UUID.randomUUID()
            val source = BilibiliDanmakuSource(BilibiliApi(null, transport), checkpointStore = store)

            val first = source.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 1)
            val restartedSource = BilibiliDanmakuSource(
                BilibiliApi(null, transport),
                checkpointStore = FileDanmakuSegmentCheckpointStore(temp),
            )
            val cached = restartedSource.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 1)
            assertEquals(first.map { it.copy(id = 0, midHash = "", ctime = 0, action = "") }, cached)
            assertEquals(1, transport.binaryCalls)

            assertTrue(source.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 2).isEmpty())
            assertEquals(1, source.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 2).size)
            assertEquals(3, transport.binaryCalls) // HTTP 404 is unavailable and is not cached.

            source.fetchSegment(UUID.randomUUID(), videoAid = 11, cid = 55, segmentIndex = 1)
            assertEquals(4, transport.binaryCalls) // Another work UUID is isolated.

            try {
                source.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 3)
                throw AssertionError("expected malformed protobuf response")
            } catch (_: BilibiliApiException) { }
            assertEquals(5, transport.binaryCalls)
            source.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 3)
            source.fetchSegment(workId, videoAid = 11, cid = 55, segmentIndex = 3)
            assertEquals(6, transport.binaryCalls) // Malformed data was not cached; its valid retry was.
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun doesNotRetryAuthenticationFailure() = runBlocking {
        val transport = FakeTransport { _, _, _ -> error("unused") }
        transport.enqueueBinary(BilibiliBinaryHttpResponse(403, byteArrayOf()))
        val sleeper = RecordingSleeper()

        val error = try {
            BilibiliDanmakuSource(BilibiliApi(null, transport), sleeper).fetchSegment(9, 2)
            throw AssertionError("expected authentication failure")
        } catch (caught: BilibiliApiException) {
            caught
        }

        assertEquals(BilibiliFailureKind.AUTHENTICATION, error.kind)
        assertEquals(1, transport.binaryCalls)
        assertTrue(sleeper.delays.isEmpty())
    }

    @Test
    fun stopsAfterThreeTransientSegmentAttempts() = runBlocking {
        val transport = FakeTransport { _, _, _ -> error("unused") }
        transport.enqueueBinary(
            BilibiliBinaryHttpResponse(503, byteArrayOf()),
            BilibiliBinaryHttpResponse(503, byteArrayOf()),
            BilibiliBinaryHttpResponse(503, byteArrayOf()),
        )
        val sleeper = RecordingSleeper()

        val error = try {
            BilibiliDanmakuSource(BilibiliApi(null, transport), sleeper).fetchSegment(9, 2)
            throw AssertionError("expected retry exhaustion")
        } catch (caught: BilibiliApiException) {
            caught
        }

        assertEquals(BilibiliFailureKind.SERVER, error.kind)
        assertEquals(3, transport.binaryCalls)
        assertEquals(listOf(1_000L, 2_000L), sleeper.delays)
    }

    private class FakeTransport(
        private val response: suspend (String, Map<String, String>, String?) -> BilibiliHttpResponse,
    ) : BilibiliApiTransport {
        var binary: BilibiliBinaryHttpResponse? = null
        private val queuedBinary = ArrayDeque<BilibiliBinaryHttpResponse>()
        var binaryCalls: Int = 0
            private set

        fun enqueueBinary(vararg responses: BilibiliBinaryHttpResponse) {
            responses.forEach(queuedBinary::addLast)
        }

        override suspend fun get(path: String, query: Map<String, String>, cookieHeader: String?): BilibiliHttpResponse =
            response(path, query, cookieHeader)

        override suspend fun getBytes(path: String, query: Map<String, String>, cookieHeader: String?): BilibiliBinaryHttpResponse =
            (queuedBinary.pollFirst() ?: binary ?: response(path, query, cookieHeader).let {
                BilibiliBinaryHttpResponse(it.statusCode, it.body.toByteArray(Charsets.UTF_8))
            }).also { binaryCalls++ }
    }

    private class RecordingSleeper : DanmakuRetrySleeper {
        val delays = mutableListOf<Long>()

        override suspend fun sleep(millis: Long) {
            delays += millis
        }
    }
}
