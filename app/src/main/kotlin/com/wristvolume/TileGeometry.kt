package com.wristvolume

import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Where the tile's rows sit (todo 6zy0: "prev/pause/next are too small, rethink space use"). All sizes are dp on a
 * [REF_DP] round screen (the Pixel Watch: 480 px at density 2) and are multiplied by [scale] for other screens (the
 * VolumeW6 emulator is 213 dp). Rows, top to bottom:
 *
 *  - "−" number "+" (the level), then the hint line ("muted" / "offline"), inside the ring;
 *  - the media row, previous / play-pause / next, big, through the middle of the screen (the most-used buttons);
 *  - picture / mute / music, small round icon buttons, in the ring's bottom gap.
 *
 * Positions are row tops measured from the top of the screen; [buttons] gives every round button's circle so the
 * JVM test can check none touches the ring, the screen's edge or a neighbour.
 */
object TileGeometry {
    const val REF_DP = 240f
    /** Ring: 20 segments over 270 degrees, gap at the bottom ([RING_END_DEG] each side of straight down). */
    const val ARC = 20f
    const val RING_END_DEG = 45f

    const val STEP = 38f
    const val NUMBER_W = 76f
    const val NUMBER_H = 48f
    const val NUMBER_SP = 40f
    const val HINT_H = 14f
    const val HINT_SP = 11f

    const val MEDIA = 54f
    const val PLAY = 62f
    const val MEDIA_GAP = 8f

    const val SIDE = 38f
    const val MUTE = 42f
    const val SIDE_GAP = 8f

    const val NUMBER_TOP = 44f
    const val HINT_TOP = NUMBER_TOP + NUMBER_H
    /** The play button's centre sits 18 dp below the screen's centre. */
    const val MEDIA_TOP = REF_DP / 2 + 18f - PLAY / 2
    /** The bottom row's centre sits 84 dp below the screen's centre, in the ring's gap. */
    const val BOTTOM_TOP = REF_DP / 2 + 84f - MUTE / 2

    /** Screen width in dp -> multiplier for every size here; an unreported or odd width draws at the reference size. */
    fun scale(screenWidthDp: Int): Float = if (screenWidthDp in 150..400) screenWidthDp / REF_DP else 1f

    /** A round button: centre ([x], [y]) in dp from the screen's centre (y down), radius [r]. */
    data class Circle(val name: String, val x: Float, val y: Float, val r: Float) {
        val dist get() = hypot(x, y)
        /** Degrees from straight down to the far side of the circle (for the ring's bottom gap). */
        val outerDegFromDown get() = Math.toDegrees(atan2(kotlin.math.abs(x).toDouble(), y.toDouble()) + kotlin.math.asin((r / dist).toDouble())).toFloat()
    }

    /** Circles of a row of buttons of [sizes] with [gap] between, centred horizontally, centre at [cy]. */
    private fun row(names: List<String>, sizes: List<Float>, gap: Float, cy: Float): List<Circle> {
        val width = sizes.sum() + gap * (sizes.size - 1)
        var x = -width / 2
        return names.zip(sizes).map { (n, s) -> Circle(n, x + s / 2, cy, s / 2).also { x += s + gap } }
    }

    private val c = REF_DP / 2
    val numberRow = row(listOf("down", "up"), listOf(STEP, STEP), NUMBER_W, NUMBER_TOP + NUMBER_H / 2 - c)
    val mediaRow = row(listOf("previous", "play", "next"), listOf(MEDIA, PLAY, MEDIA), MEDIA_GAP, MEDIA_TOP + PLAY / 2 - c)
    val bottomRow = row(listOf("picture", "mute", "music"), listOf(SIDE, MUTE, SIDE), SIDE_GAP, BOTTOM_TOP + MUTE / 2 - c)
    fun buttons(): List<Circle> = numberRow + mediaRow + bottomRow
}
