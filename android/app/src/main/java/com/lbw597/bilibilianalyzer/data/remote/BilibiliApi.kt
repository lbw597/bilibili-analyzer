package com.lbw597.bilibilianalyzer.data.remote

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.CodingErrorAction
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal fun isAllowedBilibiliApiPath(path: String): Boolean =
    path.matches(Regex("^/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*$")) &&
        path.split('/').none { it == "." || it == ".." }

data class WeeklySeries(
    val number: Long,
    val name: String,
    val subject: String,
)

data class WeeklyVideo(
    val aid: Long,
    val bvid: String,
    val cid: Long,
    val title: String,
    val ownerName: String,
    val ownerMid: Long,
    val views: Long,
    val danmaku: Long,
    val replies: Long,
    val favorites: Long,
    val coins: Long,
    val shares: Long,
    val likes: Long,
    val durationSeconds: Long,
    val coverUrl: String,
    val publishedAtEpochSeconds: Long,
)

data class VideoPage(
    val cid: Long,
    val page: Long,
    val part: String,
    val durationSeconds: Long,
    val width: Long,
    val height: Long,
    val firstFrameUrl: String,
)

data class BilibiliVideoDetails(
    val aid: Long,
    val bvid: String,
    val title: String,
    val description: String,
    val ownerName: String,
    val ownerMid: Long,
    val views: Long,
    val danmaku: Long,
    val replies: Long,
    val favorites: Long,
    val coins: Long,
    val shares: Long,
    val likes: Long,
    val durationSeconds: Long,
    val width: Long,
    val height: Long,
    val coverUrl: String,
    val publishedAtEpochSeconds: Long,
    val pages: List<VideoPage>,
)

enum class BilibiliLoginStatus { NOT_CONFIGURED, LOGGED_IN, LOGGED_OUT }

enum class BilibiliFailureKind {
    AUTHENTICATION,
    RATE_LIMITED,
    NOT_FOUND,
    SERVER,
    NETWORK,
    MALFORMED_RESPONSE,
    REMOTE,
}

