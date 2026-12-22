package com.zonik.app.media

/**
 * Decides when to prepare the player again after a network error. Each failed prepare has already
 * retried its download for up to two minutes (resilientErrorPolicy in ZonikMediaService), so this
 * waits 1, 2, 4, 8, 16, then 30 seconds between them and stops once ten minutes have passed since
 * the first failure. Without an end the phone kept trying for as long as the server was away.
 */
internal class RetryBackoff(private val limitMs: Long = 10 * 60_000L) {
    private var attempts = 0
    private var firstFailureMs = 0L

    /** How long to wait before the next try, or null when it is time to give up. */
    fun nextDelayMs(nowMs: Long): Long? {
        if (attempts == 0) firstFailureMs = nowMs
        if (nowMs - firstFailureMs >= limitMs) return null
        val delay = if (attempts < 5) 1_000L shl attempts else 30_000L
        attempts++
        return delay
    }

    fun reset() { attempts = 0 }
}
