package com.wristvolume

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * The volume screen. Opens on the target picked in the last 5 min (else the soundbar) with its last
 * known level dimmed, reads the target list from HA (which also picks the default), then follows the
 * crown and taps optimistically; sends go through [Sender] (latest wins) and the real level is
 * re-read shortly after. Tap the name or swipe to switch targets. Closes itself
 * [Tunables.IDLE_CLOSE_MS] after the last input.
 */
class VolumeActivity : Activity(), VolumeView.Listener {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "volume-io").apply { isDaemon = true } }
    private lateinit var store: Store
    private lateinit var client: HaClient
    private lateinit var fallback: List<Target>
    private var picked: Target? = null
    private lateinit var model: VolumeModel
    private lateinit var view: VolumeView
    /** Sends (entity, percent); latest wins. */
    private lateinit var sender: Sender<Pair<String, Int>>
    private val closeRunnable = Runnable { finish() }
    private val rereadRunnable = Runnable { startRead() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        store = Store(this)
        fallback = Target.parseList(BuildConfig.TARGETS)
        val urls = BuildConfig.HA_URLS.split(',').map { it.trim() }
        val now = System.currentTimeMillis()
        client = HaClient(urls, BuildConfig.HA_TOKEN,
            initialPreferred = HaClient.initialIndex(urls, store.preferredUrl(), store.preferredAtMs(), now),
            perf = PerfLog.get(this))
        picked = freshPick(store.picked(), store.pickedAtMs(), now)
        val first = picked ?: fallback.first()
        model = VolumeModel(first, store.lastLevel(first.entity))
        sender = Sender(
            send = { (entity, v) -> client.setVolume(entity, v) },
            onSuccess = { (entity, v) -> Log.i(TAG, "send $entity=$v ok"); main.post { sendConfirmed(entity, percent = v) } },
            onFailure = { (entity, v), e ->
                Log.i(TAG, "send $entity=$v failed: ${e.javaClass.simpleName} ${e.message}"); main.post { sendFailed() }
            },
        )
        view = VolumeView(this).also { it.listener = this }
        setContentView(view)
        view.requestFocus()
        render()
        startListRead()
        onInput()
    }

    override fun onPause() {
        super.onPause()
        main.removeCallbacks(closeRunnable)
        main.removeCallbacks(rereadRunnable)
        model.level?.takeIf { model.phase == Phase.LIVE }?.let { store.saveLevel(model.target.entity, it) }
        store.savePreferredUrl(client.preferredUrl)
        VolumeComplicationService.requestUpdate(this)
        // noHistory: leaving the screen ends it.
        if (!isFinishing) finish()
    }

    private fun render() = view.show(model.screen())

    /** Reads the target list (and every level in it) in one call. */
    private fun startListRead() {
        main.removeCallbacks(rereadRunnable)
        model.beginRead()
        render()
        io.execute {
            val t0 = SystemClock.elapsedRealtime()
            val result = try { Result.success(client.getTargets(fallback)) } catch (e: IOException) { Result.failure(e) }
            val ms = SystemClock.elapsedRealtime() - t0
            Log.i(TAG, "list ${result.getOrNull()?.targets?.joinToString { "${it.target.name}=${it.level?.percent}" }} " +
                "default=${result.getOrNull()?.default} url=${client.preferred} ms=$ms err=${result.exceptionOrNull()?.javaClass?.simpleName}")
            main.post { listLanded(result) }
        }
    }

    private fun listLanded(result: Result<TargetList>) {
        if (isDestroyed) return
        val list = result.getOrNull()
        val toSend = if (list != null) {
            store.saveLevels(list)
            model.onList(list, picked?.entity)
        } else {
            model.onListFailed()
            null
        }
        render()
        if (toSend != null) sender.submit(model.target.entity to toSend)
    }

    /** Re-reads the level of the target on screen. */
    private fun startRead() {
        if (!model.listLoaded) return startListRead()
        main.removeCallbacks(rereadRunnable)
        model.beginRead()
        render()
        val target = model.target
        io.execute {
            val t0 = SystemClock.elapsedRealtime()
            val result = try { Result.success(client.getLevel(target.entity)) } catch (e: IOException) { Result.failure(e) }
            val ms = SystemClock.elapsedRealtime() - t0
            Log.i(TAG, "read ${target.name} level=${result.getOrNull()} url=${client.preferred} ms=$ms err=${result.exceptionOrNull()?.javaClass?.simpleName}")
            main.post { readLanded(target, result) }
        }
    }

    private fun readLanded(target: Target, result: Result<Level?>) {
        if (isDestroyed) return
        val toSend = if (result.isSuccess) {
            model.onRead(target.entity, result.getOrNull(), SystemClock.elapsedRealtime())
        } else { model.onReadFailed(target.entity); null }
        if (model.recheck) {
            // HA has not caught up with the send yet (VOL-ybgvlv): the sent level stays; ask once more.
            Log.i(TAG, "read ${target.name} lags the send; holding ${model.level}, recheck")
            main.removeCallbacks(rereadRunnable)
            main.postDelayed(rereadRunnable, Tunables.RECHECK_DELAY_MS)
        }
        if (model.phase == Phase.LIVE && model.target.entity == target.entity) model.level?.let { store.saveLevel(target.entity, it) }
        render()
        if (toSend != null) sender.submit(target.entity to toSend)
    }

    /** A volume ([percent]) or mute ([muted]) change on [entity] was confirmed. */
    private fun sendConfirmed(entity: String, percent: Int? = null, muted: Boolean? = null) {
        if (isDestroyed) return
        model.onSent(entity, SystemClock.elapsedRealtime(), percent, muted)
        if (model.target.entity == entity) {
            model.level?.let { store.saveLevel(entity, it) }
            store.saveControlled(model.target)
        }
        VolumeComplicationService.requestUpdate(this)
        main.removeCallbacks(rereadRunnable)
        main.postDelayed(rereadRunnable, Tunables.REREAD_DELAY_MS)
    }

    private fun sendFailed() {
        if (isDestroyed) return
        // Read back what the device really has; that shows an error if HA is unreachable.
        startRead()
    }

    private fun nudge(delta: Int) {
        val toSend = model.nudge(delta, SystemClock.elapsedRealtime())
        render()
        if (toSend != null) sender.submit(model.target.entity to toSend)
    }

    override fun onCrown(points: Int) {
        repeat(minOf(abs(points), 5)) { tick() }
        nudge(points)
    }

    override fun onMinus() = nudge(-Tunables.TAP_STEP)
    override fun onPlus() = nudge(Tunables.TAP_STEP)

    override fun onMute() {
        val muted = model.toggleMute() ?: return
        render()
        val entity = model.target.entity
        io.execute {
            try {
                client.setMute(entity, muted)
                Log.i(TAG, "mute $entity=$muted ok")
                main.post { sendConfirmed(entity, muted = muted) }
            } catch (e: IOException) {
                Log.i(TAG, "mute $entity=$muted failed: ${e.javaClass.simpleName} ${e.message}")
                main.post { sendFailed() }
            }
        }
    }

    override fun onPick(delta: Int) {
        if (!model.select(delta)) return
        // Values not yet sent were for the old target; the one in flight still lands there.
        sender.dropParked()
        main.removeCallbacks(rereadRunnable)
        picked = model.target
        store.savePicked(model.target)
        Log.i(TAG, "pick ${model.target.name} level=${model.level}")
        view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        render()
    }

    override fun onRetry() = startRead()

    override fun onInput() {
        main.removeCallbacks(closeRunnable)
        main.postDelayed(closeRunnable, Tunables.IDLE_CLOSE_MS)
    }

    private fun tick() {
        val c = if (Build.VERSION.SDK_INT >= 34) ROTARY_SCROLL_TICK else HapticFeedbackConstants.CLOCK_TICK
        view.performHapticFeedback(c)
    }

    companion object {
        private const val TAG = "WristVolume"
        /** HapticFeedbackConstants.ROTARY_SCROLL_TICK (compileSdk constant not resolved here). */
        private const val ROTARY_SCROLL_TICK = 18
    }
}
