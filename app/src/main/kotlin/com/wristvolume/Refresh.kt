package com.wristvolume

import java.util.concurrent.atomic.AtomicBoolean

/** Connect and read timeouts for one HTTP attempt. */
data class Timeouts(val connectMs: Int, val readMs: Int)

/**
 * A total time budget shared by the attempts of one HA call (LAN, then Nabu Casa): each attempt gets
 * its usual timeouts cut to what is left, and none starts with less than [MIN_ATTEMPT_MS] left. Used by
 * the complication's periodic read (VOL-1emzus), which must answer the watch face quickly.
 */
class Budget(private val totalMs: Long, private val startMs: Long, private val clock: () -> Long) {
    /** Timeouts for the next attempt, or null if too little time is left to try one. */
    fun next(lan: Boolean): Timeouts? {
        val left = totalMs - (clock() - startMs)
        if (left < MIN_ATTEMPT_MS) return null
        val usual = HaClient.usualTimeouts(lan)
        // Keep a third of what is left (at least MIN_READ_MS) for the read; 0 would mean "no timeout"
        // to HttpURLConnection, and a TLS handshake runs on the read timeout.
        val connect = minOf(usual.connectMs.toLong(), left - maxOf(MIN_READ_MS, left / 3))
        val read = minOf(usual.readMs.toLong(), left - connect)
        return Timeouts(connect.toInt(), read.toInt())
    }

    companion object {
        const val MIN_ATTEMPT_MS = 1_000L
        const val MIN_READ_MS = 500L

        fun startingNow(totalMs: Long, clock: () -> Long = System::currentTimeMillis) = Budget(totalMs, clock(), clock)
    }
}

/**
 * When the complication's periodic update reads the level from HA: not if the stored level is younger
 * than [Tunables.FRESH_SKIP_MS] (the screen just wrote it), and never two reads at once.
 */
class FreshRead {
    private val inFlight = AtomicBoolean(false)

    /** True if a level saved at [savedAtMs] (0 = never) is old enough to read again at [nowMs]. */
    fun due(savedAtMs: Long, nowMs: Long): Boolean = nowMs - savedAtMs !in 0 until Tunables.FRESH_SKIP_MS

    /** Claims the single read slot; false if a read is still running. Pair with [finish]. */
    fun tryStart(): Boolean = inFlight.compareAndSet(false, true)

    fun finish() = inFlight.set(false)
}
