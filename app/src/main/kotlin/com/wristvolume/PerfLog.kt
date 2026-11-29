package com.wristvolume

import android.content.Context
import android.util.Log
import java.io.File
import java.time.LocalDate

/**
 * Where code reports one timed event: [metric] (dot-separated, e.g. `ha.set.lan.warm`, `tile.request`),
 * how long it took and whether it worked. [NONE] for tests and code that doesn't measure.
 */
fun interface PerfSink {
    fun record(metric: String, ms: Long, ok: Boolean)

    companion object {
        val NONE = PerfSink { _, _, _ -> }
    }
}

/** One metric's counters for one day: calls, failures, total and max ms, and a count per [PerfBook.BUCKETS_MS] bucket. */
data class PerfStat(val count: Int, val fail: Int, val sumMs: Long, val maxMs: Long, val buckets: List<Int>) {
    fun add(ms: Long, ok: Boolean): PerfStat {
        val b = buckets.toMutableList()
        b[PerfBook.bucketOf(ms)]++
        return PerfStat(count + 1, fail + if (ok) 0 else 1, sumMs + ms, maxOf(maxMs, ms), b)
    }

    companion object {
        val EMPTY = PerfStat(0, 0, 0, 0, List(PerfBook.BUCKETS_MS.size + 1) { 0 })
    }
}

/**
 * Daily counters per metric, kept for [KEEP_DAYS] days. Stored as TSV so adb + a script read it as is:
 * `day  metric  count  fail  sum_ms  max_ms  b0,b1,...` (bucket i counts ms < BUCKETS_MS[i]; the last, the rest).
 * Pure: the Android side ([PerfLog]) does the file IO. tools/perf.py reads the same format.
 */
class PerfBook(private val days: MutableMap<String, MutableMap<String, PerfStat>> = sortedMapOf()) {

    fun record(day: String, metric: String, ms: Long, ok: Boolean) {
        val m = days.getOrPut(day) { sortedMapOf() }
        m[metric] = (m[metric] ?: PerfStat.EMPTY).add(ms.coerceAtLeast(0), ok)
        while (days.size > KEEP_DAYS) days.remove(days.keys.minOrNull())
    }

    fun get(day: String, metric: String): PerfStat? = days[day]?.get(metric)

    fun dayKeys(): List<String> = days.keys.sorted()

    fun render(): String = buildString {
        append(HEADER).append('\n')
        for (d in days.keys.sorted()) for ((metric, s) in days.getValue(d).toSortedMap()) {
            append(d).append('\t').append(metric).append('\t').append(s.count).append('\t').append(s.fail).append('\t')
                .append(s.sumMs).append('\t').append(s.maxMs).append('\t').append(s.buckets.joinToString(",")).append('\n')
        }
    }

    companion object {
        const val KEEP_DAYS = 30
        /** Bucket upper bounds in ms: a tap answer is ~0, a warm LAN call ~100, Nabu Casa cold seconds. */
        val BUCKETS_MS = listOf(50L, 100L, 250L, 500L, 1_000L, 2_000L, 5_000L)
        const val HEADER = "#day\tmetric\tcount\tfail\tsum_ms\tmax_ms\tbuckets_lt_50,100,250,500,1000,2000,5000,rest"

        fun bucketOf(ms: Long): Int = BUCKETS_MS.indexOfFirst { ms < it }.let { if (it < 0) BUCKETS_MS.size else it }

        /** Reads [render]'s output; bad lines (or a different bucket count) are skipped, never thrown. */
        fun parse(text: String): PerfBook {
            val days = sortedMapOf<String, MutableMap<String, PerfStat>>()
            for (line in text.lineSequence()) {
                if (line.isBlank() || line.startsWith("#")) continue
                val f = line.split('\t')
                if (f.size != 7) continue
                val buckets = f[6].split(',').map { it.toIntOrNull() ?: -1 }
                if (buckets.size != BUCKETS_MS.size + 1 || buckets.any { it < 0 }) continue
                val stat = PerfStat(
                    f[2].toIntOrNull() ?: continue, f[3].toIntOrNull() ?: continue,
                    f[4].toLongOrNull() ?: continue, f[5].toLongOrNull() ?: continue, buckets,
                )
                days.getOrPut(f[0]) { sortedMapOf() }[f[1]] = stat
            }
            return PerfBook(days)
        }
    }
}

