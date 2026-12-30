package com.kilon.agentvscreen.live.rtc

import com.kilon.agentvscreen.live.Live

/** For the log: what the line to the other side did to the pictures during a session, from WebRTC's own counters, once a second. */
internal class LineLog {
    /** One reading. Counters go on from the connection's beginning. */
    class Reading(val rttMs: Int?, val lineBps: Long?, val lost: Double?, val bytes: Long, val packets: Long, val waitedS: Double, val frames: Long, val qp: Long, val encodedS: Double)

    private val rtt = ArrayList<Long>()
    private val waited = ArrayList<Long>()
    private val line = ArrayList<Long>()
    private var lost = 0.0
    private var readings = 0
    private var first: Reading? = null
    private var last: Reading? = null

    @Synchronized fun add(r: Reading) {
        val before = last?.takeIf { it.packets <= r.packets && it.frames <= r.frames }
        r.rttMs?.let { rtt += it.toLong() }
        r.lineBps?.let { line += it / 1000 }
        r.lost?.let { lost += it; readings++ }
        if (before != null && r.packets > before.packets) waited += ((r.waitedS - before.waitedS) * 1000 / (r.packets - before.packets)).toLong()
        if (first == null) first = r
        last = r
    }

    /** Half of them are below the first number, nine of ten below the second; of the line, one of ten is below the second. */
    @Synchronized override fun toString(): String {
        val a = first; val b = last
        if (a == null || b == null || b.frames <= a.frames) return "line not measured"
        val n = b.frames - a.frames
        val slow = line.sorted().let { if (it.isEmpty()) "-" else "${it[it.size / 2]}/${it[it.size / 10]}" }
        return "rtt ${Live.spread(rtt)} ms, line $slow kbit/s, pictures waited ${Live.spread(waited)} ms for it, " +
            "${"%.1f".format(java.util.Locale.ROOT, if (readings == 0) 0.0 else lost * 100 / readings)}% lost, ${(b.bytes - a.bytes) / n} bytes each, qp ${(b.qp - a.qp) / n}, encoded in ${((b.encodedS - a.encodedS) * 1000 / n).toInt()} ms"
    }
}
