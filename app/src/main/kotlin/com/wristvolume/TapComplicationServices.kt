package com.wristvolume

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationText
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceService
import androidx.wear.watchface.complications.datasource.ComplicationRequest

/**
 * "Vol +", "Vol −", "Mute" (VOL-zq40cu): a tap broadcasts to [VolumeTapReceiver], nothing opens.
 * Offered in the complication list only; placing one is Alex's call (Dense's slots are full).
 * No network here: the title (the target's short label) and mute / unmute come from [Store].
 */
abstract class TapComplicationService(private val kind: TapKind, private val iconRes: Int) : ComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        build(type, Target.parseList(BuildConfig.TARGETS).first(), Level(49, false))

    override fun onComplicationRequest(request: ComplicationRequest, listener: ComplicationRequestListener) {
        val store = Store(this)
        val soundbar = Target.parseList(BuildConfig.TARGETS).first()
        val t = complicationTarget(store.controlled(), store.controlledAtMs(), System.currentTimeMillis(), soundbar)
        listener.onComplicationData(build(request.complicationType, t, store.lastLevel(t.entity)) ?: NoDataComplicationData())
    }

    private fun build(type: ComplicationType, target: Target, level: Level?): ComplicationData? {
        val c = tapContent(kind, target, level)
        val desc = plain(c.description)
        val icon = MonochromaticImage.Builder(Icon.createWithResource(this, iconRes)).build()
        val tap = tapAction(this, kind)
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(plain(c.text), desc)
                .apply { c.title?.let { setTitle(plain(it)) } }
                .setMonochromaticImage(icon).setTapAction(tap).build()
            ComplicationType.MONOCHROMATIC_IMAGE -> MonochromaticImageComplicationData.Builder(icon, desc)
                .setTapAction(tap).build()
            else -> null
        }
    }

    private fun plain(s: String): ComplicationText = PlainComplicationText.Builder(s).build()

    companion object {
        /** An explicit broadcast to the private receiver; one PendingIntent per kind (the actions differ). */
        fun tapAction(context: Context, kind: TapKind): PendingIntent = PendingIntent.getBroadcast(
            context, kind.ordinal,
            Intent(context, VolumeTapReceiver::class.java).setAction(kind.action).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class VolUpComplicationService : TapComplicationService(TapKind.UP, R.drawable.ic_vol_up)
class VolDownComplicationService : TapComplicationService(TapKind.DOWN, R.drawable.ic_vol_down)
class MuteComplicationService : TapComplicationService(TapKind.MUTE, R.drawable.ic_mute)
