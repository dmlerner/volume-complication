package com.wristvolume

/** Every tunable of the volume screen in one place. Values marked GUESS need a check on the watch. */
object Tunables {
    /** GUESS: crown travel (scaled scroll pixels) per volume point; aim is 15 to 20 points per full turn. */
    const val CROWN_PX_PER_POINT = 40f
    /** Points per tap on the left (-) or right (+) half. */
    const val TAP_STEP = 2
    /** The screen closes this long after the last input. */
    const val IDLE_CLOSE_MS = 10_000L
    /** Re-read the real level this long after the last confirmed send. */
    const val REREAD_DELAY_MS = 1_500L
    /**
     * HA's WiiM state can lag a confirmed send by more than [REREAD_DELAY_MS] (VOL-ybgvlv). A read
     * this soon after a confirmed send that disagrees with it keeps the sent value on screen ...
     */
    const val SENT_HOLD_MS = 5_000L
    /** ... and reads once more this long later; that answer is taken as it is. */
    const val RECHECK_DELAY_MS = 3_000L
    /** The level can rise at most this many points in any second (crown travel beyond it is dropped). */
    const val MAX_UP_PER_SECOND = 15
    /** The screen opens on the target picked with the picker if that was less than this long ago. */
    const val PICK_MEMORY_MS = 5 * 60_000L
    /** The complication shows the target the screen last changed if that was less than this long ago, else the soundbar. */
    const val CONTROLLED_MEMORY_MS = 30 * 60_000L
    /**
     * The watch face asks the complication for fresh data this often (UPDATE_PERIOD_SECONDS in
     * AndroidManifest.xml; keep the two equal). Back off to 1800 if a day of batterystats on the
     * watch shows more than about 1 % of battery (docs/plan.md 10.2).
     */
    const val COMPLICATION_PERIOD_S = 600
    /** Total time one periodic read may take (LAN, then Nabu Casa if time is left) before the face gets the stored level. */
    const val FRESH_BUDGET_MS = 4_000L
    /** No periodic read if the stored level is younger than this (the screen just wrote it). */
    const val FRESH_SKIP_MS = 60_000L
    /** A tap on "Vol +", "Vol −" or "Mute" must read and send within this long of the tap, or it does nothing (VOL-zq40cu). */
    const val TAP_BUDGET_MS = 5_000L
    /** The tile reads the level from HA within this long when drawn (no click); else it shows the stored one, marked offline. */
    const val TILE_READ_BUDGET_MS = 3_000L
    /**
     * The tile's freshness: after this long the system asks for a new tile (re-read from HA) the next time it needs one.
     * Wear OS 6 delivers tile-enter events late and in batches, so "never expires + refresh on enter" left the tile on
     * a level and mute hours old (todo mt95, 2026-11-22).
     */
    const val TILE_FRESH_MS = 60_000L
    /**
     * A tile tap on "−" / "+" / Mute builds on the stored level if it is younger than this (the tile on screen re-read
     * it within [TILE_FRESH_MS]), so it draws and sends at once without reading HA first (todo rdtx). Older: the tap
     * still draws at once, but the worker reads HA before sending.
     */
    const val TILE_TRUST_MS = 90_000L
    /** GUESS: after a play/pause tap the tile keeps the flipped icon this long, whatever HA reads (todo daye). */
    const val MEDIA_HOLD_MS = 15_000L
    /** GUESS (todo e333): how long the tile trusts the 77"'s picture state from its last picture tap; then a plain TV icon. */
    const val PICTURE_HOLD_MS = 5 * 60_000L
    /** GUESS: top band of the screen, as a fraction of its height, where a tap on the name picks the next target. */
    const val NAME_BAND = 0.32f
    /** GUESS: a horizontal swipe at least this fraction of the width picks the next / previous target. */
    const val SWIPE_MIN = 0.2f
    /** Fraction of the view's half-width, around the centre, that counts as "the number" (mute). */
    const val MUTE_ZONE = 0.35f
    /** GUESS: ring thickness and text sizes, as fractions of the view width. */
    const val RING_WIDTH = 0.07f
    const val NUMBER_SIZE = 0.26f
    const val NAME_SIZE = 0.07f
    const val SIGN_SIZE = 0.16f
    /** Alpha (0..255) of the last-known level shown before the live read lands. */
    const val DIM_ALPHA = 110
}
