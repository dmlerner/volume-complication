package com.wristvolume

import android.util.Log
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.degrees
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.Arc
import androidx.wear.protolayout.LayoutElementBuilders.ArcLine
import androidx.wear.protolayout.LayoutElementBuilders.ArcSpacer
import androidx.wear.protolayout.LayoutElementBuilders.Box
import androidx.wear.protolayout.LayoutElementBuilders.Column
import androidx.wear.protolayout.LayoutElementBuilders.FontStyle
import androidx.wear.protolayout.LayoutElementBuilders.Text
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * "Wrist volume" tile: always `media_player.soundbar`. A ring of [TileLogic.LEVELS] arc segments
 * (tap one = jump to that level), the level big in the middle between "−" / "+" (one point each),
 * a big media row through the middle: previous, play/pause, next (todo daye; HA's `script.wrist_media` sends them to
 * the 77" while the soundbar plays HDMI, else to the WiiM), and in the ring's bottom gap a picture button (the 77"'s
 * screen on/off, `script.wrist_picture`), a mute icon button and a music button (My Supermix on the soundbar with the
 * TV off, `script.wrist_music`), todo e333. Sizes and positions: [TileGeometry] (todo 6zy0).
 * Taps are LoadAction clickables. A tap is answered at once with the tapped level drawn
 * ([TileLogic.plan], from the stored level), and the HA call runs afterwards on a worker thread; a
 * failed send restores the old level and asks for a redraw. Waiting for HA before answering made a
 * tap look ignored for up to seconds (todo rdtx, docs/latency.md). Design and decisions: docs/tile.md.
 */