class BilibiliApiException(
    val kind: BilibiliFailureKind,
    message: String,
    val httpStatus: Int? = null,
    val apiCode: Long? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

data class BilibiliHttpResponse(val statusCode: Int, val body: String)
data class BilibiliBinaryHttpResponse(val statusCode: Int, val body: ByteArray)

/** Injectable suspend boundary; callers provide only relative API paths, never arbitrary URLs. */
internal fun interface BilibiliApiTransport {
    suspend fun get(path: String, query: Map<String, String>, cookieHeader: String?): BilibiliHttpResponse
    suspend fun getBytes(path: String, query: Map<String, String>, cookieHeader: String?): BilibiliBinaryHttpResponse {
        val response = get(path, query, cookieHeader)
        return BilibiliBinaryHttpResponse(response.statusCode, response.body.toByteArray(Charsets.UTF_8))
    }
}

/** OkHttp transport pinned to HTTPS api.bilibili.com and bounded response sizes. */
internal class OkHttpBilibiliApiTransport(
    private val client: OkHttpClient = defaultOkHttpClient(),
) : BilibiliApiTransport {
    override suspend fun get(
        path: String,
        query: Map<String, String>,
        cookieHeader: String?,
    ): BilibiliHttpResponse {
        if (!isAllowedBilibiliApiPath(path)) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Invalid API path")
        }
        val url = API_BASE.newBuilder()
            .addPathSegments(path.removePrefix("/"))
            .apply { query.toSortedMap().forEach { (key, value) -> addQueryParameter(key, value) } }
            .build()
        if (url.scheme != "https" || url.host != API_HOST || url.port != 443) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "API host is not allowed")
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.bilibili.com/")
            .apply { if (!cookieHeader.isNullOrBlank()) header("Cookie", cookieHeader) }
            .get()
            .build()

        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            BilibiliApiException(BilibiliFailureKind.NETWORK, "Bilibili request failed", cause = error),
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val body = it.body ?: throw BilibiliApiException(
                                BilibiliFailureKind.MALFORMED_RESPONSE,
                                "Bilibili returned an empty response body",
                                httpStatus = it.code,
                            )
                            if (body.contentLength() > MAX_RESPONSE_BYTES) {
                                throw BilibiliApiException(
                                    BilibiliFailureKind.MALFORMED_RESPONSE,
                                    "Bilibili response exceeds the size limit",
                                    httpStatus = it.code,
                                )
                            }
                            val output = ByteArrayOutputStream()
                            body.byteStream().use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > MAX_RESPONSE_BYTES) {
                                        throw BilibiliApiException(
                                            BilibiliFailureKind.MALFORMED_RESPONSE,
                                            "Bilibili response exceeds the size limit",
                                            httpStatus = it.code,
                                        )
                                    }
                                    output.write(buffer, 0, count)
                                }
                            }
                            val text = try {
                                StandardCharsets.UTF_8.newDecoder()
                                    .onMalformedInput(CodingErrorAction.REPORT)
                                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                                    .decode(java.nio.ByteBuffer.wrap(output.toByteArray()))
                                    .toString()
                            } catch (error: CharacterCodingException) {
                                throw BilibiliApiException(
                                    BilibiliFailureKind.MALFORMED_RESPONSE,
                                    "Bilibili response is not valid UTF-8",
                                    httpStatus = it.code,
                                    cause = error,
                                )
                            }
                            if (continuation.isActive) {
                                continuation.resume(BilibiliHttpResponse(it.code, text))
                            }
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }
    }

    override suspend fun getBytes(
        path: String,
        query: Map<String, String>,
        cookieHeader: String?,
    ): BilibiliBinaryHttpResponse {
        if (!isAllowedBilibiliApiPath(path)) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Invalid API path")
        }
        val url = API_BASE.newBuilder()
            .addPathSegments(path.removePrefix("/"))
            .apply { query.toSortedMap().forEach { (key, value) -> addQueryParameter(key, value) } }
            .build()
        if (url.scheme != "https" || url.host != API_HOST || url.port != 443) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "API host is not allowed")
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/octet-stream, application/json")
            .header("User-Agent", USER_AGENT)
            .header("Referer", "https://www.bilibili.com/")
            .apply { if (!cookieHeader.isNullOrBlank()) header("Cookie", cookieHeader) }
            .get()
            .build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(
                        BilibiliApiException(BilibiliFailureKind.NETWORK, "Bilibili request failed", cause = error),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (it.code == 304 || it.code == 404) {
                                if (continuation.isActive) {
                                    continuation.resume(BilibiliBinaryHttpResponse(it.code, byteArrayOf()))
                                }
                                return@use
                            }
                            val body = it.body ?: throw BilibiliApiException(
                                BilibiliFailureKind.MALFORMED_RESPONSE,
                                "Bilibili returned an empty response body",
                                httpStatus = it.code,
                            )
                            if (body.contentLength() > MAX_RESPONSE_BYTES) throw BilibiliApiException(
                                BilibiliFailureKind.MALFORMED_RESPONSE,
                                "Bilibili response exceeds the size limit",
                                httpStatus = it.code,
                            )
                            val output = ByteArrayOutputStream()
                            body.byteStream().use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > MAX_RESPONSE_BYTES) throw BilibiliApiException(
                                        BilibiliFailureKind.MALFORMED_RESPONSE,
                                        "Bilibili response exceeds the size limit",
                                        httpStatus = it.code,
                                    )
                                    output.write(buffer, 0, count)
                                }
                            }
                            if (continuation.isActive) continuation.resume(
                                BilibiliBinaryHttpResponse(it.code, output.toByteArray()),
                            )
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            })
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        const val API_HOST = "api.bilibili.com"
        const val USER_AGENT = "BilibiliAnalyzerAndroid/0.1 (Android; offline-first)"
        val API_BASE = "https://api.bilibili.com/".toHttpUrl()

        fun defaultOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }
}

