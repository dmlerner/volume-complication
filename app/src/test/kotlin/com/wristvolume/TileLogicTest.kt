package com.wristvolume

import org.junit.Assert.*
import org.junit.Test

class TileLogicTest {
    @Test fun levelsAscendInsideRange() {
        assertEquals((5..100 step 5).toList(), TileLogic.LEVELS)
        // kr0t: the ring must reach the whole range, not 26..66.
        assertEquals(5, TileLogic.LEVELS.first())
        assertEquals(100, TileLogic.LEVELS.last())
        assertTrue(TileLogic.LEVELS.zipWithNext().all { (a, b) -> a < b })
    }

    @Test fun parsesClicks() {
        assertEquals(TileLogic.Click.Mute, TileLogic.parseClick("mute"))
        assertEquals(TileLogic.Click.Set(40), TileLogic.parseClick("set:40"))
        assertEquals(TileLogic.Click.Set(45), TileLogic.parseClick(TileLogic.setId(45)))
        assertEquals(TileLogic.Click.Set(100), TileLogic.parseClick("set:100"))
        assertEquals(TileLogic.Click.Step(-1), TileLogic.parseClick(TileLogic.ID_DOWN))
        assertEquals(TileLogic.Click.Step(1), TileLogic.parseClick(TileLogic.ID_UP))
    }

    @Test fun ignoresOtherClicks() {
        assertNull(TileLogic.parseClick(null))
        assertNull(TileLogic.parseClick(""))
        assertNull(TileLogic.parseClick("set:43")) // not an offered level
        assertNull(TileLogic.parseClick("set:0"))
        assertNull(TileLogic.parseClick("set:105"))
        assertNull(TileLogic.parseClick("step:"))
        assertNull(TileLogic.parseClick("set:abc"))
        assertNull(TileLogic.parseClick("set:"))
        assertNull(TileLogic.parseClick("refresh"))
    }

    @Test fun litSegments() {
        assertEquals(0, TileLogic.litCount(0))
        assertEquals(0, TileLogic.litCount(4))
        assertEquals(1, TileLogic.litCount(5))
        assertEquals(1, TileLogic.litCount(9))
        assertEquals(9, TileLogic.litCount(45))
        assertEquals(11, TileLogic.litCount(59))
        assertEquals(20, TileLogic.litCount(100))
        assertTrue(TileLogic.isLit(7, 42))
        assertFalse(TileLogic.isLit(8, 42))
    }

    @Test fun texts() {
        assertEquals("Mute", TileLogic.muteLabel(false))
        assertEquals("Unmute", TileLogic.muteLabel(true))
        assertEquals("59", TileLogic.numberText(Level(59, false)))
        assertEquals("--", TileLogic.numberText(null))
        assertNull(TileLogic.hint(Level(59, false), false))
        assertEquals("muted", TileLogic.hint(Level(59, true), false))
        assertEquals("offline", TileLogic.hint(Level(59, true), true))
        assertEquals("offline", TileLogic.hint(null, true))
    }

    @Test fun afterClick() {
        // bns2: a volume change unmutes the WiiM (checked on the device 2026-11-26), so the tile must not keep "muted".
        assertEquals(Level(46, false), TileLogic.after(TileLogic.Click.Set(46), Level(59, true)))
        assertEquals(Level(59, true), TileLogic.after(TileLogic.Click.Mute, Level(59, false)))
        assertEquals(Level(59, false), TileLogic.after(TileLogic.Click.Mute, Level(59, true)))
        assertEquals(Level(60, false), TileLogic.after(TileLogic.Click.Step(1), Level(59, true)))
        // A step that changes nothing sends nothing, so the mute stays.
        assertEquals(Level(100, true), TileLogic.after(TileLogic.Click.Step(1), Level(100, true)))
        assertEquals(Level(58, false), TileLogic.after(TileLogic.Click.Step(-1), Level(59, false)))
        assertEquals(Level(100, false), TileLogic.after(TileLogic.Click.Step(1), Level(100, false)))
        assertEquals(Level(0, false), TileLogic.after(TileLogic.Click.Step(-1), Level(0, false)))
    }

    @Test fun segmentsFitTheSweep() {
        val seg = TileLogic.segmentDeg(270f, 2f)
        assertEquals(270f, seg * 20 + 2f * 19, 0.01f)
        assertTrue(seg > 10f) // still a usable touch target
    }

