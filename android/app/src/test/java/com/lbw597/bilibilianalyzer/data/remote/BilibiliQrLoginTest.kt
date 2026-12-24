package com.lbw597.bilibilianalyzer.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

class BilibiliQrLoginTest {
    @Test
    fun startAndPollExposeOfficialWaitingStatesAndSendOnlyTheOpaqueKey() = runBlocking {
        val transport = QueueTransport(generateResponse(), pollResponse(86101), pollResponse(86090), pollResponse(86038))
        val login = BilibiliQrLogin(transport, { 1_000L })
        val challenge = login.start()
        assertEquals("https://passport.bilibili.com/h5/passport/login/scan?token=qr", challenge.url)
        assertTrue(challenge.expiresAtEpochMillis > 1_000L)
        assertEquals(BilibiliQrPollResult.WaitingForScan, login.poll(challenge))
        assertEquals(BilibiliQrPollResult.WaitingForConfirmation, login.poll(challenge))
        assertEquals(BilibiliQrPollResult.Expired, login.poll(challenge))
        assertEquals("/x/passport-login/web/qrcode/poll", transport.requests[1].first)
        assertEquals(mapOf("qrcode_key" to "opaque-key"), transport.requests[1].second)
        assertFalse(challenge.toString().contains("opaque-key"))
    }

    @Test
    fun currentAccountHostQrUrlIsAccepted() = runBlocking {
        val transport = QueueTransport(
            BilibiliQrHttpResponse(
                200,
                """{"code":0,"data":{"url":"https://account.bilibili.com/h5/account-h5/auth/scan-web?token=qr","qrcode_key":"opaque-key"}}""",
            ),
        )
        val challenge = BilibiliQrLogin(transport, { 1_500L }).start()
        assertTrue(challenge.url.startsWith("https://account.bilibili.com/"))
    }

    @Test
    fun accountHostLookalikeIsRejected() = runBlocking {
        val transport = QueueTransport(
            BilibiliQrHttpResponse(
                200,
                """{"code":0,"data":{"url":"https://account.bilibili.com.evil.example/scan?token=qr","qrcode_key":"opaque-key"}}""",
            ),
        )
        val error = expectQrFailure { BilibiliQrLogin(transport, { 1_750L }).start() }
        assertEquals(BilibiliQrFailureKind.MALFORMED_RESPONSE, error.kind)
    }

    @Test
    fun successfulCookieIsValidatedAndRedactedFromResultString() = runBlocking {
        val transport = QueueTransport(generateResponse(), pollResponse(0, setCookies = listOf("SESSDATA=synthetic-session-cookie-123; Path=/; HttpOnly")))
        val login = BilibiliQrLogin(transport, { 2_000L })
        val success = login.poll(login.start()) as BilibiliQrPollResult.Success
        assertEquals("synthetic-session-cookie-123", success.sessdata)
        assertFalse(success.toString().contains("synthetic-session-cookie-123"))
        assertFalse(success.toString().contains("SESSDATA"))
    }

    @Test
    fun successfulCallbackUrlIsAcceptedOnControlledBiligameHost() = runBlocking {
        val transport = QueueTransport(
            generateResponse(),
            pollResponse(0, callbackUrl = "https://passport.biligame.com/crossDomain?SESSDATA=synthetic-session-cookie-123&bili_jct=x"),
        )
        val login = BilibiliQrLogin(transport, { 3_000L })
        val success = login.poll(login.start()) as BilibiliQrPollResult.Success
        assertEquals("synthetic-session-cookie-123", success.sessdata)
    }

    @Test
    fun successCallbackUrlOnForeignHostIsRejected() = runBlocking {
        val transport = QueueTransport(
            generateResponse(),
            pollResponse(0, callbackUrl = "https://evil.example/crossDomain?SESSDATA=synthetic-session-cookie-123"),
        )
        val login = BilibiliQrLogin(transport, { 3_500L })
        val challenge = login.start()
        val error = expectQrFailure { login.poll(challenge) }
        assertEquals(BilibiliQrFailureKind.MALFORMED_RESPONSE, error.kind)
        assertFalse(error.toString().contains("synthetic-session-cookie-123"))
    }

