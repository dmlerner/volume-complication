package com.wristvolume

enum class Phase { LOADING, LIVE, OFFLINE, ERROR }

/** What the view draws. */
data class ScreenState(
    val name: String,
    val text: String,
    /** 0..1 ring fill. */
    val fraction: Float,
    /** True while the level is only the last known one, not yet read from HA. */
    val dimmed: Boolean,
    /** Replaces the number when set (offline / error); tapping then retries. */
    val message: String?,
    /** Targets in the picker (dots under the name when more than one) and which one is shown. */
    val count: Int = 1,
    val index: Int = 0,
)

/**
 * The volume screen's logic with no Android in it. All methods run on one thread (the main thread).
 * Methods that may need a network send return what to send, or null.
 *
 * Opens on [initial] (the target picked last, else the soundbar) with its [last] known level dimmed
 * until the target list lands ([onList]); then the picker ([select]) moves through the list. Levels
 * are kept per target, so switching shows the level the list (or the last read or send) gave,
 * without another read. The up-limiter is per target.
 */
class VolumeModel(
    initial: Target,
    last: Level?,
    private val newLimiter: () -> UpLimiter = { UpLimiter(Tunables.MAX_UP_PER_SECOND) },
) {
    private var targets: List<Target> = listOf(initial)
    /** Last known level of each target, same order as [targets]. */
    private var levels: MutableList<Level?> = mutableListOf(last)
    private val limiters = HashMap<String, UpLimiter>()

    /** True once the target list has landed; until then only the initial target is known. */
    var listLoaded = false
        private set
    var index = 0
        private set
    val target: Target get() = targets[index]
    val count: Int get() = targets.size

    var phase = Phase.LOADING
        private set
    /** The level on screen: the last known one until a read lands, then the live one. */
    val level: Level? get() = levels[index]
    /** Points asked for before the read landed; applied to the level that was read. */
    var pending = 0
        private set

    fun beginRead() {
        phase = Phase.LOADING
    }

    /**
     * The target list landed. Shows [picked] (the target picked in the last few minutes) if it is
     * listed, else the list's default. Input that arrived meanwhile is applied only if the target
     * did not change (it was meant for the one on screen); returns the percent to send, if any.
     */
    fun onList(list: TargetList, picked: String?): Int? {
        val shown = target.entity
        val p = pending
        pending = 0
        targets = list.targets.map { it.target }
        levels = list.targets.map { it.level }.toMutableList()
        index = list.indexOf(picked).takeIf { it >= 0 } ?: list.defaultIndex
        listLoaded = true
        val l = levels[index]
        if (l == null) {
            phase = Phase.OFFLINE
            return null
        }
        phase = Phase.LIVE
        return if (p != 0 && target.entity == shown) applyPending(l, p) else null
    }

    fun onListFailed() {
        phase = Phase.ERROR
        pending = 0
    }

    /** What HA confirmed setting on one entity, and when ([onSent]). */
    private data class Sent(val percent: Int?, val muted: Boolean?, val atMs: Long, val rechecked: Boolean = false)
    private val sent = HashMap<String, Sent>()

    /**
     * True when the last [onRead] kept the sent level over a disagreeing read (HA's state can lag a
     * confirmed `volume_set` by more than [Tunables.REREAD_DELAY_MS]): read once more in
     * [Tunables.RECHECK_DELAY_MS], and that read is taken as it is.
     */
    var recheck = false
        private set

    /** HA confirmed setting [entity]'s volume to [percent] and/or its mute to [muted]. */
    fun onSent(entity: String, nowMs: Long, percent: Int? = null, muted: Boolean? = null) {
        val prev = sent[entity]?.takeIf { nowMs - it.atMs in 0 until Tunables.SENT_HOLD_MS }
        sent[entity] = Sent(percent ?: prev?.percent, muted ?: prev?.muted, nowMs)
    }

    /**
     * [l] as shown: within [Tunables.SENT_HOLD_MS] of a confirmed send, a read that disagrees with
     * it the first time is taken for HA's lag and the sent value is kept; the recheck's answer wins.
     */
    private fun heldOver(entity: String, l: Level, nowMs: Long): Level {
        val s = sent[entity] ?: return l
        if (nowMs - s.atMs !in 0 until Tunables.SENT_HOLD_MS) return l.also { sent.remove(entity) }
        val expected = Level(s.percent ?: l.percent, s.muted ?: l.muted)
        if (expected == l) return l.also { sent.remove(entity) }
        if (s.rechecked) return l.also { sent.remove(entity) }
        sent[entity] = s.copy(rechecked = true)
        recheck = true
        return expected
    }

    /**
     * A read of [entity] landed ([l] null = offline) at [nowMs]. Ignored if another target is on
     * screen now. Sets [recheck] if the read was held over by a recent send.
     */
    fun onRead(entity: String, l: Level?, nowMs: Long = 0L): Int? {
        recheck = false
        if (entity != target.entity) return null
        val p = pending
        pending = 0
        if (l == null) {
            phase = Phase.OFFLINE
            return null
        }
        phase = Phase.LIVE
        val shown = heldOver(entity, l, nowMs)
        if (p == 0) {
            levels[index] = shown
            return null
        }
        return applyPending(shown, p)
    }

    fun onReadFailed(entity: String) {
        if (entity != target.entity) return
        phase = Phase.ERROR
        pending = 0
    }

    private fun applyPending(l: Level, p: Int): Int? {
        val t = step(l.percent, p)
        levels[index] = l.copy(percent = t)
        return t.takeIf { it != l.percent }
    }

    /**
     * Picker: moves [delta] targets along the list (wrapping). Shows the new target's known level
     * at once (offline if it has none). Returns false if there is nothing to switch to.
     */
    fun select(delta: Int): Boolean {
        if (!listLoaded || count < 2 || delta == 0) return false
        index = (index + delta).mod(count)
        pending = 0
        phase = if (level == null) Phase.OFFLINE else Phase.LIVE
        return true
    }

    /** Crown or tap: [delta] points. Returns the percent to send, or null (nothing to send yet or no change). */
    fun nudge(delta: Int, nowMs: Long): Int? {
        if (phase == Phase.OFFLINE || phase == Phase.ERROR) return null
        val ok = limiters.getOrPut(target.entity, newLimiter).allow(delta, nowMs)
        if (ok == 0) return null
        if (phase == Phase.LOADING) {
            pending += ok
            return null
        }
        val cur = level ?: return null
        val t = step(cur.percent, ok)
        if (t == cur.percent) return null
        levels[index] = cur.copy(percent = t)
        return t
    }

    /** Flips mute; returns the new muted state to send, or null unless the level is live. */
    fun toggleMute(): Boolean? {
        val cur = level
        if (phase != Phase.LIVE || cur == null) return null
        val next = cur.copy(muted = !cur.muted)
        levels[index] = next
        return next.muted
    }

    fun screen(): ScreenState {
        val name = target.name
        val cur = level
        val shown = cur?.percent ?: 0
        val fraction = (shown + pending.coerceAtLeast(0)).coerceIn(0, MAX_LEVEL) / 100f
        return when (phase) {
            Phase.OFFLINE -> ScreenState(name, "", 0f, false, "$name offline", count, index)
            Phase.ERROR -> ScreenState(name, "", 0f, false, "Can't reach $name", count, index)
            Phase.LOADING -> ScreenState(
                name,
                if (cur == null) "--" else textFor(cur),
                if (cur == null) 0f else fraction,
                dimmed = true,
                message = null,
                count = count,
                index = index,
            )
            Phase.LIVE -> ScreenState(name, textFor(cur!!), fraction, false, null, count, index)
        }
    }

    private fun textFor(l: Level) = if (l.muted) "mute" else l.percent.toString()
}