class VolumeTileService : TileService() {

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        val t0 = System.currentTimeMillis()
        val perf = PerfLog.get(this)
        val clickId = requestParams.currentState.lastClickableId
        val clicked = TileLogic.parseClick(clickId.takeIf { it.isNotEmpty() })
        // Sizes follow the screen (TileGeometry; todo 6zy0): 240 dp on the watch, 213 on the emulator.
        val scale = TileGeometry.scale(requestParams.deviceConfiguration.screenWidthDp)
        Log.i(TAG, "tile request: click='$clickId' screen=${requestParams.deviceConfiguration.screenWidthDp}dp")
        if (clicked != null) anyTaps.incrementAndGet() // a redraw reading HA right now must not overdraw this tap (bns2)
        if (clicked is TileLogic.Click.MediaKey || clicked == TileLogic.Click.PictureToggle || clicked == TileLogic.Click.Music) {
            val view = when (clicked) {
                is TileLogic.Click.MediaKey -> mediaTap(clicked.media)
                TileLogic.Click.PictureToggle -> pictureTap()
                else -> musicTap()
            }
            val answer = tile(view, scale)
            perf.record("tile.tap", System.currentTimeMillis() - t0, true)
            return Futures.immediateFuture(answer)
        }
        if (clicked != null) {
            // tile.tap = request to answer (tap -> drawn, our side; the watch's own draw time is not visible to the app).
            val answer = tile(tap(clicked), scale)
            perf.record("tile.tap", System.currentTimeMillis() - t0, true)
            return Futures.immediateFuture(answer)
        }
        val result = SettableFuture.create<TileBuilders.Tile>()
        worker.execute {
            val view = try {
                redraw()
            } catch (e: Exception) {
                Log.i(TAG, "tile request failed: ${e.javaClass.simpleName} ${e.message}")
                Store(this).let { View(it.lastLevel(TileLogic.ENTITY), offline = true, playing = it.playing(TileLogic.ENTITY), picture = picture(it)) }
            }
            val answer = tile(view, scale)
            perf.record("tile.redraw", System.currentTimeMillis() - t0, !view.offline)
            result.set(answer)
        }
        return result
    }

    @Suppress("OVERRIDE_DEPRECATION") // the replacement (batched interaction events) is not live
    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        // Asks for a redraw (which re-reads HA) when the tile is shown; enter events come late on Wear OS 6, so freshness also expires.
        PerfLog.get(this).record("tile.enter", 0, true)
        getUpdater(this).requestUpdate(VolumeTileService::class.java)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(
            ResourceBuilders.Resources.Builder().setVersion(RES_VERSION).apply {
                ICONS.forEach { (id, res) ->
                    addIdToImageMapping(id, ResourceBuilders.ImageResource.Builder()
                        .setAndroidResourceByResId(ResourceBuilders.AndroidImageResourceByResId.Builder().setResourceId(res).build())
                        .build())
                }
            }.build(),
        )

    /** What to draw: the soundbar's level (null = unknown), whether HA could not be reached, and whether it plays. */
    private data class View(val level: Level?, val offline: Boolean, val playing: Boolean = false,
                            val picture: TileLogic.Picture = TileLogic.Picture.UNKNOWN)

    /** The 77"'s picture state to draw, from the last picture tap's answer (todo e333). */
    private fun picture(store: Store, nowMs: Long = System.currentTimeMillis()) =
        TileLogic.pictureShown(store.picture(), store.pictureAtMs(), nowMs)

    private fun client(store: Store, nowMs: Long): HaClient {
        val urls = BuildConfig.HA_URLS.split(',').map { it.trim() }
        return HaClient(urls, BuildConfig.HA_TOKEN,
            initialPreferred = HaClient.initialIndex(urls, store.preferredUrl(), store.preferredAtMs(), nowMs),
            perf = PerfLog.get(this))
    }

    /** A redraw without a click: a just-saved level as is, else one HA read, else the stored level marked offline. */
    private fun redraw(): View {
        val start = System.currentTimeMillis()
        val tapsAtStart = anyTaps.get()
        val store = Store(this)
        val saved = store.lastLevel(TileLogic.ENTITY)
        // A level saved a moment ago is what we sent or drew for a tap (HA's WiiM state can lag a send): keep it.
        val storedPlaying = store.playing(TileLogic.ENTITY)
        val pic = picture(store, start)
        tapBase(saved, store.levelAtMs(TileLogic.ENTITY), start)?.let { return View(it, offline = false, playing = storedPlaying, picture = pic) }
        val client = client(store, start)
        val player = try {
            client.getPlayer(TileLogic.ENTITY, Budget.startingNow(Tunables.TILE_READ_BUDGET_MS))
        } catch (e: Exception) {
            Log.i(TAG, "tile read failed: ${e.javaClass.simpleName} ${e.message}")
            null
        }
        store.savePreferredUrl(client.preferredUrl)
        if (!TileLogic.readStillValid(tapsAtStart, anyTaps.get())) {
            // A tap came in during the read: the read predates it. Draw what the tap stored (todo bns2).
            Log.i(TAG, "tile read dropped: a tap came in while reading")
            return View(store.lastLevel(TileLogic.ENTITY), offline = false, playing = store.playing(TileLogic.ENTITY), picture = picture(store))
        }
        val playing = TileLogic.playingShown(player?.playing, storedPlaying, store.playTapAtMs(TileLogic.ENTITY), start)
        if (playing != storedPlaying) store.savePlaying(TileLogic.ENTITY, playing)
        val read = player?.level ?: return View(saved, offline = true, playing = playing, picture = pic)
        Log.i(TAG, "tile read: ${read.percent} muted=${read.muted} playing=${player.playing} in ${System.currentTimeMillis() - start} ms")
        store.saveLevel(TileLogic.ENTITY, read)
        return View(read, offline = false, playing = playing, picture = pic)
    }

    /**
     * A click: decide what it shows from the stored level, save that (so a quick second tap builds on it and a
     * redraw keeps it), queue the HA call, and return the view to draw now. No network on this path.
     */
    private fun tap(click: TileLogic.Click): View {
        val now = System.currentTimeMillis()
        val store = Store(this)
        val before = store.lastLevel(TileLogic.ENTITY)
        val plan = TileLogic.plan(click, before, store.levelAtMs(TileLogic.ENTITY), now)
        plan.shown?.let { store.saveLevel(TileLogic.ENTITY, it, now) }
        val gen = taps.incrementAndGet()
        val volume = plan.send is TapSend.Volume || (plan.needsRead && click is TileLogic.Click.Step)
        if (volume) lastVolumeTap.set(gen)
        worker.execute { deliver(click, plan, before, gen, volume) }
        Log.i(TAG, "tile $click: drew ${plan.shown} at once (send ${plan.send}, read first ${plan.needsRead})")
        return View(plan.shown, offline = false, playing = store.playing(TileLogic.ENTITY), picture = picture(store, now))
    }

    /**
     * A media button: flip the play/pause icon at once (held for [Tunables.MEDIA_HOLD_MS]), send it through
     * HA's `script.wrist_media` on the worker; a failed send flips the icon back and asks for a redraw.
     */
    private fun mediaTap(media: TileLogic.Media): View {
        val now = System.currentTimeMillis()
        val store = Store(this)
        val was = store.playing(TileLogic.ENTITY)
        val playing = TileLogic.playingAfter(media, was)
        if (media == TileLogic.Media.PLAY_PAUSE) store.savePlaying(TileLogic.ENTITY, playing, tapAtMs = now)
        worker.execute {
            val start = System.currentTimeMillis()
            val client = client(store, start)
            try {
                client.media(media.id, Budget.startingNow(Tunables.TAP_BUDGET_MS))
                store.savePreferredUrl(client.preferredUrl)
                Log.i(TAG, "tile media ${media.id}: sent ok in ${System.currentTimeMillis() - start} ms")
                PerfLog.get(this).record("tile.media", System.currentTimeMillis() - start, true)
            } catch (e: Exception) {
                Log.i(TAG, "tile media ${media.id} failed: ${e.javaClass.simpleName} ${e.message}")
                PerfLog.get(this).record("tile.media", System.currentTimeMillis() - start, false)
                if (media == TileLogic.Media.PLAY_PAUSE) store.savePlaying(TileLogic.ENTITY, was, tapAtMs = 0L)
                getUpdater(this).requestUpdate(VolumeTileService::class.java)
            }
        }
        Log.i(TAG, "tile media ${media.id}: drew playing=$playing at once")
        return View(store.lastLevel(TileLogic.ENTITY), offline = false, playing = playing, picture = picture(store, now))
    }

    /**
     * The picture button (todo e333): draw the guessed new state at once ([TileLogic.pictureAfterTap]), then on the
     * worker call `script.wrist_picture`, store what it reports (on / off / tv_off) and redraw if that differs.
     * A failed send forgets the state (plain TV icon) and redraws.
     */
    private fun pictureTap(): View {
        val now = System.currentTimeMillis()
        val store = Store(this)
        val guess = TileLogic.pictureAfterTap(picture(store, now))
        store.savePicture(guess, now)
        worker.execute {
            val start = System.currentTimeMillis()
            val client = client(store, start)
            try {
                val after = client.picture(Budget.startingNow(Tunables.TAP_BUDGET_MS))
                store.savePreferredUrl(client.preferredUrl)
                store.savePicture(after)
                Log.i(TAG, "tile picture: now ${after.id} in ${System.currentTimeMillis() - start} ms")
                PerfLog.get(this).record("tile.picture", System.currentTimeMillis() - start, true)
                if (after != guess) getUpdater(this).requestUpdate(VolumeTileService::class.java)
            } catch (e: Exception) {
                Log.i(TAG, "tile picture failed: ${e.javaClass.simpleName} ${e.message}")
                PerfLog.get(this).record("tile.picture", System.currentTimeMillis() - start, false)
                store.savePicture(TileLogic.Picture.UNKNOWN, 0L)
                getUpdater(this).requestUpdate(VolumeTileService::class.java)
            }
        }
        Log.i(TAG, "tile picture: drew ${guess.id} at once")
        return View(store.lastLevel(TileLogic.ENTITY), offline = false, playing = store.playing(TileLogic.ENTITY), picture = guess)
    }

    /**
     * The music button (todo e333): show pause at once (music is about to play; held like a play/pause tap),
     * then `script.wrist_music` on the worker (it returns at once; the music starts ~15 s later). The TV goes
     * off, so the picture state becomes tv_off. A failed send flips the icon back and redraws.
     */
    private fun musicTap(): View {
        val now = System.currentTimeMillis()
        val store = Store(this)
        val was = store.playing(TileLogic.ENTITY)
        store.savePlaying(TileLogic.ENTITY, true, tapAtMs = now)
        worker.execute {
            val start = System.currentTimeMillis()
            val client = client(store, start)
            try {
                client.music(Budget.startingNow(Tunables.TAP_BUDGET_MS))
                store.savePreferredUrl(client.preferredUrl)
                store.savePicture(TileLogic.Picture.TV_OFF)
                Log.i(TAG, "tile music: sent ok in ${System.currentTimeMillis() - start} ms")
                PerfLog.get(this).record("tile.music", System.currentTimeMillis() - start, true)
            } catch (e: Exception) {
                Log.i(TAG, "tile music failed: ${e.javaClass.simpleName} ${e.message}")
                PerfLog.get(this).record("tile.music", System.currentTimeMillis() - start, false)
                store.savePlaying(TileLogic.ENTITY, was, tapAtMs = 0L)
                getUpdater(this).requestUpdate(VolumeTileService::class.java)
            }
        }
        Log.i(TAG, "tile music: drew playing=true at once")
        return View(store.lastLevel(TileLogic.ENTITY), offline = false, playing = true, picture = picture(store, now))
    }

    /** On the worker: send what [tap] planned. A volume send that a newer one replaced is dropped (newest wins). */
    private fun deliver(click: TileLogic.Click, plan: TileLogic.Plan, before: Level?, gen: Long, volume: Boolean) {
        if (volume && lastVolumeTap.get() != gen) {
            Log.i(TAG, "tile $click: dropped, a newer volume tap replaces it")
            PerfLog.get(this).record("tile.send.dropped", 0, true)
            return
        }
        val start = System.currentTimeMillis()
        val store = Store(this)
        val client = client(store, start)
        val budget = Budget.startingNow(Tunables.TAP_BUDGET_MS)
        try {
            var send = plan.send
            var result = plan.shown
            if (plan.needsRead) {
                val live = client.getLevel(TileLogic.ENTITY, budget) ?: throw java.io.IOException("soundbar offline")
                send = TileLogic.sendFor(click, live)
                result = TileLogic.after(click, live)
            }
            when (val s = send) {
                is TapSend.Volume -> client.setVolume(TileLogic.ENTITY, s.percent, budget)
                is TapSend.Mute -> client.setMute(TileLogic.ENTITY, s.muted, budget)
                null -> {}
            }
            store.savePreferredUrl(client.preferredUrl)
            Log.i(TAG, "tile $click: sent $send ok in ${System.currentTimeMillis() - start} ms")
            PerfLog.get(this).record("tile.send", System.currentTimeMillis() - start, true)
            if (gen == taps.get() && result != null) {
                store.saveLevel(TileLogic.ENTITY, result) // fresh hold time: HA can lag the send
                // Always redraw (no network: the level was just saved), so a drawn state that went wrong heals (bns2).
                getUpdater(this).requestUpdate(VolumeTileService::class.java)
            }
            VolumeComplicationService.requestUpdate(this)
        } catch (e: Exception) {
            Log.i(TAG, "tile $click failed: ${e.javaClass.simpleName} ${e.message}")
            PerfLog.get(this).record("tile.send", System.currentTimeMillis() - start, false)
            if (gen == taps.get()) {
                // Undo the drawn level and mark it old, so the redraw reads HA (or shows "offline").
                before?.let { store.saveLevel(TileLogic.ENTITY, it, 0L) }
                getUpdater(this).requestUpdate(VolumeTileService::class.java)
            }
        }
    }

    private fun tile(view: View, s: Float): TileBuilders.Tile =
        TileBuilders.Tile.Builder()
            .setResourcesVersion(RES_VERSION)
            .setFreshnessIntervalMillis(Tunables.TILE_FRESH_MS) // enter events arrive late on Wear OS 6: expire instead
            .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout(view, s)))
            .build()

    private fun layout(view: View, s: Float): LayoutElementBuilders.LayoutElement {
        val level = view.level
        val muted = level?.muted == true
        val percent = level?.percent ?: 0
        val litColor = if (muted) MUTED_LIT else LIT
        val g = TileGeometry

        val arc = Arc.Builder().setAnchorAngle(degrees(START_DEG)).setAnchorType(LayoutElementBuilders.ARC_ANCHOR_START)
        val seg = TileLogic.segmentDeg(SWEEP_DEG, GAP_DEG)
        TileLogic.LEVELS.forEachIndexed { i, lv ->
            if (i > 0) arc.addContent(ArcSpacer.Builder().setLength(degrees(GAP_DEG)).build())
            arc.addContent(
                ArcLine.Builder()
                    .setLength(degrees(seg))
                    .setThickness(dp(g.ARC * s))
                    .setStrokeCap(LayoutElementBuilders.STROKE_CAP_BUTT)
                    .setColor(argb(if (level != null && TileLogic.isLit(i, percent)) litColor else UNLIT))
                    .setModifiers(
                        ModifiersBuilders.ArcModifiers.Builder()
                            .setClickable(load(TileLogic.setId(lv)))
                            .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription("Set volume to $lv").build())
                            .build(),
                    )
                    .build(),
            )
        }

        // Rows top to bottom at TileGeometry's positions (todo 6zy0): level, hint, media (big), picture / mute / music.
        val number = Box.Builder().setWidth(dp(g.NUMBER_W * s)).setHeight(dp(g.NUMBER_H * s))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(text(TileLogic.numberText(level), g.NUMBER_SP * s, if (muted) DIM else WHITE, bold = true))
            .build()
        val numberRow = row()
            .addContent(stepButton(TileLogic.ID_DOWN, "−", "Volume down ${TileLogic.STEP}", g.STEP * s))
            .addContent(number)
            .addContent(stepButton(TileLogic.ID_UP, "+", "Volume up ${TileLogic.STEP}", g.STEP * s))
            .build()
        val hint = TileLogic.hint(level, view.offline)
        val hintBox = Box.Builder().setHeight(dp(g.HINT_H * s))
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(text(hint ?: " ", g.HINT_SP * s, if (view.offline || muted) AMBER else DIM))
            .build()
        val mediaRow = row()
            .addContent(iconButton(TileLogic.mediaId(TileLogic.Media.PREVIOUS), IMG_PREV, "Previous track", g.MEDIA * s, BUTTON, WHITE))
            .addContent(hGap(g.MEDIA_GAP * s))
            .addContent(iconButton(TileLogic.mediaId(TileLogic.Media.PLAY_PAUSE), if (view.playing) IMG_PAUSE else IMG_PLAY,
                TileLogic.playPauseLabel(view.playing), g.PLAY * s, LIT, BLACK))
            .addContent(hGap(g.MEDIA_GAP * s))
            .addContent(iconButton(TileLogic.mediaId(TileLogic.Media.NEXT), IMG_NEXT, "Next track", g.MEDIA * s, BUTTON, WHITE))
            .build()
        // Picture (the 77"'s screen) and music (Supermix, TV off) flank Mute (todo e333), in the ring's bottom gap.
        val pic = view.picture
        val picOff = pic == TileLogic.Picture.OFF
        val bottomRow = row()
            .addContent(iconButton(TileLogic.ID_PICTURE, if (picOff) IMG_TV_OFF else IMG_TV, TileLogic.pictureLabel(pic), g.SIDE * s,
                if (picOff) AMBER else BUTTON, if (picOff) BLACK else if (pic == TileLogic.Picture.TV_OFF) DIM else WHITE))
            .addContent(hGap(g.SIDE_GAP * s))
            .addContent(iconButton(TileLogic.ID_MUTE, if (muted) IMG_MUTE else IMG_SOUND_ON, TileLogic.muteLabel(muted) + " soundbar",
                g.MUTE * s, if (muted) AMBER else BUTTON, if (muted) BLACK else WHITE))
            .addContent(hGap(g.SIDE_GAP * s))
            .addContent(iconButton(TileLogic.ID_MUSIC, IMG_MUSIC, "Play My Supermix on the soundbar, TV off", g.SIDE * s, BUTTON, WHITE))
            .build()
        val rows = Column.Builder().setWidth(expand()).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(vGap(g.NUMBER_TOP * s))
            .addContent(numberRow)
            .addContent(hintBox)
            .addContent(vGap((g.MEDIA_TOP - g.HINT_TOP - g.HINT_H) * s))
            .addContent(mediaRow)
            .addContent(vGap((g.BOTTOM_TOP - g.MEDIA_TOP - g.PLAY) * s))
            .addContent(bottomRow)
            .build()

        return Box.Builder()
            .setWidth(expand()).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .addContent(arc.build())
            .addContent(rows)
            .build()
    }

    private fun row() = LayoutElementBuilders.Row.Builder().setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
    private fun hGap(w: Float) = LayoutElementBuilders.Spacer.Builder().setWidth(dp(w)).build()
    private fun vGap(h: Float) = LayoutElementBuilders.Spacer.Builder().setHeight(dp(h)).build()

    /** A round "−" / "+" button beside the number: one [TileLogic.STEP] down or up. */
    private fun stepButton(id: String, label: String, description: String, size: Float): LayoutElementBuilders.LayoutElement {
        val mods = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(argb(BUTTON))
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(size / 2)).build())
                    .build(),
            )
            .setClickable(load(id))
            .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription(description).build())
            .build()
        return Box.Builder()
            .setWidth(dp(size)).setHeight(dp(size))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(mods)
            .addContent(text(label, size * 0.6f, WHITE, bold = true))
            .build()
    }

    /** A round button of [size] dp with a tinted icon (play, pause, previous, next). */
    private fun iconButton(id: String, image: String, description: String, size: Float, bg: Int, fg: Int): LayoutElementBuilders.LayoutElement {
        val mods = ModifiersBuilders.Modifiers.Builder()
            .setBackground(
                ModifiersBuilders.Background.Builder()
                    .setColor(argb(bg))
                    .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(size / 2)).build())
                    .build(),
            )
            .setClickable(load(id))
            .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription(description).build())
            .build()
        val icon = LayoutElementBuilders.Image.Builder()
            .setResourceId(image)
            .setWidth(dp(size * 0.6f)).setHeight(dp(size * 0.6f))
            .setColorFilter(LayoutElementBuilders.ColorFilter.Builder().setTint(argb(fg)).build())
            .build()
        return Box.Builder()
            .setWidth(dp(size)).setHeight(dp(size))
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
            .setModifiers(mods)
            .addContent(icon)
            .build()
    }

    private fun load(id: String) = ModifiersBuilders.Clickable.Builder()
        .setId(id)
        .setOnClick(ActionBuilders.LoadAction.Builder().build())
        .build()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = Text.Builder()
        .setText(s)
        .setMaxLines(1)
        .setFontStyle(
            FontStyle.Builder().setSize(sp(size)).setColor(argb(color))
                .setWeight(if (bold) LayoutElementBuilders.FONT_WEIGHT_BOLD else LayoutElementBuilders.FONT_WEIGHT_NORMAL)
                .build(),
        )
        .build()

    private companion object {
        const val TAG = "WristVolume"
        const val RES_VERSION = "5"
        const val IMG_PLAY = "play"
        const val IMG_PAUSE = "pause"
        const val IMG_PREV = "prev"
        const val IMG_NEXT = "next"
        const val IMG_TV = "tv"
        const val IMG_TV_OFF = "tv_off"
        const val IMG_MUSIC = "music_note"
        const val IMG_SOUND_ON = "volume_up"
        const val IMG_MUTE = "mute"
        val ICONS = mapOf(IMG_PLAY to R.drawable.ic_play, IMG_PAUSE to R.drawable.ic_pause,
            IMG_PREV to R.drawable.ic_skip_prev, IMG_NEXT to R.drawable.ic_skip_next,
            IMG_TV to R.drawable.ic_tv, IMG_TV_OFF to R.drawable.ic_tv_off, IMG_MUSIC to R.drawable.ic_music_note,
            IMG_SOUND_ON to R.drawable.ic_volume_up, IMG_MUTE to R.drawable.ic_mute)
        /** The arc starts at 225 deg (bottom left; 0 = 12 o'clock, clockwise) and sweeps 270 deg to the bottom right. */
        const val START_DEG = 225f
        const val SWEEP_DEG = 270f
        const val GAP_DEG = 2f
        const val WHITE = 0xFFFFFFFF.toInt()
        const val BLACK = 0xFF000000.toInt()
        const val DIM = 0xFF9AA0A6.toInt()
        const val LIT = 0xFF4FC3F7.toInt()
        const val MUTED_LIT = 0xFF6B5A3A.toInt()
        const val UNLIT = 0xFF2B3138.toInt()
        const val BUTTON = 0xFF333B44.toInt()
        const val AMBER = 0xFFFFB74D.toInt()
        /** One request at a time, in order, off the main thread. */
        val worker = Executors.newSingleThreadExecutor()
        /** Counts taps; the last one decides what is stored after a send. */
        val taps = AtomicLong()
        /** The newest tap that sends a volume: an older one still queued is dropped. */
        val lastVolumeTap = AtomicLong()
        /** Counts every tap (volume, mute, media, picture, music): a redraw's HA read that overlapped one is dropped. */
        val anyTaps = AtomicLong()
    }
}
