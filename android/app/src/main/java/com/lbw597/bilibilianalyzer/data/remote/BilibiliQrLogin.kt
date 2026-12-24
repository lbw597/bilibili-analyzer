package com.lbw597.bilibilianalyzer.data.remote

import com.lbw597.bilibilianalyzer.data.security.SessdataNormalizer
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

private const val QR_GENERATE_PATH = "/x/passport-login/web/qrcode/generate"
private const val QR_POLL_PATH = "/x/passport-login/web/qrcode/poll"

/** The QR challenge deliberately redacts both the URL token and qrcode key from toString(). */
class BilibiliQrChallenge internal constructor(
    val url: String,
    internal val key: String,
    val expiresAtEpochMillis: Long,
) {
    override fun toString(): String =
        "BilibiliQrChallenge(url=<redacted>, key=<redacted>, expiresAtEpochMillis=$expiresAtEpochMillis)"
}

sealed class BilibiliQrPollResult {
    data object WaitingForScan : BilibiliQrPollResult()
    data object WaitingForConfirmation : BilibiliQrPollResult()
    data object Expired : BilibiliQrPollResult()

    /** SESSDATA is available to the caller for immediate encrypted storage; it is never in toString(). */
    class Success(val sessdata: String) : BilibiliQrPollResult() {
        override fun toString(): String = "BilibiliQrPollResult.Success(sessdata=<redacted>)"
    }
}

enum class BilibiliQrFailureKind { NETWORK, HTTP, MALFORMED_RESPONSE, REMOTE }

/** Does not retain response JSON, Cookie headers, qrcode keys, or SESSDATA. */
class BilibiliQrLoginException(
    val kind: BilibiliQrFailureKind,
    message: String,
    val httpStatus: Int? = null,
    val apiCode: Long? = null,
) : IOException(message)

/** Minimal transport boundary used by the API and deterministic JVM tests. */
internal class BilibiliQrHttpResponse(
    val statusCode: Int,
    val body: String,
    val setCookies: List<String> = emptyList(),
) {
    override fun toString(): String =
        "BilibiliQrHttpResponse(statusCode=$statusCode, body=<redacted>, setCookies=<redacted>)"
}

private data class QrEnvelope(val root: JsonObject, val setCookies: List<String>)

internal fun interface BilibiliQrTransport {
    suspend fun get(path: String, query: Map<String, String>): BilibiliQrHttpResponse
}

/**
 * Pure API layer for Bilibili's web QR login flow. Call start/poll from an IO dispatcher.
 * The default transport is pinned to HTTPS passport.bilibili.com, rejects redirects, and
 * bounds both time and response size. A caller must persist Success.sessdata using the
 * existing encrypted credential store; this class never persists or logs it.
 */
