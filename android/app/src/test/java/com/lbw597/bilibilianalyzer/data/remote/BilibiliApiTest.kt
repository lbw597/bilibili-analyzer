package com.lbw597.bilibilianalyzer.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BilibiliApiTest {
    @Test
    fun apiPathAllowsBinaryEndpointSuffixButRejectsTraversalAndUrlSyntax() {
        assertTrue(isAllowedBilibiliApiPath("/x/v2/dm/web/seg.so"))
        assertTrue(isAllowedBilibiliApiPath("/x/web-interface/popular/series/one"))
        assertFalse(isAllowedBilibiliApiPath("/x/../admin"))
        assertFalse(isAllowedBilibiliApiPath("/x/./view"))
        assertFalse(isAllowedBilibiliApiPath("//other.example/path"))
        assertFalse(isAllowedBilibiliApiPath("/x//view"))
        assertFalse(isAllowedBilibiliApiPath("/x/%2e%2e/admin"))
        assertFalse(isAllowedBilibiliApiPath("/path?query=1"))
        assertFalse(isAllowedBilibiliApiPath("https://other.example/path"))
    }

    @Test
    fun mapsWeeklySeriesFields() {
        val series = BilibiliJsonMapper.parseWeeklySeries(
            """{"code":0,"data":{"list":[{"number":389,"name":"第389期","subject":"本周精选"}]}}""",
        )
        assertEquals(listOf(WeeklySeries(389, "第389期", "本周精选")), series)
    }

    @Test
    fun mapsWeeklyVideoFieldsFromNestedOwnerAndStats() {
        val videos = BilibiliJsonMapper.parseWeeklyVideos(
            """{"code":0,"data":{"list":[{"aid":123,"bvid":"BV1abc","cid":456,"title":"测试视频","duration":92,"pic":"https://i0.hdslb.com/cover.jpg","pubdate":1700000000,"owner":{"mid":88,"name":"UP主"},"stat":{"view":1000,"danmaku":20,"reply":30,"favorite":40,"coin":50,"share":60,"like":70}}]}}""",
        )
        assertEquals(1, videos.size)
        assertEquals(
            WeeklyVideo(123, "BV1abc", 456, "测试视频", "UP主", 88, 1000, 20, 30, 40, 50, 60, 70, 92,
                "https://i0.hdslb.com/cover.jpg", 1700000000),
            videos.single(),
        )
    }

    @Test
    fun mapsViewDetailIncludingMultipartDimensions() {
        val detail = BilibiliJsonMapper.parseVideoDetails(
            """{"code":0,"data":{"aid":123,"bvid":"BV1abc","title":"多P视频","desc":"简介","pic":"https://i0.hdslb.com/cover.jpg","duration":200,"pubdate":1700000000,"owner":{"mid":88,"name":"UP主"},"dimension":{"width":1920,"height":1080},"stat":{"view":1000,"danmaku":20,"reply":30,"favorite":40,"coin":50,"share":60,"like":70},"pages":[{"cid":456,"page":1,"part":"第一P","duration":92,"dimension":{"width":1280,"height":720},"first_frame":"https://i0.hdslb.com/frame.jpg"}]}}""",
        )
        assertEquals(123L, detail.aid)
        assertEquals(1920L, detail.width)
        assertEquals(VideoPage(456, 1, "第一P", 92, 1280, 720, "https://i0.hdslb.com/frame.jpg"), detail.pages.single())
    }

    @Test
    fun loginStatusAndSessionCookieAreCallerInjectedAndNotReturned() = runBlocking {
        val transport = RecordingTransport { path, _, cookie ->
            assertEquals("/x/web-interface/nav", path)
            assertEquals("SESSDATA=opaque-value", cookie)
            BilibiliHttpResponse(200, """{"code":0,"data":{"isLogin":true}}""")
        }
        val api = BilibiliApi("opaque-value", transport)
        assertEquals(BilibiliLoginStatus.LOGGED_IN, api.checkLogin())
        assertEquals(1, transport.calls)

        val noCookieTransport = RecordingTransport { _, _, _ -> error("network must not be called") }
        assertEquals(BilibiliLoginStatus.NOT_CONFIGURED, BilibiliApi(null, noCookieTransport).checkLogin())
        assertEquals(0, noCookieTransport.calls)
    }

    @Test
    fun loggedOutNavIsDifferentFromUnconfiguredSession() {
        assertEquals(
            BilibiliLoginStatus.LOGGED_OUT,
            BilibiliJsonMapper.loginStatus("""{"code":0,"data":{"isLogin":false}}""", credentialConfigured = true),
        )
        assertEquals(
            BilibiliLoginStatus.NOT_CONFIGURED,
            BilibiliJsonMapper.loginStatus("{}", credentialConfigured = false),
        )
    }

    @Test
    fun signedWeeklyRequestUsesNavKeyAndKeepsCookieHeaderOutOfModels() = runBlocking {
        val calls = mutableListOf<Triple<String, Map<String, String>, String?>>()
        val transport = RecordingTransport { path, query, cookie ->
            calls += Triple(path, query, cookie)
            when (path) {
                "/x/frontend/finger/spi" -> BilibiliHttpResponse(200, """{"code":0,"data":{"b_3":"buvid-device-3","b_4":"buvid-device-4"}}""")
                "/x/web-interface/nav" -> BilibiliHttpResponse(200, """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/bfs/wbi/abcdefghijklmnopqrstuvwxyz123456.png","sub_url":"https://i0.hdslb.com/bfs/wbi/ZYXWVUTSRQPONMLKJIHGFEDCBA654321.png"}}}""")
                "/x/web-interface/popular/series/one" -> BilibiliHttpResponse(200, """{"code":0,"data":{"list":[{"aid":123,"bvid":"BV1abc","cid":456,"title":"视频","duration":90,"owner":{"name":"UP主","mid":9},"stat":{"view":5}}]}}""")
                else -> error("Unexpected path $path")
            }
        }
        val videos = BilibiliApi("SESSDATA=test-secret", transport).fetchWeeklyVideos(389)

        assertEquals(1, videos.size)
        assertEquals("视频", videos.single().title)
        val signed = calls.single { it.first.endsWith("/series/one") }
        assertEquals("389", signed.second["number"])
        assertTrue(signed.second["wts"].orEmpty().toLong() > 0)
        assertEquals(32, signed.second["w_rid"]?.length)
        assertTrue(signed.third.orEmpty().contains("SESSDATA=test-secret"))
        assertTrue(signed.third.orEmpty().contains("buvid3=buvid-device-3"))
        assertFalse(videos.toString().contains("test-secret"))
    }

    @Test
    fun refreshesWbiKeyOnceAfterRiskControlCode() = runBlocking {
        var navRequests = 0
        var seriesRequests = 0
        val signatures = mutableListOf<String?>()
        val transport = RecordingTransport { path, query, _ ->
            when (path) {
                "/x/frontend/finger/spi" -> BilibiliHttpResponse(200, """{"code":0,"data":{"b_3":"device"}}""")
                "/x/web-interface/nav" -> {
                    navRequests++
                    val key = if (navRequests == 1) "a".repeat(32) else "b".repeat(32)
                    BilibiliHttpResponse(
                        200,
                        """{"code":0,"data":{"wbi_img":{"img_url":"https://i0.hdslb.com/$key.png","sub_url":"https://i0.hdslb.com/cccccccccccccccccccccccccccccccc.png"}}}""",
                    )
                }
                "/x/web-interface/popular/series/one" -> {
                    seriesRequests++
                    signatures += query["w_rid"]
                    if (seriesRequests == 1) BilibiliHttpResponse(200, """{"code":-352,"message":"risk control"}""")
                    else BilibiliHttpResponse(200, """{"code":0,"data":{"list":[]}}""")
                }
                else -> error("Unexpected path $path")
            }
        }
        assertTrue(BilibiliApi(null, transport).fetchWeeklyVideos(389).isEmpty())
        assertEquals(2, navRequests)
        assertEquals(2, seriesRequests)
        assertTrue(signatures[0] != signatures[1])
    }

    @Test
    fun wbiSignatureMatchesDesktopAlgorithmAndFiltersReservedCharacters() {
        val api = BilibiliApi(null, RecordingTransport { _, _, _ -> error("unused") })
        val result = api.sign(mapOf("number" to "389", "text" to "a!'()*b"), "0123456789abcdefghijklmnopqrstuv", 1700000000)
        assertEquals("ab", result["text"])
        assertEquals("1700000000", result["wts"])
        assertEquals("91c15f51462a7a819461541fd3676b8c", result["w_rid"])
        assertTrue(result["w_rid"].orEmpty().all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun mapsHttpRateLimitToTypedFailure() = runBlocking {
        val api = BilibiliApi(null, RecordingTransport { _, _, _ -> BilibiliHttpResponse(412, "blocked") })
        try {
            api.fetchWeeklySeries()
            throw AssertionError("expected rate limit exception")
        } catch (error: BilibiliApiException) {
            assertEquals(BilibiliFailureKind.RATE_LIMITED, error.kind)
            assertEquals(412, error.httpStatus)
        }
    }

    private class RecordingTransport(
        private val respond: suspend (String, Map<String, String>, String?) -> BilibiliHttpResponse,
    ) : BilibiliApiTransport {
        var calls: Int = 0
            private set

        override suspend fun get(path: String, query: Map<String, String>, cookieHeader: String?): BilibiliHttpResponse {
            calls++
            return respond(path, query, cookieHeader)
        }
    }
}