    @Test
    fun malformedGenerateUrlAndMissingFieldsFailWithoutLeakingPayload() = runBlocking {
        val evil = QueueTransport(BilibiliQrHttpResponse(200, """{"code":0,"data":{"url":"https://evil.example/qr","qrcode_key":"secret-key"}}"""))
        val error = expectQrFailure { BilibiliQrLogin(evil, { 4_000L }).start() }
        assertEquals(BilibiliQrFailureKind.MALFORMED_RESPONSE, error.kind)
        assertFalse(error.toString().contains("secret-key"))

        val missingKey = QueueTransport(BilibiliQrHttpResponse(200, """{"code":0,"data":{"url":"https://passport.bilibili.com/qr"}}"""))
        val missingError = expectQrFailure { BilibiliQrLogin(missingKey, { 4_000L }).start() }
        assertEquals(BilibiliQrFailureKind.MALFORMED_RESPONSE, missingError.kind)
    }

    @Test
    fun expiredChallengeDoesNotPollAndRedirectResponsesAreRejected() = runBlocking {
        var now = 5_000L
        val transport = QueueTransport(generateResponse(expiresIn = 1))
        val login = BilibiliQrLogin(transport) { now }
        val challenge = login.start()
        now = challenge.expiresAtEpochMillis
        assertEquals(BilibiliQrPollResult.Expired, login.poll(challenge))
        assertEquals(1, transport.requests.size)

        val redirect = QueueTransport(BilibiliQrHttpResponse(302, """{"code":0}"""))
        val redirectError = expectQrFailure { BilibiliQrLogin(redirect, { 6_000L }).start() }
        assertEquals(BilibiliQrFailureKind.HTTP, redirectError.kind)
        assertEquals(302, redirectError.httpStatus)
    }

    private fun generateResponse(expiresIn: Long = 180) = BilibiliQrHttpResponse(
        200,
        """{"code":0,"data":{"url":"https://passport.bilibili.com/h5/passport/login/scan?token=qr","qrcode_key":"opaque-key","expires_in":$expiresIn}}""",
    )

    private fun pollResponse(code: Long, setCookies: List<String> = emptyList(), callbackUrl: String? = null): BilibiliQrHttpResponse {
        val callbackField = callbackUrl?.let { ",\"url\":\"" + it + "\"" }.orEmpty()
        return BilibiliQrHttpResponse(200, """{"code":0,"data":{"code":$code$callbackField}}""", setCookies)
    }

    @Test
    fun successWithoutSessdataAndHttp403FailWithoutResponseBody() = runBlocking {
        val missingCookie = QueueTransport(generateResponse(), pollResponse(0))
        val missingLogin = BilibiliQrLogin(missingCookie, { 7_000L })
        val missingChallenge = missingLogin.start()
        val missing = expectQrFailure { missingLogin.poll(missingChallenge) }
        assertEquals(BilibiliQrFailureKind.MALFORMED_RESPONSE, missing.kind)

        val forbidden = QueueTransport(
            generateResponse(),
            BilibiliQrHttpResponse(403, "credential-like-secret-response"),
        )
        val login = BilibiliQrLogin(forbidden, { 8_000L })
        val challenge = login.start()
        val error = expectQrFailure { login.poll(challenge) }
        assertEquals(BilibiliQrFailureKind.HTTP, error.kind)
        assertEquals(403, error.httpStatus)
        assertFalse(error.toString().contains("credential-like-secret-response"))
    }

    private suspend fun expectQrFailure(block: suspend () -> Unit): BilibiliQrLoginException = try {
        block()
        throw AssertionError("expected BilibiliQrLoginException")
    } catch (error: BilibiliQrLoginException) {
        error
    }

    private class QueueTransport(vararg responses: BilibiliQrHttpResponse) : BilibiliQrTransport {
        private val queue = ArrayDeque<BilibiliQrHttpResponse>().apply { responses.forEach(::addLast) }
        val requests = mutableListOf<Pair<String, Map<String, String>>>()
        override suspend fun get(path: String, query: Map<String, String>): BilibiliQrHttpResponse {
            requests += path to query
            return queue.pollFirst() ?: error("unexpected QR request")
        }
    }
}
