package com.wristvolume

/** The three tap-only complications (VOL-zq40cu): each tap acts at once, nothing opens. */
enum class TapKind(val action: String) {
    UP("com.wristvolume.TAP_UP"),
    DOWN("com.wristvolume.TAP_DOWN"),
    MUTE("com.wristvolume.TAP_MUTE");

    companion object {
        fun fromAction(action: String?): TapKind? = entries.firstOrNull { it.action == action }
    }
}

/** What one tap sends: a new volume, or a new mute state. */
sealed class TapSend {
    data class Volume(val percent: Int) : TapSend()
    data class Mute(val muted: Boolean) : TapSend()
}

/**
 * The level a tap starts from: a level saved under [Tunables.SENT_HOLD_MS] ago (this receiver or the
 * screen just set or read it) is used as is, because HA's WiiM state can lag a confirmed send
 * (VOL-ybgvlv) and a quick second tap would otherwise repeat the first one's value. Else null: read live.
 */
fun tapBase(saved: Level?, savedAtMs: Long, nowMs: Long): Level? =
    saved?.takeIf { nowMs - savedAtMs in 0 until Tunables.SENT_HOLD_MS }

/**
 * What a [kind] tap on a target at [base] sends, or null if it would change nothing (already at 0 or
 * 100, or [limiter] has no room left this second). Up / down move [Tunables.TAP_STEP] points and leave
 * mute alone (as the screen does); mute flips it.
 */
fun tapSend(kind: TapKind, base: Level, limiter: UpLimiter, nowMs: Long): TapSend? = when (kind) {
    TapKind.MUTE -> TapSend.Mute(!base.muted)
    TapKind.UP, TapKind.DOWN -> {
        val want = if (kind == TapKind.UP) Tunables.TAP_STEP else -Tunables.TAP_STEP
        val next = step(base.percent, limiter.allow(want, nowMs))
        if (next == base.percent) null else TapSend.Volume(next)
    }
}

/** The level after [send] was confirmed on a target that was at [base]. */
fun applied(base: Level, send: TapSend): Level = when (send) {
    is TapSend.Volume -> base.copy(percent = send.percent)
    is TapSend.Mute -> base.copy(muted = send.muted)
}

/** What a tap-only complication shows: SHORT_TEXT text, title (the target's short label) and description. */
fun tapContent(kind: TapKind, target: Target, level: Level?): ComplicationContent {
    val name = target.name.replaceFirstChar { it.uppercaseChar() }
    val title = target.short.take(Target.SHORT_MAX)
    return when (kind) {
        TapKind.UP -> ComplicationContent("+", title, null, "$name volume up ${Tunables.TAP_STEP}")
        TapKind.DOWN -> ComplicationContent("−", title, null, "$name volume down ${Tunables.TAP_STEP}")
        // No title while muted: Dense's top slot cuts "unmute vol" to "unmut..." (emulator, VOL-zq40cu).
        TapKind.MUTE -> if (level?.muted == true) ComplicationContent("unmute", null, null, "Unmute $name")
            else ComplicationContent("mute", title, null, "Mute $name")
    }
}