class BilibiliQrLogin internal constructor(
    private val transport: BilibiliQrTransport,
    private val nowMillis: () -> Long,
) {
    constructor() : this(OkHttpBilibiliQrTransport(), System::currentTimeMillis)

    suspend fun start(): BilibiliQrChallenge {
        val root = request(QR_GENERATE_PATH).root
        val data = root.requiredObject("data", "QR generate response")
        val url = validateOfficialUrl(data.requiredString("url", "QR generate response"))
        val key = data.requiredString("qrcode_key", "QR generate response")
        if (!QRCODE_KEY_PATTERN.matches(key)) {
            throw malformed("QR generate response contains an invalid qrcode key")
        }
        val ttlSeconds = data.long("expires_in")?.takeIf { it > 0 }
            ?: data.long("ttl")?.takeIf { it > 0 }
            ?: DEFAULT_QR_TTL_SECONDS
        val boundedTtl = ttlSeconds.coerceIn(1, MAX_QR_TTL_SECONDS)
        return BilibiliQrChallenge(url, key, nowMillis() + boundedTtl * 1000L)
    }

    suspend fun poll(challenge: BilibiliQrChallenge): BilibiliQrPollResult {
        if (nowMillis() >= challenge.expiresAtEpochMillis) return BilibiliQrPollResult.Expired
        val response = request(QR_POLL_PATH, mapOf("qrcode_key" to challenge.key))
        val root = response.root
        val data = root.requiredObject("data", "QR poll response")
        return when (data.requiredLong("code", "QR poll response")) {
            QR_SUCCESS -> BilibiliQrPollResult.Success(extractSessdata(data, response.setCookies))
            QR_EXPIRED -> BilibiliQrPollResult.Expired
            QR_SCANNED -> BilibiliQrPollResult.WaitingForConfirmation
            QR_WAITING -> BilibiliQrPollResult.WaitingForScan
            else -> throw BilibiliQrLoginException(
                BilibiliQrFailureKind.REMOTE,
                "Bilibili QR login returned an unsupported status",
                apiCode = data.long("code"),
            )
        }
    }

    private suspend fun request(path: String, query: Map<String, String> = emptyMap()): QrEnvelope {
        val response = try {
            transport.get(path, query)
        } catch (error: CancellationException) {
            throw error
        } catch (error: BilibiliQrLoginException) {
            throw error
        } catch (_: Exception) {
            throw BilibiliQrLoginException(BilibiliQrFailureKind.NETWORK, "Bilibili QR request failed")
        }
        if (response.statusCode !in 200..299) {
            throw BilibiliQrLoginException(
                BilibiliQrFailureKind.HTTP,
                "Bilibili QR request returned an HTTP error",
                httpStatus = response.statusCode,
            )
        }
        val root = try {
            JSON.parseToJsonElement(response.body).jsonObject
        } catch (error: Exception) {
            throw BilibiliQrLoginException(
                BilibiliQrFailureKind.MALFORMED_RESPONSE,
                "Bilibili QR response is not valid JSON",
            )
        }
        val rootCode = root.long("code")
        if (rootCode == null) throw malformed("Bilibili QR response omitted code")
        if (rootCode != 0L) {
            throw BilibiliQrLoginException(
                BilibiliQrFailureKind.REMOTE,
                "Bilibili QR request was rejected",
                apiCode = rootCode,
            )
        }
        return QrEnvelope(root, response.setCookies)
    }

    private fun extractSessdata(data: JsonObject, setCookies: List<String>): String {
        val fromCookie = setCookies.asSequence()
            .map { it.substringBefore(';') }
            .filter { it.substringBefore('=').trim() == "SESSDATA" }
            .mapNotNull(::normalizeSessdataOrNull)
            .firstOrNull()
        if (fromCookie != null) return fromCookie

        val callback = data.string("url")?.let { validateCallbackUrl(it) }
        val encodedValue = callback?.encodedQuery.orEmpty()
            .split('&')
            .asSequence()
            .mapNotNull { field ->
                val separator = field.indexOf('=')
                if (separator <= 0) return@mapNotNull null
                val name = field.substring(0, separator)
                if (name == "SESSDATA") field.substring(separator + 1) else null
            }
            .firstOrNull()
        return normalizeSessdataOrNull(encodedValue)
            ?: throw malformed("Bilibili QR success omitted a valid SESSDATA cookie")
    }

    private fun normalizeSessdataOrNull(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val value = raw.substringBefore(';').substringAfter("SESSDATA=", raw)
        return runCatching { SessdataNormalizer.normalize(value) }.getOrNull()
    }

    private fun validateOfficialUrl(raw: String): String =
        validateUrl(raw, setOf(PASSPORT_HOST, ACCOUNT_HOST)).toString()

    private fun validateCallbackUrl(raw: String): HttpUrl =
        validateUrl(raw, setOf(PASSPORT_HOST, CALLBACK_HOST))

    private fun validateUrl(raw: String, allowedHosts: Set<String>): HttpUrl {
        val parsed = try { raw.toHttpUrl() } catch (_: Exception) { throw malformed("Bilibili QR URL is invalid") }
        if (parsed.scheme != "https" || parsed.host !in allowedHosts ||
            parsed.port != HTTPS_PORT || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
            parsed.fragment != null || parsed.encodedPath.isEmpty()
        ) throw malformed("Bilibili QR URL is not an official HTTPS URL")
        return parsed
    }

    private fun malformed(message: String) =
        BilibiliQrLoginException(BilibiliQrFailureKind.MALFORMED_RESPONSE, message)

    private companion object {
        const val PASSPORT_HOST = "passport.bilibili.com"
        const val ACCOUNT_HOST = "account.bilibili.com"
        const val CALLBACK_HOST = "passport.biligame.com"
        const val HTTPS_PORT = 443
        const val QR_SUCCESS = 0L
        const val QR_EXPIRED = 86038L
        const val QR_SCANNED = 86090L
        const val QR_WAITING = 86101L
        const val DEFAULT_QR_TTL_SECONDS = 180L
        const val MAX_QR_TTL_SECONDS = 600L
        val QRCODE_KEY_PATTERN = Regex("^[A-Za-z0-9._~-]{1,512}$")
        val JSON = Json { ignoreUnknownKeys = true; isLenient = false }
    }
}

