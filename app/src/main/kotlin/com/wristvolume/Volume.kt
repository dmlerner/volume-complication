package com.wristvolume

import org.json.JSONException
import org.json.JSONObject
import kotlin.math.roundToInt

const val MAX_LEVEL = 100

/**
 * A device the volume can be set on: a label, its Home Assistant media_player entity and a short
 * label for the complication's title (5 characters at most; `vol` for the soundbar).
 */
data class Target(val name: String, val entity: String, val short: String = name.take(SHORT_MAX)) {
    companion object {
        const val SHORT_MAX = 5

        /**
         * Parses "name=entity,name2/short=entity2" (BuildConfig.TARGETS, the fallback list). The short
         * label is optional; without it the first 5 characters of the name. Blank entries are ignored.
         */
        fun parseList(spec: String): List<Target> = spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map {
            val (label, entity) = it.split('=', limit = 2).also { p -> require(p.size == 2) { "bad target '$it'" } }
            val name = label.substringBefore('/').trim()
            val short = if ('/' in label) label.substringAfter('/').trim() else name
            Target(name, entity.trim(), short.take(SHORT_MAX))
        }
    }
}

/** One entry of the target list: the device and the level HA reported with the list (null = offline). */
data class Listed(val target: Target, val level: Level?, val playing: Boolean = false)

/** The picker's targets in order, and the entity HA's rule picked as the default. */
data class TargetList(val default: String, val targets: List<Listed>) {
    init {
        require(targets.isNotEmpty()) { "empty target list" }
    }

    /** Index of [default], or 0 if it is not in the list. */
    val defaultIndex: Int get() = targets.indexOfFirst { it.target.entity == default }.coerceAtLeast(0)

    fun indexOf(entity: String?): Int = targets.indexOfFirst { it.target.entity == entity }
}

/**
 * Reads the `wrist_volume()` macro's JSON (`{"default", "targets":[{"entity","name","short",
 * "level","muted","playing",...}]}`, docs/plan.md 10.2). Null if it is unreadable or lists nothing.
 * An entry without an entity is skipped; a missing name falls back to the entity.
 */
fun parseTargets(json: String): TargetList? {
    try {
        val o = JSONObject(json)
        val arr = o.optJSONArray("targets") ?: return null
        val list = (0 until arr.length()).mapNotNull { i ->
            val t = arr.optJSONObject(i) ?: return@mapNotNull null
            val entity = t.optString("entity").takeIf { it.startsWith("media_player.") } ?: return@mapNotNull null
            val name = t.optString("name").ifBlank { entity.substringAfter('.') }
            val short = t.optString("short").ifBlank { name }.take(Target.SHORT_MAX)
            val level = if (t.isNull("level") || !t.has("level")) null else {
                val v = t.optDouble("level")
                if (v.isNaN()) null else Level(v.roundToInt().coerceIn(0, MAX_LEVEL), t.optBoolean("muted", false))
            }
            Listed(Target(name, entity, short), level, t.optBoolean("playing", false))
        }
        if (list.isEmpty()) return null
        val default = o.optString("default").ifBlank { list.first().target.entity }
        return TargetList(default, list)
    } catch (e: JSONException) {
        return null
    }
}

/** Volume 0..100 and whether it is muted. */
data class Level(val percent: Int, val muted: Boolean)

/**
 * Reads a `/api/states/<media_player>` reply. Null means offline: `unavailable` / `unknown` state,
 * no `volume_level` (Cast entities report null while off), or an unreadable reply.
 */
fun parseLevel(stateJson: String): Level? {
    try {
        val o = JSONObject(stateJson)
        if (o.optString("state") in listOf("unavailable", "unknown")) return null
        val attrs = o.optJSONObject("attributes") ?: return null
        if (!attrs.has("volume_level") || attrs.isNull("volume_level")) return null
        val v = attrs.getDouble("volume_level")
        if (v.isNaN()) return null
        return Level((v * 100).roundToInt().coerceIn(0, MAX_LEVEL), attrs.optBoolean("is_volume_muted", false))
    } catch (e: JSONException) {
        return null
    }
}

/** A media player's level (null = offline / no volume) and whether it is `playing` (null = unreadable reply). */
data class Player(val level: Level?, val playing: Boolean?)

/** Whether a `/api/states/<media_player>` reply says `playing`; null if the reply is unreadable. */
fun parsePlaying(stateJson: String): Boolean? = try {
    JSONObject(stateJson).optString("state").takeIf { it.isNotEmpty() }?.let { it == "playing" }
} catch (e: JSONException) {
    null
}

/** `service_response.picture` of a `script.wrist_picture?return_response` answer (todo e333). */
fun parsePictureResponse(json: String): TileLogic.Picture = try {
    TileLogic.parsePicture(JSONObject(json).optJSONObject("service_response")?.optString("picture"))
} catch (e: JSONException) {
    TileLogic.Picture.UNKNOWN
}

/** [percent] + [delta], clamped to 0..[max]. */
fun step(percent: Int, delta: Int, max: Int = MAX_LEVEL): Int = (percent + delta).coerceIn(0, max)

/** Turns pixel scroll from the crown into whole volume points, keeping the fractional rest. */
class CrownAccumulator(private val pxPerPoint: Float) {
    private var rest = 0f

    init {
        require(pxPerPoint > 0f) { "pxPerPoint must be positive" }
    }

    /** Adds [px] of travel (positive = louder); returns the whole points now due (may be negative). */
    fun add(px: Float): Int {
        rest += px
        val whole = (rest / pxPerPoint).toInt() // truncates toward zero
        rest -= whole * pxPerPoint
        return whole
    }

    fun reset() {
        rest = 0f
    }
}

/** Lets the level rise at most [maxUpPerSecond] points in any one second; going down is never limited. */
class UpLimiter(private val maxUpPerSecond: Int, private val windowMs: Long = 1_000) {
    private val ups = ArrayDeque<Pair<Long, Int>>() // time, points allowed up

    /** Returns how much of [delta] is allowed at [nowMs]: all of a negative delta, a capped part of a positive one. */
    fun allow(delta: Int, nowMs: Long): Int {
        if (delta <= 0) return delta
        while (ups.isNotEmpty() && nowMs - ups.first().first >= windowMs) ups.removeFirst()
        val room = (maxUpPerSecond - ups.sumOf { it.second }).coerceAtLeast(0)
        val ok = minOf(delta, room)
        if (ok > 0) ups.addLast(nowMs to ok)
        return ok
    }
}
