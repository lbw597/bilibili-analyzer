package com.lbw597.bilibilianalyzer.data.collector

import kotlinx.coroutines.delay
import kotlin.math.pow

fun interface CollectorSleeper {
    suspend fun sleep(millis: Long)
}

private object CoroutineCollectorSleeper : CollectorSleeper {
    override suspend fun sleep(millis: Long) {
        if (millis > 0) delay(millis)
    }
}

data class RateLimiterStats(
    val currentDelayMillis: Long,
    val totalSuccesses: Long,
    val totalFailures: Long,
    val consecutiveSuccesses: Int,
    val consecutiveFailures: Int,
)

/** Mirrors adaptive_retry.AdaptiveRateLimiter with an injectable suspend clock for JVM tests. */
class AdaptiveRateLimiter(
    private val baseDelayMillis: Long = 5_000,
    private val minDelayMillis: Long = 500,
    private val maxDelayMillis: Long = 120_000,
    private val decreaseFactor: Double = 0.8,
    private val increaseFactor: Double = 2.0,
    private val successWindow: Int = 5,
    private val jitterFraction: Double = 0.3,
    private val sleeper: CollectorSleeper = CoroutineCollectorSleeper,
    private val randomUnit: () -> Double = { kotlin.random.Random.nextDouble() },
) {
    private var currentDelay = baseDelayMillis
    private var consecutiveSuccesses = 0
    private var consecutiveFailures = 0
    private var totalSuccesses = 0L
    private var totalFailures = 0L

    init {
        require(minDelayMillis >= 0 && baseDelayMillis >= minDelayMillis)
        require(maxDelayMillis >= baseDelayMillis)
        require(decreaseFactor in 0.0..1.0 && increaseFactor >= 1.0)
        require(successWindow > 0 && jitterFraction in 0.0..1.0)
    }

    @Synchronized
    fun currentDelayMillis(): Long = currentDelay

    @Synchronized
    fun recordSuccess() {
        totalSuccesses++
        consecutiveSuccesses++
        consecutiveFailures = 0
        if (consecutiveSuccesses >= successWindow) {
            currentDelay = maxOf(minDelayMillis, (currentDelay * decreaseFactor).toLong())
            consecutiveSuccesses = 0
        }
    }

    @Synchronized
    fun recordFailure(isRateLimit: Boolean = true) {
        totalFailures++
        consecutiveFailures++
        consecutiveSuccesses = 0
        if (isRateLimit) {
            currentDelay = minOf(maxDelayMillis, (currentDelay * increaseFactor).toLong())
        }
    }

    suspend fun waitBeforeNext() {
        val nominal = currentDelayMillis()
        val unit = randomUnit().coerceIn(0.0, 1.0)
        val multiplier = 1.0 - jitterFraction + 2.0 * jitterFraction * unit
        sleeper.sleep((nominal * multiplier).toLong().coerceAtLeast(0))
    }

    @Synchronized
    fun stats(): RateLimiterStats = RateLimiterStats(
        currentDelayMillis = currentDelay,
        totalSuccesses = totalSuccesses,
        totalFailures = totalFailures,
        consecutiveSuccesses = consecutiveSuccesses,
        consecutiveFailures = consecutiveFailures,
    )

    @Synchronized
    fun reset() {
        currentDelay = baseDelayMillis
        consecutiveSuccesses = 0
        consecutiveFailures = 0
        totalSuccesses = 0
        totalFailures = 0
    }

    companion object {
        fun comments(sleeper: CollectorSleeper = CoroutineCollectorSleeper) = AdaptiveRateLimiter(
            baseDelayMillis = 5_000,
            minDelayMillis = 2_000,
            maxDelayMillis = 15_000,
            decreaseFactor = 0.85,
            increaseFactor = 2.0,
            successWindow = 5,
            sleeper = sleeper,
        )

        fun danmaku(sleeper: CollectorSleeper = CoroutineCollectorSleeper) = AdaptiveRateLimiter(
            baseDelayMillis = 600,
            minDelayMillis = 300,
            maxDelayMillis = 3_000,
            decreaseFactor = 0.8,
            increaseFactor = 2.0,
            successWindow = 5,
            sleeper = sleeper,
        )

        fun interVideo(sleeper: CollectorSleeper = CoroutineCollectorSleeper) = AdaptiveRateLimiter(
            baseDelayMillis = 30_000,
            minDelayMillis = 10_000,
            maxDelayMillis = 90_000,
            decreaseFactor = 0.8,
            increaseFactor = 1.5,
            successWindow = 3,
            sleeper = sleeper,
        )
    }
}

/** Retry timing from comments.py: six transport retries and eight 403/412 retries. */
object CollectorRetryPolicy {
    const val MAX_NETWORK_RETRIES = 6
    const val MAX_RATE_LIMIT_RETRIES = 8

    /** Attempt is one-based. Null means exhausted/unsupported and the safe failure is rethrown. */
    fun delayMillis(failure: CollectorRequestFailure, attempt: Int): Long? {
        if (attempt <= 0) return null
        return when (failure) {
            CollectorRequestFailure.TRANSPORT -> {
                if (attempt > MAX_NETWORK_RETRIES) null
                else minOf(15_000.0 * 2.0.pow(attempt - 1), 240_000.0).toLong()
            }
            CollectorRequestFailure.RATE_LIMIT_412 -> {
                if (attempt > MAX_RATE_LIMIT_RETRIES) null
                else minOf(attempt * 30_000L + 10_000L, 180_000L)
            }
            CollectorRequestFailure.BLOCKED_403 -> {
                if (attempt > MAX_RATE_LIMIT_RETRIES) null else attempt * 20_000L
            }
        }
    }
}

/** Retries only safe, classified transport/status failures; response bodies are never retained. */
class CollectorRequestExecutor(
    private val sleeper: CollectorSleeper = CoroutineCollectorSleeper,
) {
    suspend fun <T> execute(limiter: AdaptiveRateLimiter?, request: suspend () -> T): T {
        val attempts = mutableMapOf<CollectorRequestFailure, Int>()
        while (true) {
            try {
                val value = request()
                limiter?.recordSuccess()
                return value
            } catch (failure: CollectorRequestException) {
                val attempt = (attempts[failure.failure] ?: 0) + 1
                attempts[failure.failure] = attempt
                val waitMillis = CollectorRetryPolicy.delayMillis(failure.failure, attempt)
                if (waitMillis == null) {
                    limiter?.recordFailure(isRateLimit = failure.failure != CollectorRequestFailure.TRANSPORT)
                    throw failure
                }
                limiter?.recordFailure(isRateLimit = failure.failure != CollectorRequestFailure.TRANSPORT)
                sleeper.sleep(waitMillis)
            }
        }
    }
}
