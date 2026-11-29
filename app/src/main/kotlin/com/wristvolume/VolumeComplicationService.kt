package com.wristvolume

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "Wrist volume": shows the level of the target last controlled (else the soundbar); a tap opens
 * [VolumeActivity]. Every [Tunables.COMPLICATION_PERIOD_S] the face asks again and the level is read
 * from HA (VOL-1emzus), so a change from the TV remote or an automation shows up within 10 min.
 */
class VolumeComplicationService : SuspendingComplicationDataSourceService() {

    private val soundbar: Target get() = Target.parseList(BuildConfig.TARGETS).first()

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        build(type, soundbar, Level(49, false))

    /** The target the screen last changed (within 30 min), else the soundbar, with a fresh level if one can be read. */
    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData {
        val store = Store(this)
        val now = System.currentTimeMillis()
        val t = complicationTarget(store.controlled(), store.controlledAtMs(), now, soundbar)
        // The tap-only complications have no update period: when the shown target changes (e.g. the
        // 30 min memory ran out), redraw them so their title and target match this one.
        if (t.entity != shownEntity) {
            shownEntity = t.entity
            requestUpdate(this, TAP_SERVICES)
        }
        val level = readFresh(store, t.entity, now) ?: store.lastLevel(t.entity)
        return build(request.complicationType, t, level) ?: NoDataComplicationData()
    }

    /**
     * One `GET /api/states/<entity>` within [Tunables.FRESH_BUDGET_MS], saved to [store] on success.
     * Null (= show the stored level) if the stored level is under a minute old, a read is already
     * running, HA can't be reached, the entity reports no volume, or time runs out. A read that lands
     * after the face got its answer is still saved and asks the face to update once more.
     */
    private suspend fun readFresh(store: Store, entity: String, now: Long): Level? {
        if (!fresh.due(store.levelAtMs(entity), now)) return null.also { Log.i(TAG, "fresh read of $entity skipped: saved under a minute ago") }
        if (!fresh.tryStart()) return null.also { Log.i(TAG, "fresh read of $entity skipped: one is running") }
        val app = applicationContext
        val gaveUp = AtomicBoolean(false)
        val read = io.async {
            try {
                val urls = BuildConfig.HA_URLS.split(',').map { it.trim() }
                val client = HaClient(urls, BuildConfig.HA_TOKEN,
                    initialPreferred = HaClient.initialIndex(urls, store.preferredUrl(), store.preferredAtMs(), now),
            perf = PerfLog.get(app))
                val start = System.currentTimeMillis()
                client.getLevel(entity, Budget.startingNow(Tunables.FRESH_BUDGET_MS))?.also {
                    Log.i(TAG, "fresh read of $entity: $it in ${System.currentTimeMillis() - start} ms via ${client.preferredUrl.substringBefore(".ui.")}")
                    store.saveLevel(entity, it)
                    store.savePreferredUrl(client.preferredUrl)
                    if (gaveUp.get()) requestUpdate(app)
                }
            } catch (e: Exception) {
                Log.i(TAG, "fresh read of $entity failed: $e")
                null
            } finally {
                fresh.finish()
            }
        }
        val level = withTimeoutOrNull(Tunables.FRESH_BUDGET_MS + 500) { Result.success(read.await()) }
        if (level == null) gaveUp.set(true)
        return level?.getOrNull()
    }

    private fun build(type: ComplicationType, target: Target, level: Level?): ComplicationData? {
        val c = complicationContent(target, level)
        val tap = tapAction(this)
        val desc = plain(c.description)
        val icon = MonochromaticImage.Builder(Icon.createWithResource(this, R.drawable.ic_speaker)).build()
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(plain(c.text), desc)
                .apply { c.title?.let { setTitle(plain(it)) } }
                .setMonochromaticImage(icon).setTapAction(tap).build()
            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder((c.ranged ?: 0).toFloat(), 0f, 100f, desc)
                .setText(plain(c.text))
                .apply { c.title?.let { setTitle(plain(it)) } }
                .setMonochromaticImage(icon).setTapAction(tap).build()
            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(icon, desc)
                .setTapAction(tap).build()
            else -> null
        }
    }

    private fun plain(s: String): ComplicationText = PlainComplicationText.Builder(s).build()

    companion object {
        private const val TAG = "WristVolume"

        /** Background reads outlive a request that timed out; [fresh] keeps them to one at a time. */
        private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val fresh = FreshRead()

        fun tapAction(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, VolumeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        private val TAP_SERVICES = listOf(VolUpComplicationService::class.java,
            VolDownComplicationService::class.java, MuteComplicationService::class.java)

        @Volatile private var shownEntity: String? = null

        /** Asks the watch face to redraw our complications ("Wrist volume" and the tap-only ones) from the stored level. */
        fun requestUpdate(context: Context, services: List<Class<*>> = listOf(VolumeComplicationService::class.java) + TAP_SERVICES) {
            for (c in services) ComplicationDataSourceUpdateRequester.create(context, ComponentName(context, c)).requestUpdateAll()
        }
    }
}