    /** mt95: freshness 0 ("never expires") left the tile hours stale on Wear OS 6, whose enter events come late. */
    @Test fun tileExpiresWithinMinutes() {
        assertTrue(Tunables.TILE_FRESH_MS in 30_000L..300_000L)
    }

    // todo rdtx: a tap draws at once from the stored level; HA is only read first when that level is too old.
    private val now = 1_000_000L
    private val fresh = now - 10_000L
    private val old = now - Tunables.TILE_TRUST_MS - 1

    @Test fun setDrawsAndSendsWithoutRead() {
        val p = TileLogic.plan(TileLogic.Click.Set(40), Level(55, true), old, now)
        assertEquals(TileLogic.Plan(Level(40, false), TapSend.Volume(40), needsRead = false), p)
        val none = TileLogic.plan(TileLogic.Click.Set(40), null, 0L, now)
        assertEquals(TileLogic.Plan(Level(40, false), TapSend.Volume(40), needsRead = false), none)
    }

    @Test fun stepAndMuteOnFreshLevelSendAtOnce() {
        assertEquals(TileLogic.Plan(Level(56, false), TapSend.Volume(56), false),
            TileLogic.plan(TileLogic.Click.Step(1), Level(55, false), fresh, now))
        assertEquals(TileLogic.Plan(Level(55, true), TapSend.Mute(true), false),
            TileLogic.plan(TileLogic.Click.Mute, Level(55, false), fresh, now))
        assertEquals(TileLogic.Plan(Level(54, false), TapSend.Volume(54), false),
            TileLogic.plan(TileLogic.Click.Step(-1), Level(55, true), fresh, now))
    }

    @Test fun stepOnOldLevelDrawsButReadsFirst() {
        assertEquals(TileLogic.Plan(Level(56, false), null, true),
            TileLogic.plan(TileLogic.Click.Step(1), Level(55, false), old, now))
        assertEquals(TileLogic.Plan(Level(55, true), null, true),
            TileLogic.plan(TileLogic.Click.Mute, Level(55, false), old, now))
        // A saved time in the future (clock change) is not trusted either.
        assertTrue(TileLogic.plan(TileLogic.Click.Step(1), Level(55, false), now + 1, now).needsRead)
        assertEquals(TileLogic.Plan(null, null, true), TileLogic.plan(TileLogic.Click.Mute, null, 0L, now))
    }

    @Test fun stepAtTheEndsSendsNothing() {
        assertEquals(TileLogic.Plan(Level(100, false), null, false),
            TileLogic.plan(TileLogic.Click.Step(1), Level(100, false), fresh, now))
        assertNull(TileLogic.sendFor(TileLogic.Click.Step(-1), Level(0, false)))
        assertEquals(TapSend.Mute(false), TileLogic.sendFor(TileLogic.Click.Mute, Level(0, true)))
    }

    @Test fun trustCoversOneTileRefresh() {
        assertTrue(Tunables.TILE_TRUST_MS > Tunables.TILE_FRESH_MS)
    }

    // todo daye: media row.
    @Test fun parsesMediaClicks() {
        assertEquals(TileLogic.Click.MediaKey(TileLogic.Media.PLAY_PAUSE), TileLogic.parseClick("media:play_pause"))
        assertEquals(TileLogic.Click.MediaKey(TileLogic.Media.NEXT), TileLogic.parseClick(TileLogic.mediaId(TileLogic.Media.NEXT)))
        assertEquals(TileLogic.Click.MediaKey(TileLogic.Media.PREVIOUS), TileLogic.parseClick("media:previous"))
        assertNull(TileLogic.parseClick("media:stop"))
        assertNull(TileLogic.parseClick("media:"))
    }

    @Test fun mediaIdsMatchTheHaScript() {
        // scripts.yaml wrist_media accepts exactly these actions.
        assertEquals(listOf("play_pause", "next", "previous"), TileLogic.Media.values().map { it.id })
    }

    @Test fun mediaKeyLeavesTheLevelAlone() {
        val base = Level(46, false)
        val click = TileLogic.Click.MediaKey(TileLogic.Media.PLAY_PAUSE)
        assertEquals(base, TileLogic.after(click, base))
        assertNull(TileLogic.sendFor(click, base))
    }

