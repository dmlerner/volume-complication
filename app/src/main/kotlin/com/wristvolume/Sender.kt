package com.wristvolume

import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Latest value wins, one request in flight. [submit] never blocks: if a send is running, the value
 * is parked (replacing any older parked value); when the send returns, the newest parked value is
 * sent if it differs from what was just sent. Callbacks run on the worker [executor], not the caller.
 *
 * [send] does the network call and may throw; the failure goes to [onFailure] and parked values
 * are still sent afterwards (the next value may well succeed).
 */
class Sender<T : Any>(
    private val send: (T) -> Unit,
    private val onSuccess: (T) -> Unit = {},
    private val onFailure: (T, Exception) -> Unit = { _, _ -> },
    private val executor: Executor = Executors.newSingleThreadExecutor { r -> Thread(r, "volume-sender").apply { isDaemon = true } },
) {
    private val lock = Any()
    private var inFlight = false
    private var parked: T? = null

    fun submit(value: T) {
        synchronized(lock) {
            if (inFlight) {
                parked = value
                return
            }
            inFlight = true
        }
        executor.execute { run(value) }
    }

    /** Forgets the parked value, if any (the picker moved to another target); a send in flight still finishes. */
    fun dropParked() {
        synchronized(lock) { parked = null }
    }

    private fun run(first: T) {
        var value = first
        while (true) {
            try {
                send(value)
                onSuccess(value)
            } catch (e: Exception) {
                onFailure(value, e)
            }
            synchronized(lock) {
                val next = parked
                parked = null
                if (next == null || next == value) {
                    inFlight = false
                    return
                }
                value = next
            }
        }
    }
}
