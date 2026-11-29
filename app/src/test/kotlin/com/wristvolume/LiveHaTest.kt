package com.wristvolume

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Live, read-then-no-op check against the real soundbar through the real HaClient. Runs only with
 * VOL_LIVE=1 (`VOL_LIVE=1 ./run test`); reads the token from ~/.config/volume-complication/ha_token.
 * It never changes the volume: the set writes back the level it just read.
 */
class LiveHaTest {
    @Test fun readThenNoOpSet() {
        assumeTrue(System.getenv("VOL_LIVE") == "1")
        val token = File(System.getProperty("user.home"), ".config/volume-complication/ha_token").readText().trim()
        val c = HaClient(listOf("http://192.168.0.10:8123"), token)
        val entity = "media_player.soundbar"
        val level = c.getLevel(entity) ?: error("soundbar offline or has no volume")
        println("LIVE read: $entity level=${level.percent} muted=${level.muted}")
        c.setVolume(entity, level.percent) // throws HaHttpException on anything but 2xx
        println("LIVE no-op volume_set(${level.percent}): HTTP 2xx")
        val after = c.getLevel(entity)
        println("LIVE after: $after")
        check(after?.percent == level.percent) { "level moved: $level -> $after" }
    }

    /** Read only: the target list from HA's wrist_volume() macro parses, and the soundbar is in it. */
    @Test fun targetListFromHa() {
        assumeTrue(System.getenv("VOL_LIVE") == "1")
        val token = File(System.getProperty("user.home"), ".config/volume-complication/ha_token").readText().trim()
        val c = HaClient(listOf("http://192.168.0.10:8123"), token)
        val l = c.getTargets(listOf(Target("fallback", "media_player.fallback_marker")))
        println("LIVE targets: default=${l.default} " + l.targets.joinToString { "${it.target.name}/${it.target.short}=${it.level}" })
        check(l.targets.first().target.entity == "media_player.soundbar") { "not from the macro (fallback used?): $l" }
    }
}
