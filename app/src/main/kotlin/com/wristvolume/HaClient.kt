package com.wristvolume

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One HTTP response. */
data class HttpResponse(val code: Int, val body: String)

/** The network, behind an interface so tests can fake it. */
fun interface Transport {
    @Throws(IOException::class)
    fun request(method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int): HttpResponse
}

/** HA answered, but not with success. Not retried on another URL (it is the same HA). */
class HaHttpException(val code: Int, message: String) : IOException(message)

/**
 * Minimal Home Assistant REST client for media_player volume. Tries each base URL in turn (LAN
 * first, then Nabu Casa), starting with the one that answered last time ([preferred]), so away from
 * home a call pays the LAN timeout once. [initialPreferred] lets a cold start resume from a saved index.
 */
class HaClient(
    private val baseUrls: List<String>,
    private val token: String,
    private val transport: Transport = UrlConnectionTransport,
    initialPreferred: Int = 0,
    /** Gets one record per attempt (`ha.<op>.<lan|nabu>.<warm|cold>`, ms, ok): the on-watch perf log, todo 6sg2. */
    private val perf: PerfSink = PerfSink.NONE,
    private val warmth: Warmth = Warmth.PROCESS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(baseUrls.isNotEmpty()) { "no Home Assistant URLs" }
    }

    @Volatile
    var preferred: Int = initialPreferred.takeIf { it in baseUrls.indices } ?: 0
        private set

    /** Current level of [entity], or null if it is offline or reports no volume. Throws IOException if HA is unreachable. */
    fun getLevel(entity: String): Level? = parseLevel(call("GET", "/api/states/$entity", null))

    /** [getLevel] within [budget]: each URL's timeouts are cut to what is left, and a URL is skipped once too little is. */
    fun getLevel(entity: String, budget: Budget): Level? = parseLevel(call("GET", "/api/states/$entity", null, budget))

    /** Level and playing state of [entity] from one read within [budget] (the tile, todo daye). */
    fun getPlayer(entity: String, budget: Budget): Player =
        call("GET", "/api/states/$entity", null, budget).let { Player(parseLevel(it), parsePlaying(it)) }

    /**
     * A media button (todo daye): HA's `script.wrist_media` with [action] (play_pause, next, previous) sends it to
     * whatever plays through the soundbar (the 77" on HDMI, else the WiiM). The routing lives in HA, not here.
     */
    fun media(action: String, budget: Budget? = null) {
        call("POST", "/api/services/script/wrist_media", """{"action":"$action"}""", budget)
    }

    /**
     * The picture button (todo e333): HA's `script.wrist_picture` toggles the 77"'s screen and answers with the
     * state after the call (`on`, `off`, or `tv_off` when the TV itself is off; anything else = UNKNOWN).
     */
    fun picture(budget: Budget? = null): TileLogic.Picture =
        call("POST", "/api/services/script/wrist_picture?return_response", "{}", budget).let { parsePictureResponse(it) }

    /** The music button (todo e333): HA's `script.wrist_music` starts My Supermix on the soundbar with the TV off; returns at once. */
    fun music(budget: Budget? = null) {
        call("POST", "/api/services/script/wrist_music", "{}", budget)
    }

    /**
     * The picker's targets with their levels, from HA's `wrist_volume()` macro (one `POST /api/template`).
     * If HA answers but the template fails (missing file: HTTP 400) or its JSON is unreadable, falls
     * back to [fallback] (BuildConfig.TARGETS) with the first one's level read by `GET /api/states`.
     * If HA can't be reached, the template call is tried once more (a Nabu Casa connect fails now and
     * then), then the IOException is thrown: there is nothing to fall back to without HA.
     */
    fun getTargets(fallback: List<Target>): TargetList {
        require(fallback.isNotEmpty()) { "no fallback targets" }
        val body = """{"template":${org.json.JSONObject.quote(TARGETS_TEMPLATE)}}"""
        val reply = try {
            call("POST", "/api/template", body)
        } catch (e: HaHttpException) {
            null
        } catch (e: IOException) {
            try { call("POST", "/api/template", body) } catch (e2: HaHttpException) { null }
        }
        reply?.let(::parseTargets)?.let { return it }
        val first = fallback.first()
        val level = getLevel(first.entity)
        return TargetList(first.entity, listOf(Listed(first, level)) + fallback.drop(1).map { Listed(it, null) })
    }

    /** Sets the volume to [percent] (0..100, clamped); within [budget] if given (the tap complications). */
    fun setVolume(entity: String, percent: Int, budget: Budget? = null) {
        val level = percent.coerceIn(0, MAX_LEVEL)
        // Two decimals, locale independent: 0.49, not 0,49 or 0.49000000000000005.
        val v = String.format(java.util.Locale.ROOT, "%.2f", level / 100.0)
        call("POST", "/api/services/media_player/volume_set", """{"entity_id":"$entity","volume_level":$v}""", budget)
    }

    fun setMute(entity: String, muted: Boolean, budget: Budget? = null) {
        call("POST", "/api/services/media_player/volume_mute", """{"entity_id":"$entity","is_volume_muted":$muted}""", budget)
    }

    private fun call(method: String, path: String, body: String?, budget: Budget? = null): String {
        var last: IOException? = null
        for (i in order()) {
            val base = baseUrls[i].trimEnd('/')
            val lan = isLan(base)
            val t = if (budget == null) usualTimeouts(lan) else budget.next(lan) ?: break
            val start = clock()
            val metric = haMetric(method, path, lan, warmth.isWarm(base, start))
            val resp = try {
                transport.request(method, base + path, token, body, t.connectMs, t.readMs)
            } catch (e: IOException) {
                warmth.failed(base)
                perf.record(metric, clock() - start, false)
                last = e
                continue
            }
            val end = clock()
            warmth.ok(base, end) // an HTTP error still leaves the socket open
            perf.record(metric, end - start, resp.code in 200..299)
            preferred = i
            if (resp.code !in 200..299) throw HaHttpException(resp.code, "HA HTTP ${resp.code}")
            return resp.body
        }
        throw last ?: IOException(if (budget != null) "out of time" else "unreachable")
    }

    private fun order(): List<Int> = listOf(preferred) + baseUrls.indices.filter { it != preferred }

    /** The URL that answered last, for saving. */
    val preferredUrl: String get() = baseUrls[preferred]

    companion object {
        /** A saved preference older than this is ignored, so a start at home tries the LAN first again. */
        const val PREFERENCE_TTL_MS = 5 * 60_000L

        /** Timeouts of one attempt without a budget: a LAN host fails fast, Nabu Casa gets longer. */
        fun usualTimeouts(lan: Boolean): Timeouts = if (lan) Timeouts(1_500, 4_000) else Timeouts(6_000, 8_000)

        /** Renders the target list in HA (macro in /config/custom_templates/wrist_volume.jinja, docs/plan.md 10.3). */
        const val TARGETS_TEMPLATE = "{% from 'wrist_volume.jinja' import wrist_volume %}{{ wrist_volume() }}"

        /** Index in [urls] of a saved preferred URL, or 0 if it is unknown, not in the list, or expired. */
        fun initialIndex(urls: List<String>, savedUrl: String?, savedAtMs: Long, nowMs: Long): Int {
            if (savedUrl == null || nowMs - savedAtMs !in 0..PREFERENCE_TTL_MS) return 0
            return urls.indexOf(savedUrl).takeIf { it >= 0 } ?: 0
        }

        fun isLan(url: String): Boolean {
            val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
            return host.startsWith("192.168.") || host.startsWith("10.") || host == "localhost" ||
                host.startsWith("127.") || host.matches(Regex("""172\.(1[6-9]|2\d|3[01])\..*"""))
        }
    }
}

object UrlConnectionTransport : Transport {
    override fun request(
        method: String, url: String, token: String, body: String?, connectTimeoutMs: Int, readTimeoutMs: Int,
    ): HttpResponse {
        val c = URL(url).openConnection() as HttpURLConnection
        // No disconnect() after a good answer: it closes the socket, so every call paid a new TCP (and, to
        // Nabu Casa, TLS) handshake. Reading the body to the end and closing the stream hands the socket back
        // to Android's pool for the next call (todo rdtx, docs/latency.md). A failed call drops its socket.
        var ok = false
        try {
            c.requestMethod = method
            c.connectTimeout = connectTimeoutMs
            c.readTimeout = readTimeoutMs
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Content-Type", "application/json")
            if (body != null) {
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
            ok = true
            return HttpResponse(code, text)
        } finally {
            if (!ok) c.disconnect()
        }
    }
}