private class OkHttpBilibiliQrTransport(
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .build(),
) : BilibiliQrTransport {
    override suspend fun get(path: String, query: Map<String, String>): BilibiliQrHttpResponse {
        if (path != QR_GENERATE_PATH && path != QR_POLL_PATH) {
            throw BilibiliQrLoginException(BilibiliQrFailureKind.MALFORMED_RESPONSE, "QR endpoint is not allowed")
        }
        val url = BASE_URL.newBuilder().addPathSegments(path.removePrefix("/"))
            .apply { query.toSortedMap().forEach { (key, value) -> addQueryParameter(key, value) } }.build()
        val request = Request.Builder().url(url).header("Accept", "application/json")
            .header("User-Agent", USER_AGENT).get().build()
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(
                        BilibiliQrLoginException(BilibiliQrFailureKind.NETWORK, "Bilibili QR request failed"),
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val body = it.body ?: throw BilibiliQrLoginException(
                                BilibiliQrFailureKind.MALFORMED_RESPONSE, "Bilibili QR response body is empty",
                                httpStatus = it.code,
                            )
                            if (body.contentLength() > MAX_RESPONSE_BYTES) throw BilibiliQrLoginException(
                                BilibiliQrFailureKind.MALFORMED_RESPONSE, "Bilibili QR response is too large",
                                httpStatus = it.code,
                            )
                            val output = ByteArrayOutputStream()
                            body.byteStream().use { input ->
                                val buffer = ByteArray(8192)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    if (output.size() + count > MAX_RESPONSE_BYTES) throw BilibiliQrLoginException(
                                        BilibiliQrFailureKind.MALFORMED_RESPONSE, "Bilibili QR response is too large",
                                        httpStatus = it.code,
                                    )
                                    output.write(buffer, 0, count)
                                }
                            }
                            val text = try {
                                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                                    .decode(ByteBuffer.wrap(output.toByteArray())).toString()
                            } catch (_: CharacterCodingException) {
                                throw BilibiliQrLoginException(
                                    BilibiliQrFailureKind.MALFORMED_RESPONSE,
                                    "Bilibili QR response is not valid UTF-8", httpStatus = it.code,
                                )
                            }
                            if (continuation.isActive) continuation.resume(
                                BilibiliQrHttpResponse(it.code, text, it.headers("Set-Cookie")),
                            )
                        }
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(
                            if (error is BilibiliQrLoginException) error
                            else BilibiliQrLoginException(BilibiliQrFailureKind.NETWORK, "Bilibili QR request failed"),
                        )
                    }
                }
            })
        }
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 1 * 1024 * 1024
        const val USER_AGENT = "BilibiliAnalyzerAndroid/0.1 (Android; QR login)"
        val BASE_URL: HttpUrl = "https://passport.bilibili.com/".toHttpUrl()
    }
}

private fun JsonObject.requiredObject(key: String, path: String): JsonObject =
    this[key] as? JsonObject ?: throw BilibiliQrLoginException(
        BilibiliQrFailureKind.MALFORMED_RESPONSE, "Bilibili $path omitted $key",
    )

private fun JsonObject.requiredString(key: String, path: String): String =
    string(key)?.takeIf { it.isNotBlank() } ?: throw BilibiliQrLoginException(
        BilibiliQrFailureKind.MALFORMED_RESPONSE, "Bilibili $path omitted $key",
    )

private fun JsonObject.requiredLong(key: String, path: String): Long =
    long(key) ?: throw BilibiliQrLoginException(
        BilibiliQrFailureKind.MALFORMED_RESPONSE, "Bilibili $path omitted $key",
    )

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
