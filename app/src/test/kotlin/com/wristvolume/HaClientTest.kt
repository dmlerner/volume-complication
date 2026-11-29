package com.wristvolume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.net.ConnectException

class HaClientTest {
    private val lan = "http://192.168.0.10:8123"
    private val cloud = "https://example.ui.nabu.casa"
    private val bar = "media_player.soundbar"

    private class Fake(val handler: (method: String, url: String, body: String?) -> HttpResponse) : Transport {
        val calls = mutableListOf<String>()
        val bodies = mutableListOf<String?>()
        val timeouts = mutableListOf<Int>()
        override fun request(method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponse {
            assertEquals("tok", token)
            calls += "$method $url"
            bodies += body
            timeouts += connectTimeoutMs
            return handler(method, url, body)
        }
    }

    @Test fun getLevelReadsTheState() {
        val f = Fake { _, _, _ -> HttpResponse(200, """{"state":"playing","attributes":{"volume_level":0.49,"is_volume_muted":false}}""") }
        assertEquals(Level(49, false), HaClient(listOf(lan, cloud), "tok", f).getLevel(bar))
        assertEquals(listOf("GET $lan/api/states/$bar"), f.calls)
        assertEquals(listOf(1_500), f.timeouts)
    }

    @Test fun getLevelOfAnOfflineDeviceIsNull() {
        val f = Fake { _, _, _ -> HttpResponse(200, """{"state":"unavailable","attributes":{}}""") }
        assertNull(HaClient(listOf(lan), "tok", f).getLevel(bar))
    }

    @Test fun setVolumeSendsAFraction() {
        val f = Fake { _, _, _ -> HttpResponse(200, "[]") }
        val c = HaClient(listOf(lan), "tok", f)
        c.setVolume(bar, 49)
        c.setVolume(bar, 5)
        c.setVolume(bar, 250) // clamped
        c.setVolume(bar, -3)
        assertEquals(List(4) { "POST $lan/api/services/media_player/volume_set" }, f.calls)
        assertEquals(
            listOf(0.49, 0.05, 1.0, 0.0),
            f.bodies.map { org.json.JSONObject(it!!).getDouble("volume_level") },
        )
        assertEquals(bar, org.json.JSONObject(f.bodies[0]!!).getString("entity_id"))
    }

    @Test fun setMuteSendsABoolean() {
        val f = Fake { _, _, _ -> HttpResponse(200, "[]") }
        val c = HaClient(listOf(lan), "tok", f)
        c.setMute(bar, true)
        c.setMute(bar, false)
        assertEquals(List(2) { "POST $lan/api/services/media_player/volume_mute" }, f.calls)
        assertEquals(listOf(true, false), f.bodies.map { org.json.JSONObject(it!!).getBoolean("is_volume_muted") })
    }

    @Test fun fallsBackToCloudAndRemembersIt() {
        val f = Fake { _, url, _ -> if (url.startsWith(lan)) throw ConnectException("timeout") else HttpResponse(200, "{}") }
        val c = HaClient(listOf(lan, cloud), "tok", f)
        c.getLevel("a")
        assertEquals(1, c.preferred)
        c.getLevel("b")
        assertEquals(listOf("GET $lan/api/states/a", "GET $cloud/api/states/a", "GET $cloud/api/states/b"), f.calls)
        assertEquals(listOf(1_500, 6_000, 6_000), f.timeouts)
    }

    @Test fun startsFromASavedPreferredUrl() {
        val f = Fake { _, _, _ -> HttpResponse(200, "{}") }
        val c = HaClient(listOf(lan, cloud), "tok", f, initialPreferred = 1)
        c.getLevel("a")
        assertEquals(listOf("GET $cloud/api/states/a"), f.calls)
        assertEquals(0, HaClient(listOf(lan), "tok", f, initialPreferred = 7).preferred) // out of range -> first
    }

    @Test fun anHttpErrorIsNotRetriedOnAnotherUrl() {
        val f = Fake { _, _, _ -> HttpResponse(401, "nope") }
        val c = HaClient(listOf(lan, cloud), "tok", f)
        try {
            c.setVolume(bar, 10)
            fail()
        } catch (e: HaHttpException) {
            assertEquals(401, e.code)
        }
        assertEquals(1, f.calls.size)
    }

    @Test fun throwsWhenNothingIsReachable() {
        val f = Fake { _, _, _ -> throw ConnectException("down") }
        try {
            HaClient(listOf(lan, cloud), "tok", f).getLevel(bar)
            fail()
        } catch (e: java.io.IOException) {
        }
        assertEquals(2, f.calls.size)
    }

    private val fixture = javaClass.getResource("/targets.json")!!.readText()
    private val fallback = listOf(Target("soundbar", bar, "vol"))
    private val stateJson = """{"state":"paused","attributes":{"volume_level":0.47,"is_volume_muted":false}}"""

    @Test fun getTargetsPostsTheFixedTemplate() {
        val f = Fake { _, _, _ -> HttpResponse(200, fixture) }
        val l = HaClient(listOf(lan, cloud), "tok", f).getTargets(fallback)
        assertEquals(listOf("POST $lan/api/template"), f.calls)
        assertEquals(
            "{% from 'wrist_volume.jinja' import wrist_volume %}{{ wrist_volume() }}",
            org.json.JSONObject(f.bodies[0]!!).getString("template"),
        )
        assertEquals(listOf("soundbar", "desk"), l.targets.map { it.target.name })
        assertEquals(Level(16, false), l.targets[1].level)
    }

