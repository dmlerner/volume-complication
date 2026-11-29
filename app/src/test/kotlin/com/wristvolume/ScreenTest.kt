package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenTest {
    private val bar = Target("soundbar", "media_player.soundbar", "vol")
    private val desk = Target("desk", "media_player.lg_webos_tv_oled48c1pub", "desk")
    private val group = Target("soundbar group", "media_player.soundbar_group", "group")
    private fun model(last: Level? = Level(40, false)) = VolumeModel(bar, last)

    @Test fun loadingShowsLastLevelDimmed() {
        val s = model().screen()
        assertEquals("40", s.text); assertTrue(s.dimmed); assertEquals(0.4f, s.fraction, 0.001f)
    }

    @Test fun neverReadShowsDashes() {
        val s = model(null).screen()
        assertEquals("--", s.text); assertTrue(s.dimmed)
    }

    @Test fun readMakesItLive() {
        val m = model()
        assertNull(m.onRead(bar.entity, Level(49, false)))
        val s = m.screen()
        assertEquals("49", s.text); assertFalse(s.dimmed)
    }

    @Test fun pendingDeltaAppliesToTheLevelRead() {
        val m = model(Level(40, false))
        assertNull(m.nudge(3, 0))
        assertNull(m.nudge(2, 10))
        assertEquals(0.45f, m.screen().fraction, 0.001f) // the ring already shows the pending points
        assertEquals(60, m.onRead(bar.entity, Level(55, false)))
        assertEquals(60, m.level!!.percent)
        assertEquals(0, m.pending)
    }

    @Test fun nudgeWhenLiveReturnsNewLevelAndClamps() {
        val m = model(); m.onRead(bar.entity, Level(99, false))
        assertEquals(100, m.nudge(2, 0))
        assertNull(m.nudge(2, 5_000)) // already at the top
        assertEquals(90, m.nudge(-10, 5_001))
    }

    @Test fun upwardRateLimitDropsExtra() {
        val m = model(); m.onRead(bar.entity, Level(20, false))
        assertEquals(35, m.nudge(40, 0)) // only 15 allowed in this second
        assertNull(m.nudge(5, 500))
        assertEquals(40, m.nudge(5, 1_500))
        assertEquals(30, m.nudge(-10, 1_501)) // down is free
    }

    @Test fun offlineAndErrorShowMessagesAndIgnoreInput() {
        val m = model()
        m.onRead(bar.entity, null)
        assertEquals("soundbar offline", m.screen().message)
        assertNull(m.nudge(2, 0)); assertNull(m.toggleMute())
        m.beginRead(); m.onReadFailed(bar.entity)
        assertEquals("Can't reach soundbar", m.screen().message)
        m.beginRead()
        assertNull(m.screen().message)
    }

    @Test fun muteOnlyWhenLive() {
        val m = model()
        assertNull(m.toggleMute())
        m.onRead(bar.entity, Level(30, false))
        assertEquals(true, m.toggleMute())
        assertEquals("mute", m.screen().text)
        assertEquals(false, m.toggleMute())
        assertEquals("30", m.screen().text)
    }

    @Test fun complicationContentPerState() {
        assertEquals("vol", complicationContent(bar, null).text)
        assertNull(complicationContent(bar, null).title)
        assertEquals("49", complicationContent(bar, Level(49, false)).text)
        assertEquals(49, complicationContent(bar, Level(49, false)).ranged)
        assertEquals("mute", complicationContent(bar, Level(49, true)).text)
        assertEquals("vol", complicationContent(bar, Level(49, false)).title)
        assertEquals("Soundbar volume 49, tap to change", complicationContent(bar, Level(49, false)).description)
    }

    @Test fun complicationContentUsesTheTargetsShortLabel() {
        val c = complicationContent(desk, Level(16, false))
        assertEquals("16", c.text); assertEquals("desk", c.title); assertEquals("Desk volume 16, tap to change", c.description)
        assertEquals("bedro", complicationContent(Target("bedroom", "media_player.b", "bedroom"), Level(3, false)).title)
        assertEquals("desk", complicationContent(desk, null).text)
    }

    @Test fun complicationShowsWhatWasChangedInTheLast30Min() {
        val min = 60_000L
        assertEquals(bar, complicationTarget(null, 0, 100 * min, bar))
        assertEquals(desk, complicationTarget(desk, 100 * min, 129 * min, bar))
        assertEquals(bar, complicationTarget(desk, 100 * min, 130 * min, bar))
        assertEquals(bar, complicationTarget(desk, 100 * min, 99 * min, bar)) // clock went back
    }

    @Test fun pickIsRememberedFor5Min() {
        val min = 60_000L
        assertNull(freshPick(null, 0, min))
        assertEquals(desk, freshPick(desk, 10 * min, 14 * min))
        assertNull(freshPick(desk, 10 * min, 15 * min))
    }

    private fun list(default: String = bar.entity, vararg t: Listed) = TargetList(default, t.toList())
    private val twoUp = list(bar.entity, Listed(bar, Level(49, false)), Listed(desk, Level(16, false)))

    @Test fun listOpensOnTheDefaultAndShowsItsLevelLive() {
        val m = model(Level(40, false))
        assertFalse(m.listLoaded)
        assertNull(m.onList(list(desk.entity, Listed(bar, Level(49, false)), Listed(desk, Level(16, false))), null))
        assertTrue(m.listLoaded)
        assertEquals(desk, m.target)
        val s = m.screen()
        assertEquals("desk", s.name); assertEquals("16", s.text); assertFalse(s.dimmed); assertEquals(2, s.count); assertEquals(1, s.index)
    }

    @Test fun listOpensOnARecentPickIfListed() {
        val m = VolumeModel(desk, Level(20, false))
        assertEquals("desk", m.screen().name) // before the list lands, the pick is shown
        m.onList(twoUp, desk.entity)
        assertEquals(desk, m.target)
        val m2 = VolumeModel(group, null)
        m2.onList(twoUp, group.entity) // the group is off, not listed: the default
        assertEquals(bar, m2.target)
    }

    @Test fun pendingInputAppliesOnlyIfTheTargetStayed() {
        val m = model(Level(40, false))
        m.nudge(4, 0)
        assertEquals(53, m.onList(twoUp, null)) // soundbar shown, soundbar default: 49 + 4
        val m2 = model(Level(40, false))
        m2.nudge(4, 0)
        assertNull(m2.onList(list(desk.entity, Listed(bar, Level(49, false)), Listed(desk, Level(16, false))), null))
        assertEquals("16", m2.screen().text) // switched to desk: the input meant for the soundbar is dropped
        assertEquals(0, m2.pending)
    }

    @Test fun listWithTheDefaultOfflineShowsOffline() {
        val m = model()
        m.onList(list(bar.entity, Listed(bar, null)), null)
        assertEquals("soundbar offline", m.screen().message)
        val m2 = model()
        m2.onListFailed()
        assertEquals("Can't reach soundbar", m2.screen().message)
    }

    @Test fun pickerWrapsAndShowsKnownLevels() {
        val m = model()
        assertFalse(m.select(1)) // no list yet
        m.onList(twoUp, null)
        assertEquals(51, m.nudge(2, 0))
        assertTrue(m.select(1))
        assertEquals("16", m.screen().text); assertFalse(m.screen().dimmed); assertEquals("desk", m.screen().name)
        assertTrue(m.select(1))
        assertEquals("51", m.screen().text) // back on the soundbar, the level it was left at
        assertTrue(m.select(-1))
        assertEquals(desk, m.target)
        val one = model(); one.onList(list(bar.entity, Listed(bar, Level(49, false))), null)
        assertFalse(one.select(1))
    }

    @Test fun readsForAnotherTargetAreIgnored() {
        val m = model()
        m.onList(twoUp, null)
        m.beginRead()
        m.select(1) // to desk while the soundbar re-read is out
        assertEquals(Phase.LIVE, m.phase)
        assertNull(m.onRead(bar.entity, Level(10, false)))
        m.onReadFailed(bar.entity)
        assertEquals("16", m.screen().text); assertNull(m.screen().message)
        assertNull(m.onRead(desk.entity, Level(18, true)))
        assertEquals("mute", m.screen().text)
        m.select(1)
        assertEquals("49", m.screen().text) // the stale soundbar read did not land
    }

    @Test fun pickerToAnOfflineTargetAndBack() {
        val m = model()
        m.onList(list(bar.entity, Listed(bar, Level(49, false)), Listed(group, null)), null)
        m.select(1)
        assertEquals("soundbar group offline", m.screen().message)
        assertNull(m.nudge(2, 0))
        m.select(1)
        assertNull(m.screen().message)
        assertEquals(51, m.nudge(2, 0))
    }

    @Test fun upLimiterIsPerTarget() {
        val m = model()
        m.onList(twoUp, null)
        assertEquals(64, m.nudge(40, 0)) // 15 allowed on the soundbar
        m.select(1)
        assertEquals(31, m.nudge(40, 10)) // and a fresh 15 on desk
        assertNull(m.nudge(1, 20))
    }

    @Test fun muteFollowsTheTarget() {
        val m = model()
        m.onList(twoUp, null)
        m.select(1)
        assertEquals(true, m.toggleMute())
        m.select(1)
        assertEquals("49", m.screen().text)
        m.select(1)
        assertEquals("mute", m.screen().text)
    }

    // VOL-ybgvlv: HA's WiiM state can lag a confirmed volume_set by more than the 1.5 s re-read.

    /** Live on the soundbar at 47, then 49 sent and confirmed at t=1000. */
    private fun sentAt49(): VolumeModel {
        val m = model()
        m.onRead(bar.entity, Level(47, false))
        assertEquals(49, m.nudge(2, 0))
        m.onSent(bar.entity, 1_000, percent = 49)
        m.beginRead()
        return m
    }

    @Test fun laggingReadAfterASendKeepsTheSentLevelAndRechecks() {
        val m = sentAt49()
        assertNull(m.onRead(bar.entity, Level(47, false), 2_500)) // HA still says 47
        assertTrue(m.recheck)
        assertEquals("49", m.screen().text); assertFalse(m.screen().dimmed)
        m.beginRead()
        assertNull(m.onRead(bar.entity, Level(49, false), 5_500)) // caught up
        assertFalse(m.recheck)
        assertEquals("49", m.screen().text)
    }

    @Test fun recheckTakesHasAnswerEvenIfItStillDisagrees() {
        val m = sentAt49()
        m.onRead(bar.entity, Level(47, false), 2_500)
        m.beginRead()
        m.onRead(bar.entity, Level(45, false), 5_500) // someone else changed it: believe HA
        assertFalse(m.recheck)
        assertEquals("45", m.screen().text)
    }

    @Test fun agreeingReadNeedsNoRecheckAndLaterReadsAreTaken() {
        val m = sentAt49()
        m.onRead(bar.entity, Level(49, false), 2_500)
        assertFalse(m.recheck)
        m.beginRead()
        m.onRead(bar.entity, Level(40, false), 3_000) // the send is settled: a new value is real
        assertFalse(m.recheck); assertEquals("40", m.screen().text)
    }

    @Test fun readLongAfterASendIsTaken() {
        val m = sentAt49()
        m.onRead(bar.entity, Level(47, false), 1_000 + Tunables.SENT_HOLD_MS)
        assertFalse(m.recheck); assertEquals("47", m.screen().text)
    }

    @Test fun pendingPointsApplyToTheHeldLevel() {
        val m = sentAt49()
        assertNull(m.nudge(1, 2_000)) // crown during the re-read
        assertEquals(50, m.onRead(bar.entity, Level(47, false), 2_500))
        assertTrue(m.recheck)
    }

    @Test fun laggingMuteIsHeldToo() {
        val m = sentAt49()
        m.onSent(bar.entity, 1_200, muted = true)
        m.onRead(bar.entity, Level(49, false), 2_700) // volume caught up, mute not yet
        assertTrue(m.recheck)
        assertEquals("mute", m.screen().text)
    }

    @Test fun aSendOnAnotherTargetHoldsNothingHere() {
        val m = model()
        m.onList(twoUp, null)
        m.onSent(desk.entity, 1_000, percent = 30)
        m.beginRead()
        m.onRead(bar.entity, Level(47, false), 2_500)
        assertFalse(m.recheck); assertEquals("47", m.screen().text)
    }
}