/** Direct Bilibili REST access. SESSDATA is injected by the caller and is never persisted or logged here. */
class BilibiliApi internal constructor(
    sessdata: String?,
    private val transport: BilibiliApiTransport,
) {
    private val sessionCookie = sessdata?.trim()?.takeIf { it.isNotEmpty() }?.let { value ->
        if (value.contains("SESSDATA=")) value else "SESSDATA=$value"
    }
    private var buvid3: String? = null
    private var buvid4: String? = null
    private var mixinKey: String? = null
    private var mixinKeyFetchedAtMs: Long = 0

    suspend fun fetchWeeklySeries(): List<WeeklySeries> {
        val root = requestEnvelope("/x/web-interface/popular/series/list")
        val list = root.requireData("weekly series list").array("list", "weekly series list")
        return list.mapIndexed { index, element ->
            val item = element.objectValue("weekly series[$index]")
            WeeklySeries(
                number = item.requiredLong("number", "weekly series[$index]"),
                name = item.string("name"),
                subject = item.string("subject"),
            )
        }
    }

    suspend fun fetchLatestWeeklySeries(): WeeklySeries? = fetchWeeklySeries().maxByOrNull { it.number }

    suspend fun fetchWeeklyVideos(seriesNumber: Long): List<WeeklyVideo> {
        require(seriesNumber > 0) { "seriesNumber must be positive" }
        val root = requestSignedEnvelope(
            "/x/web-interface/popular/series/one",
            mapOf("number" to seriesNumber.toString()),
        )
        val list = root.requireData("weekly videos").array("list", "weekly videos")
        return list.mapIndexed { index, element ->
            val path = "weekly videos[$index]"
            val item = element.objectValue(path)
            val owner = item.obj("owner")
            val stat = item.obj("stat")
            WeeklyVideo(
                aid = item.requiredLong("aid", path),
                bvid = item.string("bvid"),
                cid = item.long("cid"),
                title = item.string("title"),
                ownerName = owner.string("name"),
                ownerMid = owner.long("mid"),
                views = stat.long("view"),
                danmaku = stat.long("danmaku"),
                replies = stat.long("reply"),
                favorites = stat.long("favorite"),
                coins = stat.long("coin"),
                shares = stat.long("share"),
                likes = stat.long("like"),
                durationSeconds = item.long("duration"),
                coverUrl = item.string("pic"),
                publishedAtEpochSeconds = item.long("pubdate"),
            )
        }
    }

    suspend fun fetchVideoDetails(aid: Long? = null, bvid: String? = null): BilibiliVideoDetails {
        require((aid != null) xor (!bvid.isNullOrBlank())) { "Provide exactly one of aid or bvid" }
        if (aid != null) require(aid > 0) { "aid must be positive" }
        val params = if (aid != null) mapOf("aid" to aid.toString()) else mapOf("bvid" to bvid!!)
        val data = requestSignedEnvelope("/x/web-interface/view", params).requireData("video detail")
        val owner = data.obj("owner")
        val dimension = data.obj("dimension")
        val stat = data.obj("stat")
        val pages = data.arrayOrEmpty("pages").mapIndexed { index, element ->
            val pagePath = "video pages[$index]"
            val page = element.objectValue(pagePath)
            val pageDimension = page.obj("dimension")
            VideoPage(
                cid = page.requiredLong("cid", pagePath),
                page = page.long("page"),
                part = page.string("part"),
                durationSeconds = page.long("duration"),
                width = pageDimension.long("width"),
                height = pageDimension.long("height"),
                firstFrameUrl = page.string("first_frame"),
            )
        }
        return BilibiliVideoDetails(
            aid = data.requiredLong("aid", "video detail"),
            bvid = data.string("bvid"),
            title = data.string("title"),
            description = data.string("desc").take(200),
            ownerName = owner.string("name"),
            ownerMid = owner.long("mid"),
            views = stat.long("view"),
            danmaku = stat.long("danmaku"),
            replies = stat.long("reply"),
            favorites = stat.long("favorite"),
            coins = stat.long("coin"),
            shares = stat.long("share"),
            likes = stat.long("like"),
            durationSeconds = data.long("duration"),
            width = dimension.long("width"),
            height = dimension.long("height"),
            coverUrl = data.string("pic"),
            publishedAtEpochSeconds = data.long("pubdate"),
            pages = pages,
        )
    }

    suspend fun checkLogin(): BilibiliLoginStatus {
        if (sessionCookie == null) return BilibiliLoginStatus.NOT_CONFIGURED
        val envelope = requestEnvelope("/x/web-interface/nav", allowApiErrors = true)
        val code = envelope.requiredLong("code", "login response")
        if (code != 0L) {
            if (classifyApiCode(code) == BilibiliFailureKind.AUTHENTICATION) {
                return BilibiliLoginStatus.LOGGED_OUT
            }
            throw apiError(envelope, code)
        }
        return if (envelope.requireData("login status").boolean("isLogin")) {
            BilibiliLoginStatus.LOGGED_IN
        } else {
            BilibiliLoginStatus.LOGGED_OUT
        }
    }

    /** Internal collection adapter surface; endpoint paths remain relative and transport-pinned. */
    internal suspend fun getEnvelope(
        path: String,
        query: Map<String, String> = emptyMap(),
        signed: Boolean = false,
        allowApiErrors: Boolean = true,
    ): JsonObject = if (signed) {
        requestSignedEnvelope(path, query, allowApiErrors)
    } else {
        requestEnvelope(path, query, allowApiErrors)
    }

    /** Binary endpoint surface for protobuf danmaku segments; response bodies are bounded by the transport. */
    internal suspend fun getBytes(path: String, query: Map<String, String>): ByteArray {
        val response = try {
            transport.getBytes(path, query, cookieHeader())
        } catch (error: CancellationException) {
            throw error
        } catch (error: BilibiliApiException) {
            throw error
        } catch (error: Exception) {
            throw BilibiliApiException(BilibiliFailureKind.NETWORK, "Bilibili request failed", cause = error)
        }
        if (response.statusCode !in 200..299) {
            val kind = when (response.statusCode) {
                401, 403 -> BilibiliFailureKind.AUTHENTICATION
                412, 429 -> BilibiliFailureKind.RATE_LIMITED
                404 -> BilibiliFailureKind.NOT_FOUND
                in 500..599 -> BilibiliFailureKind.SERVER
                else -> BilibiliFailureKind.REMOTE
            }
            throw BilibiliApiException(kind, "Bilibili HTTP request failed", httpStatus = response.statusCode)
        }
        return response.body
    }

    private suspend fun requestSignedEnvelope(
        path: String,
        params: Map<String, String>,
        allowApiErrors: Boolean = false,
    ): JsonObject {
        ensureBuvid()
        repeat(2) { attempt ->
            val key = getMixinKey()
            val signed = sign(params, key)
            val envelope = requestEnvelope(path, signed, allowApiErrors = true)
            val code = envelope.requiredLong("code", "signed API response")
            if (code == 0L) return envelope
            if (code == WBI_INVALID_CODE && attempt == 0) {
                mixinKey = null
                delay(300)
                return@repeat
            }
            if (allowApiErrors) return envelope
            throw apiError(envelope, code)
        }
        throw BilibiliApiException(
            BilibiliFailureKind.RATE_LIMITED,
            "Bilibili rejected the WBI signature after refreshing it",
            apiCode = WBI_INVALID_CODE,
        )
    }

    private suspend fun requestEnvelope(
        path: String,
        query: Map<String, String> = emptyMap(),
        allowApiErrors: Boolean = false,
    ): JsonObject {
        val cookies = cookieHeader()
        val response = try {
            transport.get(path, query, cookies)
        } catch (error: CancellationException) {
            throw error
        } catch (error: BilibiliApiException) {
            throw error
        } catch (error: IOException) {
            throw BilibiliApiException(BilibiliFailureKind.NETWORK, "Bilibili request failed", cause = error)
        } catch (error: Exception) {
            throw BilibiliApiException(BilibiliFailureKind.NETWORK, "Bilibili request failed", cause = error)
        }
        if (response.statusCode !in 200..299) {
            val kind = when (response.statusCode) {
                401, 403 -> BilibiliFailureKind.AUTHENTICATION
                412, 429 -> BilibiliFailureKind.RATE_LIMITED
                404 -> BilibiliFailureKind.NOT_FOUND
                in 500..599 -> BilibiliFailureKind.SERVER
                else -> BilibiliFailureKind.REMOTE
            }
            throw BilibiliApiException(kind, "Bilibili HTTP request failed", httpStatus = response.statusCode)
        }
        val envelope = try {
            JSON.parseToJsonElement(response.body).jsonObject
        } catch (error: Exception) {
            throw BilibiliApiException(
                BilibiliFailureKind.MALFORMED_RESPONSE,
                "Bilibili returned invalid JSON",
                httpStatus = response.statusCode,
                cause = error,
            )
        }
        if (!allowApiErrors) {
            val code = envelope.requiredLong("code", "API response")
            if (code != 0L) throw apiError(envelope, code)
        }
        return envelope
    }

    private fun cookieHeader(): String? = buildList {
            sessionCookie?.let(::add)
            buvid3?.let { add("buvid3=$it") }
            buvid4?.let { add("buvid4=$it") }
        }.joinToString("; ").ifEmpty { null }

    private fun apiError(envelope: JsonObject, code: Long): BilibiliApiException {
        val message = envelope.string("message").take(200).ifBlank { "Bilibili API request failed" }
        return BilibiliApiException(classifyApiCode(code), message, apiCode = code)
    }

    private fun classifyApiCode(code: Long): BilibiliFailureKind = when (code) {
        WBI_INVALID_CODE, 429L, -412L -> BilibiliFailureKind.RATE_LIMITED
        -101L, -102L, -111L, -400L, -401L -> BilibiliFailureKind.AUTHENTICATION
        -404L, 12002L, 12061L -> BilibiliFailureKind.NOT_FOUND
        else -> BilibiliFailureKind.REMOTE
    }

    private suspend fun ensureBuvid() {
        if (buvid3 != null) return
        try {
            val data = requestEnvelope("/x/frontend/finger/spi").requireData("device fingerprint")
            buvid3 = data.string("b_3").ifBlank { "auto" }
            buvid4 = data.string("b_4").takeIf { it.isNotBlank() }
        } catch (_: BilibiliApiException) {
            // Match the desktop fallback: a missing fingerprint endpoint must not block public requests.
            buvid3 = "auto"
        }
    }

    private suspend fun getMixinKey(): String {
        val cached = mixinKey
        if (!cached.isNullOrBlank() && System.currentTimeMillis() - mixinKeyFetchedAtMs < WBI_KEY_TTL_MS) {
            return cached
        }
        val data = requestEnvelope("/x/web-interface/nav").requireData("WBI key")
        val imageUrl = data.obj("wbi_img").string("img_url")
        val subUrl = data.obj("wbi_img").string("sub_url")
        val imageKey = imageUrl.substringAfterLast('/').substringBefore('.')
        val subKey = subUrl.substringAfterLast('/').substringBefore('.')
        if (imageKey.isBlank() || subKey.isBlank()) {
            throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili WBI key is missing")
        }
        val original = imageKey + subKey
        val derived = MIXIN_KEY_TABLE.asSequence().filter { it < original.length }
            .map { original[it] }.take(32).joinToString("")
        if (derived.isBlank()) throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili WBI key is invalid")
        mixinKey = derived
        mixinKeyFetchedAtMs = System.currentTimeMillis()
        return derived
    }

    internal fun sign(params: Map<String, String>, key: String, timestampSeconds: Long): Map<String, String> {
        val safe = params.toSortedMap().mapValues { (_, value) -> value.filterNot { it in FILTERED_WBI_CHARACTERS } }
            .toMutableMap()
        safe["wts"] = timestampSeconds.toString()
        val query = safe.toSortedMap().entries.joinToString("&") { (name, value) -> "$name=$value" }
        val digest = MessageDigest.getInstance("MD5").digest((query + key).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        safe["w_rid"] = digest
        return safe
    }

    private fun sign(params: Map<String, String>, key: String): Map<String, String> =
        sign(params, key, System.currentTimeMillis() / 1000L - WBI_CLOCK_SKEW_SECONDS)

    constructor(sessdata: String? = null) : this(sessdata, OkHttpBilibiliApiTransport())

    private companion object {
        const val WBI_INVALID_CODE = -352L
        const val WBI_KEY_TTL_MS = 30 * 60 * 1000L
        const val WBI_CLOCK_SKEW_SECONDS = 5L
        const val FILTERED_WBI_CHARACTERS = "!'()*"
        val JSON = Json { ignoreUnknownKeys = true; isLenient = false }
        val MIXIN_KEY_TABLE = intArrayOf(
            46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
            27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
            37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
            22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 52, 44, 34,
        )
    }
}

internal object BilibiliJsonMapper {
    fun parseWeeklySeries(json: String): List<WeeklySeries> {
        val root = parseRoot(json)
        val data = root.requireData("weekly series list")
        return data.array("list", "weekly series list").mapIndexed { index, item ->
            val row = item.objectValue("weekly series[$index]")
            WeeklySeries(row.requiredLong("number", "weekly series[$index]"), row.string("name"), row.string("subject"))
        }
    }

    fun parseWeeklyVideos(json: String): List<WeeklyVideo> {
        val data = parseRoot(json).requireData("weekly videos")
        return data.array("list", "weekly videos").mapIndexed { index, item ->
            val row = item.objectValue("weekly videos[$index]")
            val owner = row.obj("owner")
            val stat = row.obj("stat")
            WeeklyVideo(
                row.requiredLong("aid", "weekly videos[$index]"), row.string("bvid"), row.long("cid"),
                row.string("title"), owner.string("name"), owner.long("mid"), stat.long("view"),
                stat.long("danmaku"), stat.long("reply"), stat.long("favorite"), stat.long("coin"),
                stat.long("share"), stat.long("like"), row.long("duration"), row.string("pic"), row.long("pubdate"),
            )
        }
    }

    fun parseVideoDetails(json: String): BilibiliVideoDetails {
        val data = parseRoot(json).requireData("video detail")
        val owner = data.obj("owner")
        val dimension = data.obj("dimension")
        val stat = data.obj("stat")
        val pages = data.arrayOrEmpty("pages").mapIndexed { index, item ->
            val page = item.objectValue("video pages[$index]")
            val pageDimension = page.obj("dimension")
            VideoPage(
                page.requiredLong("cid", "video pages[$index]"), page.long("page"), page.string("part"),
                page.long("duration"), pageDimension.long("width"), pageDimension.long("height"), page.string("first_frame"),
            )
        }
        return BilibiliVideoDetails(
            data.requiredLong("aid", "video detail"), data.string("bvid"), data.string("title"), data.string("desc").take(200),
            owner.string("name"), owner.long("mid"), stat.long("view"), stat.long("danmaku"), stat.long("reply"),
            stat.long("favorite"), stat.long("coin"), stat.long("share"), stat.long("like"), data.long("duration"),
            dimension.long("width"), dimension.long("height"), data.string("pic"), data.long("pubdate"), pages,
        )
    }

    fun loginStatus(json: String, credentialConfigured: Boolean): BilibiliLoginStatus {
        if (!credentialConfigured) return BilibiliLoginStatus.NOT_CONFIGURED
        val root = parseRoot(json)
        val code = root.long("code")
        if (code != 0L) {
            if (code in setOf(-101L, -102L, -111L, -400L, -401L)) return BilibiliLoginStatus.LOGGED_OUT
            throw remoteError(root, code)
        }
        return if (root.requireData("login status").boolean("isLogin")) {
            BilibiliLoginStatus.LOGGED_IN
        } else BilibiliLoginStatus.LOGGED_OUT
    }

    private fun parseRoot(json: String): JsonObject = try {
        Json { ignoreUnknownKeys = true }.parseToJsonElement(json).jsonObject
    } catch (error: Exception) {
        throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili returned invalid JSON", cause = error)
    }

    private fun remoteError(root: JsonObject, code: Long): BilibiliApiException {
        val kind = when (code) {
            -352L, 429L, -412L -> BilibiliFailureKind.RATE_LIMITED
            -101L, -102L, -111L, -400L, -401L -> BilibiliFailureKind.AUTHENTICATION
            -404L, 12002L, 12061L -> BilibiliFailureKind.NOT_FOUND
            else -> BilibiliFailureKind.REMOTE
        }
        return BilibiliApiException(kind, root.string("message").take(200).ifBlank { "Bilibili API request failed" }, apiCode = code)
    }
}

private fun JsonObject.requireData(label: String): JsonObject {
    val code = requiredLong("code", "$label response")
    if (code != 0L) {
        val kind = when (code) {
            -352L, 429L, -412L -> BilibiliFailureKind.RATE_LIMITED
            -101L, -102L, -111L, -400L, -401L -> BilibiliFailureKind.AUTHENTICATION
            -404L, 12002L, 12061L -> BilibiliFailureKind.NOT_FOUND
            else -> BilibiliFailureKind.REMOTE
        }
        throw BilibiliApiException(kind, string("message").take(200).ifBlank { "$label request failed" }, apiCode = code)
    }
    return this["data"] as? JsonObject
        ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili omitted $label data")
}

private fun JsonElement.objectValue(path: String): JsonObject = this as? JsonObject
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path is not an object")

private fun JsonObject.obj(key: String): JsonObject = when (val value = this[key]) {
    null -> JsonObject(emptyMap())
    is JsonObject -> value
    else -> throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili field $key is not an object")
}

private fun JsonObject.array(key: String, path: String): JsonArray = this[key] as? JsonArray
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path has no list")

private fun JsonObject.arrayOrEmpty(key: String): JsonArray = when (val value = this[key]) {
    null -> JsonArray(emptyList())
    is JsonArray -> value
    else -> throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili field $key is not an array")
}

private fun JsonObject.string(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.longOrNull ?: 0L

private fun JsonObject.requiredLong(key: String, path: String): Long = (this[key] as? JsonPrimitive)?.longOrNull
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili $path is missing $key")

private fun JsonObject.boolean(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull
    ?: throw BilibiliApiException(BilibiliFailureKind.MALFORMED_RESPONSE, "Bilibili login response omitted isLogin")
