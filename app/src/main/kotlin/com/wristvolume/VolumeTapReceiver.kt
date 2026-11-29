package com.wristvolume

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import java.util.concurrent.Executors

/**
 * The tap action of "Vol +", "Vol −" and "Mute" (VOL-zq40cu). Not exported; nothing opens. Acts on
 * the target "Wrist volume" shows (last changed in 30 min, else the soundbar): takes its level
 * (saved under 5 s ago, else read live), sends one volume_set / volume_mute, all within
 * [Tunables.TAP_BUDGET_MS] of the tap, then saves it, ticks and asks the face to redraw. Taps run
 * one at a time, in order, so a quick second tap builds on the first. A failure is only logged.
 */
class VolumeTapReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val kind = TapKind.fromAction(intent.action) ?: return
        val budget = Budget.startingNow(Tunables.TAP_BUDGET_MS)
        val app = ctx.applicationContext
        val pending = goAsync()
        worker.execute {
            try {
                tap(app, kind, budget)
            } catch (e: Exception) {
                Log.i(TAG, "tap $kind failed: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }

    private fun tap(ctx: Context, kind: TapKind, budget: Budget) {
        val start = System.currentTimeMillis()
        val store = Store(ctx)
        val soundbar = Target.parseList(BuildConfig.TARGETS).first()
        val t = complicationTarget(store.controlled(), store.controlledAtMs(), start, soundbar)
        val urls = BuildConfig.HA_URLS.split(',').map { it.trim() }
        val client = HaClient(urls, BuildConfig.HA_TOKEN,
            initialPreferred = HaClient.initialIndex(urls, store.preferredUrl(), store.preferredAtMs(), start),
            perf = PerfLog.get(ctx))

        val held = tapBase(store.lastLevel(t.entity), store.levelAtMs(t.entity), start)
        val base = held ?: client.getLevel(t.entity, budget)
        if (base == null) {
            Log.i(TAG, "tap $kind on ${t.entity}: no volume (offline), nothing sent")
            return
        }
        val send = tapSend(kind, base, limiter(t.entity), SystemClock.elapsedRealtime())
        if (send == null) {
            Log.i(TAG, "tap $kind on ${t.entity}: nothing to do at $base")
            return
        }
        when (send) {
            is TapSend.Volume -> client.setVolume(t.entity, send.percent, budget)
            is TapSend.Mute -> client.setMute(t.entity, send.muted, budget)
        }
        val after = applied(base, send)
        store.saveLevel(t.entity, after)
        store.saveControlled(t)
        store.savePreferredUrl(client.preferredUrl)
        Log.i(TAG, "tap $kind on ${t.entity}: $base -> $after ok in ${System.currentTimeMillis() - start} ms " +
            "(base ${if (held != null) "held" else "read"}, via ${client.preferredUrl.substringBefore(".ui.")})")
        tick(ctx)
        VolumeComplicationService.requestUpdate(ctx)
    }

    @Suppress("DEPRECATION")
    private fun tick(ctx: Context) {
        // A background app's touch vibration is dropped; a notification-usage one is not (stopwatch-complication).
        val attrs = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
        ctx.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK), attrs)
    }

    companion object {
        private const val TAG = "WristVolume"

        /** One tap at a time, in order. */
        private val worker = Executors.newSingleThreadExecutor()

        /** Per entity, for the process's life: a burst of + taps rises at most MAX_UP_PER_SECOND a second. */
        private val limiters = HashMap<String, UpLimiter>()

        private fun limiter(entity: String): UpLimiter =
            limiters.getOrPut(entity) { UpLimiter(Tunables.MAX_UP_PER_SECOND) } // only the worker thread touches it
    }
}