    @Test fun playPauseFlipsOnlyOnPlayPause() {
        assertFalse(TileLogic.playingAfter(TileLogic.Media.PLAY_PAUSE, true))
        assertTrue(TileLogic.playingAfter(TileLogic.Media.PLAY_PAUSE, false))
        assertTrue(TileLogic.playingAfter(TileLogic.Media.NEXT, true))
        assertFalse(TileLogic.playingAfter(TileLogic.Media.PREVIOUS, false))
        assertEquals("Pause", TileLogic.playPauseLabel(true))
        assertEquals("Play", TileLogic.playPauseLabel(false))
    }

    @Test fun aRecentPlayTapBeatsALaggingRead() {
        val tap = 1_000_000L
        // Just tapped to pause; HA still says playing: keep showing paused.
        assertFalse(TileLogic.playingShown(read = true, stored = false, storedAtMs = tap, nowMs = tap + 2_000))
        // Hold over: the read wins.
        assertTrue(TileLogic.playingShown(read = true, stored = false, storedAtMs = tap, nowMs = tap + Tunables.MEDIA_HOLD_MS))
        // No tap ever, unreadable reply: the stored flag.
        assertTrue(TileLogic.playingShown(read = null, stored = true, storedAtMs = 0L, nowMs = tap))
        assertFalse(TileLogic.playingShown(read = false, stored = true, storedAtMs = 0L, nowMs = tap))
    }

    // todo e333: the picture (77" screen) and music buttons beside Mute.
    @Test fun pictureAndMusicClicksParseAndChangeNoLevel() {
        assertEquals(TileLogic.Click.PictureToggle, TileLogic.parseClick(TileLogic.ID_PICTURE))
        assertEquals(TileLogic.Click.Music, TileLogic.parseClick(TileLogic.ID_MUSIC))
        val base = Level(40, false)
        for (c in listOf(TileLogic.Click.PictureToggle, TileLogic.Click.Music)) {
            assertEquals(base, TileLogic.after(c, base))
            assertNull(TileLogic.sendFor(c, base))
        }
    }

    @Test fun pictureStateParsesAndExpires() {
        assertEquals(TileLogic.Picture.ON, TileLogic.parsePicture("on"))
        assertEquals(TileLogic.Picture.OFF, TileLogic.parsePicture("off"))
        assertEquals(TileLogic.Picture.TV_OFF, TileLogic.parsePicture("tv_off"))
        assertEquals(TileLogic.Picture.UNKNOWN, TileLogic.parsePicture(null))
        assertEquals(TileLogic.Picture.UNKNOWN, TileLogic.parsePicture("weird"))
        val t = 1_000_000L
        assertEquals(TileLogic.Picture.OFF, TileLogic.pictureShown(TileLogic.Picture.OFF, t, t + 1_000))
        assertEquals(TileLogic.Picture.UNKNOWN, TileLogic.pictureShown(TileLogic.Picture.OFF, t, t + Tunables.PICTURE_HOLD_MS))
        assertEquals(TileLogic.Picture.UNKNOWN, TileLogic.pictureShown(TileLogic.Picture.OFF, 0L, t))
        assertEquals(TileLogic.Picture.UNKNOWN, TileLogic.pictureShown(TileLogic.Picture.ON, t + 5, t)) // clock went backwards
    }

    @Test fun pictureTapGuessesTheFlip() {
        assertEquals(TileLogic.Picture.ON, TileLogic.pictureAfterTap(TileLogic.Picture.OFF))
        assertEquals(TileLogic.Picture.OFF, TileLogic.pictureAfterTap(TileLogic.Picture.ON))
        assertEquals(TileLogic.Picture.OFF, TileLogic.pictureAfterTap(TileLogic.Picture.UNKNOWN))
        assertEquals(TileLogic.Picture.OFF, TileLogic.pictureAfterTap(TileLogic.Picture.TV_OFF))
    }

    /** bns2: a redraw whose HA read overlapped a tap must not draw or store that read (it predates the tap). */
    @Test fun readOverlappingATapIsDropped() {
        assertTrue(TileLogic.readStillValid(tapsAtStart = 7, tapsNow = 7))
        assertFalse(TileLogic.readStillValid(tapsAtStart = 7, tapsNow = 8))
    }
}