/** The target to open on: the one picked within [Tunables.PICK_MEMORY_MS], else null (use the list's default). */
fun freshPick(picked: Target?, pickedAtMs: Long, nowMs: Long): Target? =
    picked?.takeIf { nowMs - pickedAtMs in 0 until Tunables.PICK_MEMORY_MS }

/** The target the complication shows: the one last changed within [Tunables.CONTROLLED_MEMORY_MS], else [soundbar]. */
fun complicationTarget(controlled: Target?, controlledAtMs: Long, nowMs: Long, soundbar: Target): Target =
    controlled?.takeIf { nowMs - controlledAtMs in 0 until Tunables.CONTROLLED_MEMORY_MS } ?: soundbar

/** What a complication shows for the last known level. */
data class ComplicationContent(val text: String, val title: String?, val ranged: Int?, val description: String)

/** Text = level (or `mute`), title = the target's short label (`vol` for the soundbar). */
fun complicationContent(target: Target, level: Level?): ComplicationContent {
    val title = target.short.take(Target.SHORT_MAX)
    val name = target.name.replaceFirstChar { it.uppercaseChar() }
    return when {
        level == null -> ComplicationContent(title, null, null, "Wrist volume, tap to open")
        level.muted -> ComplicationContent("mute", title, level.percent, "$name muted, tap to change")
        else -> ComplicationContent(level.percent.toString(), title, level.percent, "$name volume ${level.percent}, tap to change")
    }
}
