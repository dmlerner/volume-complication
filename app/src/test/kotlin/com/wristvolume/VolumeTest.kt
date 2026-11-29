package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VolumeTest {
    private fun state(state: String, attrs: String) = """{"entity_id":"media_player.soundbar","state":"$state","attributes":$attrs}"""

    @Test fun parsesNormalLevel() {
        assertEquals(Level(49, false), parseLevel(state("playing", """{"volume_level":0.49,"is_volume_muted":false}""")))
    }

    @Test fun roundsFloatNoise() {
        assertEquals(Level(29, false), parseLevel(state("idle", """{"volume_level":0.29000000000000004}""")))
        assertEquals(Level(58, false), parseLevel(state("idle", """{"volume_level":0.58}""")))
        assertEquals(Level(0, false), parseLevel(state("idle", """{"volume_level":0.0}""")))
        assertEquals(Level(100, false), parseLevel(state("idle", """{"volume_level":1.0}""")))
    }

    @Test fun parsesMuted() {
        assertEquals(Level(30, true), parseLevel(state("paused", """{"volume_level":0.3,"is_volume_muted":true}""")))
    }

    @Test fun offlineIsNull() {
        assertNull(parseLevel(state("unavailable", """{}""")))
        assertNull(parseLevel(state("unknown", """{"volume_level":0.5}""")))
        assertNull(parseLevel(state("off", """{"volume_level":null}""")))
        assertNull(parseLevel(state("off", """{}""")))
        assertNull(parseLevel("""{"state":"idle"}"""))
        assertNull(parseLevel("not json"))
        assertNull(parseLevel(""))
    }

    @Test fun clampsToRange() {
        assertEquals(0, step(3, -10))
        assertEquals(100, step(95, 10))
        assertEquals(50, step(48, 2))
        assertEquals(80, step(79, 5, max = 80))
        assertEquals(10, step(10, 0))
    }

    @Test fun crownKeepsTheRemainder() {
        val c = CrownAccumulator(10f)
        assertEquals(0, c.add(4f))
        assertEquals(0, c.add(4f))
        assertEquals(1, c.add(4f)) // 12 px -> 1 point, 2 left
        assertEquals(2, c.add(18f)) // 20 px -> 2 points, 0 left
        assertEquals(0, c.add(9.9f))
    }

    @Test fun crownGoesBothWaysAndTruncatesTowardZero() {
        val c = CrownAccumulator(10f)
        assertEquals(0, c.add(-4f))
        assertEquals(-1, c.add(-8f)) // -12 -> -1, -2 left
        assertEquals(0, c.add(5f)) // -2 + 5 = 3
        assertEquals(3, c.add(27f))
        c.add(7f)
        c.reset()
        assertEquals(0, c.add(5f))
    }

    @Test fun crownRejectsBadScale() {
        try {
            CrownAccumulator(0f)
            fail()
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test fun upLimiterCapsRiseWithinASecond() {
        val l = UpLimiter(15)
        assertEquals(10, l.allow(10, 0))
        assertEquals(5, l.allow(10, 300)) // only 5 of room left
        assertEquals(0, l.allow(4, 600))
        assertEquals(-20, l.allow(-20, 700)) // down is never limited
        assertEquals(10, l.allow(10, 1_000)) // the first 10 aged out
        assertEquals(0, l.allow(20, 1_100)) // 5 (t=300) + 10 (t=1000) still count
        assertEquals(5, l.allow(20, 1_300)) // t=300 aged out, 10 left
        assertEquals(15, l.allow(30, 2_500)) // everything aged out
    }

    @Test fun targetListParses() {
        assertEquals(listOf(Target("soundbar", "media_player.soundbar")), Target.parseList("soundbar=media_player.soundbar"))
        assertEquals(
            listOf(Target("a", "media_player.a"), Target("b b", "media_player.b")),
            Target.parseList(" a = media_player.a , b b=media_player.b ,"),
        )
        try {
            Target.parseList("nonsense")
            fail()
        } catch (e: IllegalArgumentException) {
        }
    }

    @Test fun targetListTakesAnOptionalShortLabel() {
        assertEquals(listOf(Target("soundbar", "media_player.soundbar", "vol")), Target.parseList("soundbar/vol=media_player.soundbar"))
        assertEquals("sound", Target.parseList("soundbar=media_player.soundbar").single().short)
        assertEquals("abcde", Target.parseList("x/abcdefgh=media_player.x").single().short)
    }

    private fun fixture(): String = javaClass.getResource("/targets.json")!!.readText()

    @Test fun parseTargetsReadsTheMacroOutput() {
        val l = parseTargets(fixture())!!
        assertEquals("media_player.soundbar", l.default)
        assertEquals(0, l.defaultIndex)
        assertEquals(
            listOf(
                Listed(Target("soundbar", "media_player.soundbar", "vol"), Level(49, false), false),
                Listed(Target("desk", "media_player.lg_webos_tv_oled48c1pub", "desk"), Level(16, false), false),
            ),
            l.targets,
        )
        assertEquals(1, l.indexOf("media_player.lg_webos_tv_oled48c1pub"))
        assertEquals(-1, l.indexOf("media_player.nope"))
        assertEquals(-1, l.indexOf(null))
    }

    @Test fun parseTargetsHandlesNullLevelsPlayingAndOddEntries() {
        val l = parseTargets(
            """{"default":"media_player.b","targets":[
                {"entity":"media_player.a","name":"a","short":"aaaaaaa","level":null,"muted":null,"playing":false},
                {"name":"no entity"},
                {"entity":"light.x","name":"not a player"},
                {"entity":"media_player.b","level":30,"muted":true,"playing":true}]}""",
        )!!
        assertEquals(listOf("media_player.a", "media_player.b"), l.targets.map { it.target.entity })
        assertEquals("aaaaa", l.targets[0].target.short)
        assertNull(l.targets[0].level)
        assertEquals(Target("b", "media_player.b", "b"), l.targets[1].target)
        assertEquals(Level(30, true), l.targets[1].level)
        assertTrue(l.targets[1].playing)
        assertEquals(1, l.defaultIndex)
    }

    @Test fun parseTargetsDefaultNotListedFallsToTheFirst() {
        val l = parseTargets("""{"default":"media_player.gone","targets":[{"entity":"media_player.a","level":5}]}""")!!
        assertEquals(0, l.defaultIndex)
        assertEquals("media_player.a", parseTargets("""{"targets":[{"entity":"media_player.a"}]}""")!!.default)
    }

    @Test fun parseTargetsRejectsBrokenJson() {
        assertNull(parseTargets(""))
        assertNull(parseTargets("not json"))
        assertNull(parseTargets("""{"default":"media_player.soundbar"}"""))
        assertNull(parseTargets("""{"default":"media_player.soundbar","targets":[]}"""))
        assertNull(parseTargets("""{"targets":[{"entity":"switch.x"}]}"""))
        assertNull(parseTargets(fixture().dropLast(5)))
    }

    @Test fun parsesPlaying() {
        assertEquals(true, parsePlaying(state("playing", "{}")))
        assertEquals(false, parsePlaying(state("paused", """{"volume_level":0.4}""")))
        assertEquals(false, parsePlaying(state("unavailable", "{}")))
        assertNull(parsePlaying("not json"))
        assertNull(parsePlaying("{}"))
    }
}
