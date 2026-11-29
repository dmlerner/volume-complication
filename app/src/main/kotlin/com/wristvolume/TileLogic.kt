package com.wristvolume

/**
 * Pure logic of the "Wrist volume" tile (docs/tile.md): which levels the arc offers, the clickable
 * ids, which segments are lit, the texts. No Android here, so it is unit-tested on the JVM.
 */
object TileLogic {
    /** The soundbar, always: the tile never follows the picker or the last-controlled target. */
    const val ENTITY = "media_player.soundbar"

    const val ID_MUTE = "mute"
    const val ID_PREFIX = "set:"

    const val ID_DOWN = "step:-"
    const val ID_UP = "step:+"

    /** Media buttons (todo daye): HA's `script.wrist_media` sends them to whatever plays through the soundbar. */
    const val ID_MEDIA_PREFIX = "media:"

    /** A media button; [id] is the `action` field of `script.wrist_media`. */
    enum class Media(val id: String) { PLAY_PAUSE("play_pause"), NEXT("next"), PREVIOUS("previous") }

    fun mediaId(m: Media) = "$ID_MEDIA_PREFIX${m.id}"

    /**
     * Beside Mute (todo e333): the 77"'s picture on/off (HA's `script.wrist_picture`) and "shuffle YouTube Music,
     * screen off, on the soundbar" (HA's `script.wrist_music`: My Supermix on the soundbar group, the 77 off).
     */
    const val ID_PICTURE = "picture"
    const val ID_MUSIC = "music"

    /** The 77"'s picture as `script.wrist_picture` last reported it; UNKNOWN = no report in [Tunables.PICTURE_HOLD_MS]. */
    enum class Picture(val id: String) { ON("on"), OFF("off"), TV_OFF("tv_off"), UNKNOWN("unknown") }

    fun parsePicture(s: String?): Picture = Picture.values().firstOrNull { it.id == s } ?: Picture.UNKNOWN

    /** The picture state to draw: a report under [Tunables.PICTURE_HOLD_MS] old, else UNKNOWN (a remote key can wake it). */
    fun pictureShown(stored: Picture, storedAtMs: Long, nowMs: Long): Picture =
        if (nowMs - storedAtMs in 0 until Tunables.PICTURE_HOLD_MS) stored else Picture.UNKNOWN

    /** Drawn at once on a picture tap, before HA answers: off becomes on; anything else is taken as on, so off. */
    fun pictureAfterTap(shown: Picture): Picture = if (shown == Picture.OFF) Picture.ON else Picture.OFF

    fun pictureLabel(p: Picture) = when (p) {
        Picture.ON -> "77 picture on: tap for screen off"
        Picture.OFF -> "77 screen off: tap for picture on"
        Picture.TV_OFF -> "77 is off"
        Picture.UNKNOWN -> "77 picture on or off"
    }

    /** Points one tap on "−" / "+" moves (fine steps between the ring's levels). */
    const val STEP = 1

    /**
     * The levels the arc segments set, low to high: 5, 10, ... 100 (20 segments, step 5): the full range
     * (todo kr0t, 2026-11-22: the first ring, 26..66, did not reach the top or bottom). 0 = the "−" button or mute.
     */
    val LEVELS: List<Int> = (1..20).map { 5 * it }

    fun setId(level: Int) = "$ID_PREFIX$level"

    /** What a clicked id asks for. */
    sealed class Click {
        data class Set(val percent: Int) : Click()
        object Mute : Click()
        /** Move [delta] points from the current level (clamped to 0..100). */
        data class Step(val delta: Int) : Click()
        /** Play/pause, next or previous: no level change, sent as is. */
        data class MediaKey(val media: Media) : Click()
        /** The 77"'s screen on/off (todo e333). */
        object PictureToggle : Click()
        /** Shuffle YouTube Music on the soundbar with the TV off (todo e333). */
        object Music : Click()
    }

    /** The click behind a [lastClickableId] (empty or unknown = no click, just a redraw). Only offered levels count. */
    fun parseClick(id: String?): Click? = when {
        id == null -> null
        id == ID_MUTE -> Click.Mute
        id == ID_DOWN -> Click.Step(-STEP)
        id == ID_UP -> Click.Step(STEP)
        id == ID_PICTURE -> Click.PictureToggle
        id == ID_MUSIC -> Click.Music
        id.startsWith(ID_MEDIA_PREFIX) -> Media.values().firstOrNull { mediaId(it) == id }?.let { Click.MediaKey(it) }
        id.startsWith(ID_PREFIX) -> id.removePrefix(ID_PREFIX).toIntOrNull()?.takeIf { it in LEVELS }?.let { Click.Set(it) }
        else -> null
    }

    /** How many segments (from the low end) are lit at [percent]: those whose level is at or below it. */
    fun litCount(percent: Int): Int = LEVELS.count { it <= percent }

