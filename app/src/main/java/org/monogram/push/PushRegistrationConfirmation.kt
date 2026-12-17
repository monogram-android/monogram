package org.monogram.push

internal data class PushRegistrationKey(
    val accountUserId: Long,
    val tokenType: Int,
    val token: String,
    val secret: List<Byte>,
    val noMuted: Boolean,
    val appSandbox: Boolean,
    val otherUserIds: List<Long>,
    val providerConfiguration: List<String>,
) {
    override fun toString(): String = "PushRegistrationKey(accountUserId=$accountUserId)"
}

/** Confirmation is local to this coordinator, never inferred from a persisted token or status. */
internal class PushRegistrationConfirmation(
    private val publishValidity: (Long) -> Unit,
) {
    internal data class Attempt(val generation: Long, val key: PushRegistrationKey)

    private var generation = 0L
    private var request: PushRegistrationKey? = null
    private var confirmedAtMs: Long? = null
    private var stopped = false

    @Synchronized
    fun begin(key: PushRegistrationKey, expectedGeneration: Long): Attempt? {
        if (expectedGeneration != generation) return null
        if (stopped || key.accountUserId <= 0L || key.token.isBlank()) return null
        if (request != key) {
            invalidate()
            request = key
        }
        return Attempt(generation, key)
    }

    @Synchronized
    fun currentGeneration(): Long = generation

    @Synchronized
    fun prepare(key: PushRegistrationKey?): Long {
        if (key == null || request != key) invalidate()
        return generation
    }

    @Synchronized
    fun providerFailed(expectedGeneration: Long, publish: () -> Unit = {}): Boolean {
        if (stopped || expectedGeneration != generation) return false
        invalidate()
        publish()
        return true
    }

    @Synchronized
    fun isCurrent(attempt: Attempt): Boolean =
        !stopped && attempt.generation == generation && attempt.key == request

    @Synchronized
    fun isConfirmed(attempt: Attempt, nowMs: Long): Boolean {
        val confirmed = confirmedAtMs ?: return false
        return isCurrent(attempt) && nowMs >= confirmed && nowMs - confirmed < RENEW_AFTER_MS
    }

    @Synchronized
    fun finish(attempt: Attempt, succeeded: Boolean, nowMs: Long, publish: () -> Unit = {}): Boolean {
        if (!isCurrent(attempt)) return false
        val wasConfirmed = confirmedAtMs != null
        confirmedAtMs = nowMs.takeIf { succeeded }
        publish()
        if (succeeded || wasConfirmed) publishValidity(if (succeeded) REFRESH_INTERVAL_MS else 0L)
        return true
    }

    @Synchronized
    fun ifCurrent(attempt: Attempt, action: () -> Unit): Boolean {
        if (!isCurrent(attempt)) return false
        action()
        return true
    }

    @Synchronized
    fun invalidate(stop: Boolean = false): Long {
        generation++
        val hadRequest = request != null
        request = null
        confirmedAtMs = null
        stopped = stopped || stop
        if (hadRequest) publishValidity(0L)
        return generation
    }

    companion object {
        const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val RENEW_CHECK_INTERVAL_MS = 60L * 60L * 1000L
        const val RENEW_AFTER_MS = REFRESH_INTERVAL_MS - 2 * RENEW_CHECK_INTERVAL_MS
    }
}
