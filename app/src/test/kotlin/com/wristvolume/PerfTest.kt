package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

class PerfTest {
    @Test fun bucketsSplitAtTheirUpperBounds() {
        assertEquals(0, PerfBook.bucketOf(0))
        assertEquals(0, PerfBook.bucketOf(49))
        assertEquals(1, PerfBook.bucketOf(50))
        assertEquals(6, PerfBook.bucketOf(4_999))
        assertEquals(7, PerfBook.bucketOf(5_000))
        assertEquals(7, PerfBook.bucketOf(60_000))
    }

    @Test fun recordCountsPerDayAndMetric() {
        val b = PerfBook()
        b.record("2026-11-25", "ha.set.lan.warm", 80, true)
        b.record("2026-11-25", "ha.set.lan.warm", 300, false)
        b.record("2026-11-26", "ha.set.lan.warm", 10, true)
        val s = b.get("2026-11-25", "ha.set.lan.warm")!!
        assertEquals(2, s.count)
        assertEquals(1, s.fail)
        assertEquals(380L, s.sumMs)
        assertEquals(300L, s.maxMs)
        assertEquals(listOf(0, 1, 0, 1, 0, 0, 0, 0), s.buckets)
        assertEquals(1, b.get("2026-11-26", "ha.set.lan.warm")!!.count)
        assertNull(b.get("2026-11-26", "tile.tap"))
    }

    @Test fun negativeTimesCountAsZero() {
        val b = PerfBook()
        b.record("d", "m", -5, true) // the clock moved back
        assertEquals(0L, b.get("d", "m")!!.sumMs)
    }

    @Test fun renderAndParseRoundTrip() {
        val b = PerfBook()
        b.record("2026-11-25", "tile.tap", 3, true)
        b.record("2026-11-25", "ha.get.nabu.cold", 2_400, true)
        b.record("2026-11-24", "tile.redraw", 900, false)
        val text = b.render()
        assertTrue(text.startsWith("#day\t"))
        assertEquals(text, PerfBook.parse(text).render())
        assertEquals(listOf("2026-11-24", "2026-11-25"), PerfBook.parse(text).dayKeys())
    }

    @Test fun parseSkipsBadLines() {
        val good = "2026-11-25\ttile.tap\t1\t0\t3\t3\t1,0,0,0,0,0,0,0"
        val text = listOf("#header", "", "garbage", "2026-11-25\tx\t1\t0\t3\t3\t1,0", "2026-11-25\ty\tnope\t0\t3\t3\t1,0,0,0,0,0,0,0", good)
            .joinToString("\n")
        val b = PerfBook.parse(text)
        assertEquals(1, b.get("2026-11-25", "tile.tap")!!.count)
        assertNull(b.get("2026-11-25", "x"))
        assertNull(b.get("2026-11-25", "y"))
    }

    @Test fun keepsOnlyTheNewestDays() {
        val b = PerfBook()
        for (d in 1..(PerfBook.KEEP_DAYS + 5)) b.record("2026-10-%02d".format(d), "tile.tap", 1, true)
        assertEquals(PerfBook.KEEP_DAYS, b.dayKeys().size)
        assertEquals("2026-10-06", b.dayKeys().first())
    }

    @Test fun warmthLastsUnderAMinuteAfterASuccess() {
        val w = Warmth()
        assertFalse(w.isWarm("u", 1_000))
        w.ok("u", 1_000)
        assertTrue(w.isWarm("u", 1_000 + Warmth.WARM_MS - 1))
        assertFalse(w.isWarm("u", 1_000 + Warmth.WARM_MS))
        assertFalse(w.isWarm("other", 1_001))
        w.failed("u")
        assertFalse(w.isWarm("u", 1_001))
    }

    @Test fun haMetricNamesTheCall() {
        assertEquals("ha.get.lan.cold", haMetric("GET", "/api/states/media_player.soundbar", lan = true, warm = false))
        assertEquals("ha.set.nabu.warm", haMetric("POST", "/api/services/media_player/volume_set", lan = false, warm = true))
        assertEquals("ha.mute.lan.warm", haMetric("POST", "/api/services/media_player/volume_mute", lan = true, warm = true))
        assertEquals("ha.targets.lan.cold", haMetric("POST", "/api/template", lan = true, warm = false))
        assertEquals("ha.other.lan.cold", haMetric("POST", "/api/services/script/x", lan = true, warm = false))
    }

    /** HaClient records each attempt: cold then warm on the LAN, and a failed LAN try then Nabu Casa. */
    @Test fun haClientRecordsEveryAttempt() {
        val lan = "http://192.168.0.10:8123"
        val cloud = "https://example.ui.nabu.casa"
        var now = 0L
        var lanUp = true
        val records = mutableListOf<Triple<String, Long, Boolean>>()
        val t = Transport { _, url, _, _, _, _ ->
            now += 100
            if (url.startsWith(lan) && !lanUp) throw ConnectException("no route")
            HttpResponse(200, "[]")
        }
        val c = HaClient(listOf(lan, cloud), "tok", t, perf = { m, ms, ok -> records += Triple(m, ms, ok) }, warmth = Warmth(), clock = { now })
        c.setVolume("media_player.soundbar", 50)
        c.setVolume("media_player.soundbar", 51)
        lanUp = false
        now += Warmth.WARM_MS // the LAN socket went cold
        c.setMute("media_player.soundbar", true)
        assertEquals(
            listOf(
                Triple("ha.set.lan.cold", 100L, true),
                Triple("ha.set.lan.warm", 100L, true),
                Triple("ha.mute.lan.cold", 100L, false),
                Triple("ha.mute.nabu.cold", 100L, true),
            ),
            records,
        )
    }

    @Test fun anHttpErrorIsRecordedAsAFailure() {
        val records = mutableListOf<Boolean>()
        val c = HaClient(listOf("http://192.168.0.10:8123"), "tok", { _, _, _, _, _, _ -> HttpResponse(401, "") },
            perf = { _, _, ok -> records += ok }, warmth = Warmth())
        try { c.setVolume("media_player.soundbar", 50) } catch (e: HaHttpException) {}
        assertEquals(listOf(false), records)
    }
}