    fun isLit(index: Int, percent: Int): Boolean = index < litCount(percent)

    fun muteLabel(muted: Boolean) = if (muted) "Unmute" else "Mute"

    /** The big text in the middle; "--" while nothing is known. */
    fun numberText(level: Level?) = level?.percent?.toString() ?: "--"

    /** The small line under the number: offline wins, then muted. */
    fun hint(level: Level?, offline: Boolean): String? = when {
        offline -> "offline"
        level?.muted == true -> "muted"
        else -> null
    }

    /**
     * What the tile shows after [click] on a soundbar that was at [base]. Any volume change unmutes: the WiiM
     * unmutes itself on a volume set (checked on the device, todo bns2, 2026-11-26), and keeping "muted" after
     * "+" made the tile show muted while it played. A step that changes nothing sends nothing, so mute stays.
     */
    fun after(click: Click, base: Level): Level = when (click) {
        is Click.Set -> Level(click.percent, muted = false)
        Click.Mute -> base.copy(muted = !base.muted)
        is Click.Step -> (base.percent + click.delta).coerceIn(0, 100).let { if (it == base.percent) base else Level(it, muted = false) }
        is Click.MediaKey, Click.PictureToggle, Click.Music -> base
    }

    /**
     * Whether a redraw's HA read may be drawn and stored: only if no tap came in while it was being read
     * ([tapsAtStart] vs [tapsNow]). Else the read predates the tap and would undo its drawn state (todo bns2:
     * a mute tap right after the tile came up was overdrawn by the enter redraw's "unmuted" read).
     */
    fun readStillValid(tapsAtStart: Long, tapsNow: Long) = tapsAtStart == tapsNow

    /** What the play/pause button shows: pause while something plays, else play. */
    fun playPauseLabel(playing: Boolean) = if (playing) "Pause" else "Play"

    /** Whether to show "playing" after a [media] tap on a soundbar that was [playing]: only play/pause flips it. */
    fun playingAfter(media: Media, playing: Boolean) = if (media == Media.PLAY_PAUSE) !playing else playing

    /**
     * The playing flag to draw: one stored by a play/pause tap under [Tunables.MEDIA_HOLD_MS] ago wins over a
     * read (HA's soundbar state lags the TV or WiiM by seconds); else the read; else the stored one.
     */
    fun playingShown(read: Boolean?, stored: Boolean, storedAtMs: Long, nowMs: Long): Boolean =
        if (nowMs - storedAtMs in 0 until Tunables.MEDIA_HOLD_MS) stored else read ?: stored

    /**
     * What a click does (todo rdtx, docs/latency.md): [shown] is drawn at once, before HA is called, so a tap
     * never looks ignored; [send] is what the worker then sends (an absolute value, so a newer send can
     * replace an older one still queued); [needsRead] = the stored level was too old to build a "−" / "+" /
     * mute on, so the worker reads HA first and sends from the live level (then redraws if it differed).
     */
    data class Plan(val shown: Level?, val send: TapSend?, val needsRead: Boolean)

    /**
     * The [Plan] for [click] on a soundbar last stored as [saved] at [savedAtMs]. A stored level younger than
     * [Tunables.TILE_TRUST_MS] (a visible tile re-reads every [Tunables.TILE_FRESH_MS]) is trusted as the base.
     * A jump to a level needs no base. Nothing stored at all: nothing to draw yet, read first.
     */
    fun plan(click: Click, saved: Level?, savedAtMs: Long, nowMs: Long): Plan {
        if (click is Click.Set) {
            return Plan(Level(click.percent, muted = false), TapSend.Volume(click.percent), needsRead = false)
        }
        if (saved == null) return Plan(null, null, needsRead = true)
        val shown = after(click, saved)
        val trusted = nowMs - savedAtMs in 0 until Tunables.TILE_TRUST_MS
        if (!trusted) return Plan(shown, null, needsRead = true)
        return Plan(shown, sendFor(click, saved), needsRead = false)
    }

    /** What to send for [click] on a soundbar at [base]; null if it changes nothing ("−" at 0, "+" at 100). */
    fun sendFor(click: Click, base: Level): TapSend? {
        val to = after(click, base)
        return when (click) {
            is Click.Set -> TapSend.Volume(click.percent)
            Click.Mute -> TapSend.Mute(to.muted)
            is Click.MediaKey, Click.PictureToggle, Click.Music -> null // sent by the tile's own paths, not as a level change
            is Click.Step -> if (to.percent == base.percent) null else TapSend.Volume(to.percent)
        }
    }

    /** Segment layout: [segmentDeg] and [gapDeg] for the arc running [sweepDeg] across [LEVELS]. */
    fun segmentDeg(sweepDeg: Float, gapDeg: Float): Float = (sweepDeg - gapDeg * (LEVELS.size - 1)) / LEVELS.size
}
