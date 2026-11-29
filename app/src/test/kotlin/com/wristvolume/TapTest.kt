package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TapTest {
    private val step = Tunables.TAP_STEP
    private fun limiter() = UpLimiter(Tunables.MAX_UP_PER_SECOND)

    @Test fun upStepsFromTheLiveLevel() {
        assertEquals(TapSend.Volume(49 + step), tapSend(TapKind.UP, Level(49, false), limiter(), 0))
    }

    @Test fun downStepsFromTheLiveLevel() {
        assertEquals(TapSend.Volume(49 - step), tapSend(TapKind.DOWN, Level(49, false), limiter(), 0))
    }

    @Test fun clampsAtTheEnds() {
        assertEquals(TapSend.Volume(100), tapSend(TapKind.UP, Level(99, false), limiter(), 0))
        assertNull(tapSend(TapKind.UP, Level(100, false), limiter(), 0))
        assertEquals(TapSend.Volume(0), tapSend(TapKind.DOWN, Level(1, false), limiter(), 0))
        assertNull(tapSend(TapKind.DOWN, Level(0, false), limiter(), 0))
    }

    @Test fun upAndDownLeaveMuteAlone() {
        val base = Level(30, true)
        val send = tapSend(TapKind.UP, base, limiter(), 0)!!
        assertEquals(Level(30 + step, true), applied(base, send))
    }

    @Test fun muteToggles() {
        assertEquals(TapSend.Mute(true), tapSend(TapKind.MUTE, Level(40, false), limiter(), 0))
        assertEquals(TapSend.Mute(false), tapSend(TapKind.MUTE, Level(40, true), limiter(), 0))
        assertEquals(Level(40, true), applied(Level(40, false), TapSend.Mute(true)))
    }

    @Test fun burstOfUpTapsIsCappedPerSecond() {
        val l = limiter()
        var level = Level(20, false)
        var t = 0L
        repeat(20) { // 20 taps in 1 s
            tapSend(TapKind.UP, level, l, t)?.let { level = applied(level, it) }
            t += 50
        }
        assertEquals(20 + Tunables.MAX_UP_PER_SECOND, level.percent)
        // A second later there is room again.
        assertEquals(TapSend.Volume(level.percent + step), tapSend(TapKind.UP, level, l, 2_000))
    }

    @Test fun downIsNeverLimited() {
        val l = limiter()
        var level = Level(80, false)
        repeat(30) { i -> tapSend(TapKind.DOWN, level, l, i * 10L)?.let { level = applied(level, it) } }
        assertEquals(80 - 30 * step, level.percent)
    }

    @Test fun recentSavedLevelIsTheBaseElseReadLive() {
        val saved = Level(51, false)
        assertEquals(saved, tapBase(saved, 1_000, 1_000 + Tunables.SENT_HOLD_MS - 1))
        assertNull(tapBase(saved, 1_000, 1_000 + Tunables.SENT_HOLD_MS))
        assertNull(tapBase(saved, 5_000, 1_000)) // saved "in the future": clock changed, read live
        assertNull(tapBase(null, 1_000, 1_000))
    }

    @Test fun quickSecondTapBuildsOnTheFirst() {
        // HA still reports 49 a second after the first tap set 51; the second tap must go to 53.
        val l = limiter()
        val first = applied(Level(49, false), tapSend(TapKind.UP, Level(49, false), l, 0)!!)
        val base = tapBase(first, 0, 1_000) ?: Level(49, false)
        assertEquals(TapSend.Volume(49 + 2 * step), tapSend(TapKind.UP, base, l, 1_000))
    }

    @Test fun actionsRoundTrip() {
        for (k in TapKind.entries) assertEquals(k, TapKind.fromAction(k.action))
        assertNull(TapKind.fromAction("other"))
        assertNull(TapKind.fromAction(null))
    }

    @Test fun content() {
        val sb = Target("soundbar", "media_player.soundbar", "vol")
        assertEquals("+", tapContent(TapKind.UP, sb, null).text)
        assertEquals("vol", tapContent(TapKind.UP, sb, null).title)
        assertEquals("−", tapContent(TapKind.DOWN, sb, null).text)
        assertEquals("mute", tapContent(TapKind.MUTE, sb, Level(3, false)).text)
        assertEquals("unmute", tapContent(TapKind.MUTE, sb, Level(3, true)).text)
        assertNull(tapContent(TapKind.MUTE, sb, Level(3, true)).title)
        assertEquals("vol", tapContent(TapKind.MUTE, sb, Level(3, false)).title)
        assertEquals("Mute Soundbar", tapContent(TapKind.MUTE, sb, null).description)
    }

    @Test fun manifestDeclaresTheTapServicesAndAPrivateReceiver() {
        val m = java.io.File("src/main/AndroidManifest.xml").readText()
        for (s in listOf(".VolUpComplicationService", ".VolDownComplicationService", ".MuteComplicationService")) {
            assertEquals(s, true, m.contains("android:name=\"$s\""))
        }
        val receiver = Regex("""<receiver[^>]*VolumeTapReceiver[^>]*>""").find(m)?.value ?: ""
        assertEquals(receiver, true, receiver.contains("android:exported=\"false\""))
    }
}