/**
 * Guesses whether an HA call reuses a pooled socket: one to the same base URL worked less than
 * [WARM_MS] ago in this process. HttpURLConnection does not say if it reused one; HA's web server
 * (aiohttp) drops an idle keep-alive connection after about 75 s, so 60 s is the safe side. A guess,
 * good enough to split warm from cold timings (todo 6sg2, docs/latency.md).
 */
class Warmth(private val okAt: MutableMap<String, Long> = HashMap()) {
    @Synchronized fun isWarm(base: String, nowMs: Long): Boolean = okAt[base]?.let { nowMs - it in 0 until WARM_MS } ?: false
    @Synchronized fun ok(base: String, nowMs: Long) { okAt[base] = nowMs }
    @Synchronized fun failed(base: String) { okAt.remove(base) }

    companion object {
        const val WARM_MS = 60_000L
        /** One per process: every HaClient shares the same socket pool. */
        val PROCESS = Warmth()
    }
}

/** Names an HA call for the perf log: `ha.<op>.<lan|nabu>.<warm|cold>`. */
fun haMetric(method: String, path: String, lan: Boolean, warm: Boolean): String {
    val op = when {
        path.endsWith("/volume_set") -> "set"
        path.endsWith("/volume_mute") -> "mute"
        path.startsWith("/api/template") -> "targets"
        method == "GET" && path.startsWith("/api/states") -> "get"
        else -> "other"
    }
    return "ha.$op.${if (lan) "lan" else "nabu"}.${if (warm) "warm" else "cold"}"
}

/**
 * The on-watch perf log: daily counters (`perf/days.tsv`) and the last [RING] events (`perf/events.tsv`,
 * `epoch_ms  metric  ms  ok`), in the app's external files dir so `adb pull
 * /sdcard/Android/data/com.wristvolume/files/perf/` reads them from a release (non-debuggable) build.
 * tools/perf.py pulls and summarises. One instance per process; writes are small and synchronous.
 */
class PerfLog private constructor(private val dir: File) : PerfSink {
    private val daysFile = File(dir, "days.tsv")
    private val eventsFile = File(dir, "events.tsv")
    private var book: PerfBook? = null

    @Synchronized
    override fun record(metric: String, ms: Long, ok: Boolean) {
        try {
            dir.mkdirs()
            val b = book ?: (if (daysFile.exists()) PerfBook.parse(daysFile.readText()) else PerfBook()).also { book = it }
            val now = System.currentTimeMillis()
            b.record(LocalDate.now().toString(), metric, ms, ok)
            writeAtomic(daysFile, b.render())
            val line = "$now\t$metric\t$ms\t${if (ok) 1 else 0}"
            eventsFile.appendText(line + "\n")
            // Trim only now and then, so most events cost one append.
            if (eventsFile.length() > RING * 60L) {
                writeAtomic(eventsFile, eventsFile.readLines().takeLast(RING).joinToString("\n", postfix = "\n"))
            }
        } catch (e: Exception) {
            Log.i("WristVolume", "perf log failed: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** Runs [block], records its time under [metric] (ok unless it throws), and returns its result. */
    inline fun <T> timed(metric: String, block: () -> T): T {
        val start = System.currentTimeMillis()
        var ok = false
        try {
            return block().also { ok = true }
        } finally {
            record(metric, System.currentTimeMillis() - start, ok)
        }
    }

    private fun writeAtomic(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) { f.writeText(text); tmp.delete() }
    }

    companion object {
        const val RING = 500

        @Volatile private var instance: PerfLog? = null

        fun get(context: Context): PerfLog = instance ?: synchronized(this) {
            instance ?: PerfLog(File(context.applicationContext.getExternalFilesDir(null) ?: context.applicationContext.filesDir, "perf"))
                .also { instance = it }
        }
    }
}
