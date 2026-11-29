package com.wristvolume

import android.content.Context

/**
 * In SharedPreferences: the last known level per entity, the target last picked with the picker and
 * the target last changed (each with a time), and which HA URL answered last.
 */
class Store(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("wristvolume", Context.MODE_PRIVATE)

    /** The last level of [entity] seen from the watch, or null if never read. */
    fun lastLevel(entity: String): Level? {
        val k = "lvl:$entity"
        if (p.contains("$k:p")) return Level(p.getInt("$k:p", 0), p.getBoolean("$k:m", false))
        // Before VOL-r77ygf only the soundbar's level was kept, under "percent" / "muted".
        if (entity == SOUNDBAR && p.contains("percent")) return Level(p.getInt("percent", 0), p.getBoolean("muted", false))
        return null
    }

    /** When [entity]'s level was last saved (0 = never or before VOL-1emzus), for the complication's skip rule. */
    fun levelAtMs(entity: String): Long = p.getLong("lvl:$entity:at", 0L)

    fun saveLevel(entity: String, level: Level, nowMs: Long = System.currentTimeMillis()) {
        p.edit().putInt("lvl:$entity:p", level.percent).putBoolean("lvl:$entity:m", level.muted)
            .putLong("lvl:$entity:at", nowMs).apply()
    }

    /** Whether [entity] was last seen or made `playing` (the tile's play/pause icon, todo daye). */
    fun playing(entity: String): Boolean = p.getBoolean("lvl:$entity:pl", false)

    /** When the tile last flipped [playing] with a tap (0 = never): a read doesn't override it for a moment. */
    fun playTapAtMs(entity: String): Long = p.getLong("lvl:$entity:pltap", 0L)

    /** Saves [playing]; [tapAtMs] is set for a play/pause tap, null for a read. */
    fun savePlaying(entity: String, playing: Boolean, tapAtMs: Long? = null) {
        val e = p.edit().putBoolean("lvl:$entity:pl", playing)
        tapAtMs?.let { e.putLong("lvl:$entity:pltap", it) }
        e.apply()
    }

    /** The 77"'s picture as the last picture tap reported it (todo e333), and when (0 = never). */
    fun picture(): TileLogic.Picture = TileLogic.parsePicture(p.getString("pic", null))
    fun pictureAtMs(): Long = p.getLong("pic:at", 0L)
    fun savePicture(picture: TileLogic.Picture, nowMs: Long = System.currentTimeMillis()) {
        p.edit().putString("pic", picture.id).putLong("pic:at", nowMs).apply()
    }

    /** Saves every listed level at once (one write). */
    fun saveLevels(list: TargetList, nowMs: Long = System.currentTimeMillis()) {
        val e = p.edit()
        for (t in list.targets) {
            val l = t.level ?: continue
            val k = "lvl:${t.target.entity}"
            e.putInt("$k:p", l.percent).putBoolean("$k:m", l.muted).putLong("$k:at", nowMs)
        }
        e.apply()
    }

    /** The target last picked with the picker, and when. */
    fun picked(): Target? = readTarget("pick")
    fun pickedAtMs(): Long = p.getLong("pick:at", 0L)
    fun savePicked(t: Target, nowMs: Long = System.currentTimeMillis()) = writeTarget("pick", t, nowMs)

    /** The target whose volume or mute the screen last changed, and when. */
    fun controlled(): Target? = readTarget("ctl")
    fun controlledAtMs(): Long = p.getLong("ctl:at", 0L)
    fun saveControlled(t: Target, nowMs: Long = System.currentTimeMillis()) = writeTarget("ctl", t, nowMs)

    private fun readTarget(k: String): Target? {
        val entity = p.getString("$k:entity", null) ?: return null
        val name = p.getString("$k:name", null) ?: return null
        return Target(name, entity, p.getString("$k:short", null) ?: name.take(Target.SHORT_MAX))
    }

    private fun writeTarget(k: String, t: Target, nowMs: Long) {
        p.edit().putString("$k:entity", t.entity).putString("$k:name", t.name).putString("$k:short", t.short)
            .putLong("$k:at", nowMs).apply()
    }

    /** The URL (not an index, so a changed URL list cannot remap it) that answered last, if saved. */
    fun preferredUrl(): String? = p.getString("pref_url", null)

    fun preferredAtMs(): Long = p.getLong("pref_at", 0L)

    /** Remembers [url]; the timestamp moves only when the URL changes, so a preference cannot renew itself forever. */
    fun savePreferredUrl(url: String, nowMs: Long = System.currentTimeMillis()) {
        if (url == preferredUrl()) return
        p.edit().putString("pref_url", url).putLong("pref_at", nowMs).apply()
    }

    private companion object {
        const val SOUNDBAR = "media_player.soundbar"
    }
}