    @Test fun getTargetsFallsBackWhenTheTemplateFails() {
        for (reply in listOf(HttpResponse(400, """{"message":"TemplateNotFound"}"""), HttpResponse(200, "garbage"), HttpResponse(200, "{\"targets\":[]}"))) {
            val f = Fake { m, _, _ -> if (m == "POST") reply else HttpResponse(200, stateJson) }
            val l = HaClient(listOf(lan), "tok", f).getTargets(fallback + Target("desk", "media_player.desk"))
            assertEquals(listOf("POST $lan/api/template", "GET $lan/api/states/$bar"), f.calls)
            assertEquals(bar, l.default)
            assertEquals(listOf(Listed(fallback[0], Level(47, false)), Listed(Target("desk", "media_player.desk"), null)), l.targets)
        }
    }

    @Test fun getTargetsRetriesOnceWhenUnreachable() {
        var n = 0
        val f = Fake { _, url, _ ->
            if (url.startsWith(lan) || n++ == 0) throw ConnectException("down") else HttpResponse(200, fixture)
        }
        val l = HaClient(listOf(lan, cloud), "tok", f).getTargets(fallback)
        assertEquals(2, l.targets.size)
        assertEquals(List(2) { listOf("POST $lan/api/template", "POST $cloud/api/template") }.flatten(), f.calls)
    }

    @Test fun getTargetsThrowsWhenHaStaysUnreachable() {
        val f = Fake { _, _, _ -> throw ConnectException("down") }
        try {
            HaClient(listOf(lan, cloud), "tok", f).getTargets(fallback)
            fail()
        } catch (e: java.io.IOException) {
        }
        assertEquals(4, f.calls.size) // both URLs, twice; no fallback read without HA
    }

    @Test fun getTargetsWithABadTokenThrows() {
        val f = Fake { _, _, _ -> HttpResponse(401, "") }
        try {
            HaClient(listOf(lan), "tok", f).getTargets(fallback)
            fail()
        } catch (e: HaHttpException) {
            assertEquals(401, e.code) // the fallback read fails the same way
        }
    }

    @Test fun lanDetection() {
        assert(HaClient.isLan("http://192.168.0.10:8123"))
        assert(HaClient.isLan("http://172.20.0.1"))
        assert(!HaClient.isLan("https://x.ui.nabu.casa"))
    }

    @Test fun savedPreferenceIsByUrlAndExpires() {
        val urls = listOf("http://192.168.0.10:8123", "https://x.ui.nabu.casa")
        val t0 = 1_000_000L
        val cloud = "https://x.ui.nabu.casa"
        assertEquals(1, HaClient.initialIndex(urls, cloud, t0, t0 + 60_000))
        assertEquals(0, HaClient.initialIndex(urls, cloud, t0, t0 + HaClient.PREFERENCE_TTL_MS + 1))
        assertEquals(0, HaClient.initialIndex(urls, null, t0, t0))
        // URL list changed: the saved URL is looked up by value, never remapped by index.
        assertEquals(2, HaClient.initialIndex(listOf("http://a", "http://b", cloud), cloud, t0, t0))
        assertEquals(0, HaClient.initialIndex(listOf("http://a", "http://b"), cloud, t0, t0))
        assertEquals(0, HaClient.initialIndex(urls, cloud, t0 + 10, t0)) // clock went backwards
    }

    // todo daye: media buttons go through HA's script.wrist_media, which picks the device.
    @Test fun mediaCallsTheWristMediaScript() {
        val f = Fake { _, _, _ -> HttpResponse(200, "[]") }
        val c = HaClient(listOf(lan), "tok", f)
        c.media("play_pause")
        c.media("next", Budget.startingNow(5_000))
        assertEquals(List(2) { "POST $lan/api/services/script/wrist_media" }, f.calls)
        assertEquals(listOf("play_pause", "next"), f.bodies.map { org.json.JSONObject(it!!).getString("action") })
    }

    @Test fun getPlayerReadsLevelAndPlayingFromOneCall() {
        val f = Fake { _, _, _ -> HttpResponse(200, """{"state":"playing","attributes":{"volume_level":0.49,"is_volume_muted":false}}""") }
        val p = HaClient(listOf(lan), "tok", f).getPlayer(bar, Budget.startingNow(3_000))
        assertEquals(Player(Level(49, false), true), p)
        assertEquals(1, f.calls.size)
    }

    // todo e333: picture toggle returns the state after the call; music just starts the script.
    @Test fun pictureCallsWristPictureAndReadsTheState() {
        val f = Fake { _, _, _ -> HttpResponse(200, """{"changed_states":[],"service_response":{"picture":"off","power":"Active"}}""") }
        val c = HaClient(listOf(lan), "tok", f)
        assertEquals(TileLogic.Picture.OFF, c.picture(Budget.startingNow(5_000)))
        assertEquals(listOf("POST $lan/api/services/script/wrist_picture?return_response"), f.calls)
    }

    @Test fun pictureResponseWithoutAStateIsUnknown() {
        assertEquals(TileLogic.Picture.TV_OFF, parsePictureResponse("""{"service_response":{"picture":"tv_off"}}"""))
        assertEquals(TileLogic.Picture.UNKNOWN, parsePictureResponse("""{"changed_states":[]}"""))
        assertEquals(TileLogic.Picture.UNKNOWN, parsePictureResponse("not json"))
    }

    @Test fun musicCallsWristMusic() {
        val f = Fake { _, _, _ -> HttpResponse(200, "[]") }
        HaClient(listOf(lan), "tok", f).music()
        assertEquals(listOf("POST $lan/api/services/script/wrist_music"), f.calls)
    }
}
