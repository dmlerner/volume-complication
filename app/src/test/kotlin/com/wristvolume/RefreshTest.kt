package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

class RefreshTest {
    private val lan = "http://192.168.0.10:8123"
    private val cloud = "https://example.ui.nabu.casa"
    private val bar = "media_player.soundbar"
    private val state = """{"state":"idle","attributes":{"volume_level":0.31,"is_volume_muted":false}}"""

    /** A clock the fake transport moves forward, as a timed-out connect would. */
    private class Clock(var now: Long = 1_000_000L) : () -> Long {
        override fun invoke() = now
    }

    private class Fake(val clock: Clock, val handler: (url: String, t: Timeouts) -> HttpResponse) : Transport {
        val seen = mutableListOf<Pair<String, Timeouts>>()
        override fun request(method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponse {
            val t = Timeouts(connectTimeoutMs, readTimeoutMs)
            seen += url.substringBefore("/api") to t
            return handler(url, t)
        }
    }

    @Test fun budgetGivesTheLanItsUsualConnectAndTheRestToTheRead() {
        val c = Clock()
        assertEquals(Timeouts(1_500, 2_500), Budget(4_000, c.now, c).next(lan = true))
    }

    @Test fun budgetCutsNabuCasaToWhatIsLeft() {
        val c = Clock()
        val b = Budget(4_000, c.now, c)
        c.now += 1_500 // the LAN connect timed out
        val t = b.next(lan = false)!!
        assertEquals(2_500, t.connectMs + t.readMs)
        assertEquals(Timeouts(1_667, 833), t)
    }

    @Test fun budgetNeverGivesAZeroTimeoutAndStopsWhenTooLittleIsLeft() {
        val c = Clock()
        val b = Budget(4_000, c.now, c)
        c.now += 4_000 - Budget.MIN_ATTEMPT_MS
        val t = b.next(lan = false)!!
        assertTrue(t.connectMs > 0 && t.readMs >= Budget.MIN_READ_MS)
        c.now += 1
        assertNull(b.next(lan = false))
    }

    @Test fun budgetedReadFallsBackToNabuCasaWhenTimeIsLeft() {
        val c = Clock()
        val f = Fake(c) { url, t ->
            if (url.startsWith(lan)) { c.now += t.connectMs; throw ConnectException("timeout") }
            HttpResponse(200, state)
        }
        val client = HaClient(listOf(lan, cloud), "tok", f)
        assertEquals(Level(31, false), client.getLevel(bar, Budget(4_000, c.now, c)))
        assertEquals(listOf(lan, cloud), f.seen.map { it.first })
        assertEquals(cloud, client.preferredUrl)
    }

    @Test fun budgetedReadSkipsNabuCasaWhenTheLanAteTheBudget() {
        val c = Clock()
        val f = Fake(c) { url, t ->
            c.now += t.connectMs + t.readMs // connected, then the read hung
            throw IOException("read timed out at $url")
        }
        try {
            HaClient(listOf(lan, cloud), "tok", f).getLevel(bar, Budget(4_000, c.now, c))
            fail("expected IOException")
        } catch (e: IOException) {
            // expected: the LAN used all 4 s
        }
        assertEquals(listOf(lan), f.seen.map { it.first })
    }

    @Test fun budgetedReadThrowsWithoutCallingWhenAlreadyOutOfTime() {
        val c = Clock()
        val f = Fake(c) { _, _ -> HttpResponse(200, state) }
        val b = Budget(4_000, c.now, c)
        c.now += 3_500
        try {
            HaClient(listOf(lan, cloud), "tok", f).getLevel(bar, b)
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("out of time", e.message)
        }
        assertTrue(f.seen.isEmpty())
    }

    @Test fun unbudgetedCallsKeepTheirUsualTimeouts() {
        val c = Clock()
        val f = Fake(c) { url, _ -> if (url.startsWith(lan)) throw ConnectException("x") else HttpResponse(200, state) }
        HaClient(listOf(lan, cloud), "tok", f).getLevel(bar)
        assertEquals(listOf(Timeouts(1_500, 4_000), Timeouts(6_000, 8_000)), f.seen.map { it.second })
    }

    @Test fun readIsDueOnlyWhenTheStoredLevelIsAMinuteOld() {
        val r = FreshRead()
        val now = 10_000_000L
        assertTrue("never read", r.due(0L, now))
        assertFalse("the screen just wrote it", r.due(now - 59_999, now))
        assertTrue(r.due(now - 60_000, now))
        assertTrue("saved in the future (clock moved back)", r.due(now + 5_000, now))
    }

    @Test fun onlyOneReadAtATime() {
        val r = FreshRead()
        assertTrue(r.tryStart())
        assertFalse(r.tryStart())
        r.finish()
        assertTrue(r.tryStart())
    }

    @Test fun periodIsTenMinutesAndTheBudgetFitsIt() {
        assertEquals(600, Tunables.COMPLICATION_PERIOD_S)
        assertTrue(Tunables.FRESH_BUDGET_MS < Tunables.FRESH_SKIP_MS)
    }

    @Test fun manifestPeriodMatchesTunables() {
        val manifest = java.io.File("src/main/AndroidManifest.xml").readText()
        val m = Regex("""UPDATE_PERIOD_SECONDS"\s+android:value="(\d+)"""").find(manifest)
        assertEquals(Tunables.COMPLICATION_PERIOD_S.toString(), m?.groupValues?.get(1))
    }
}
