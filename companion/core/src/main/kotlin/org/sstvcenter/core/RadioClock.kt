/*
 * How wrong the radio's clock is, measured on reception (RadioClock) and while transmitting (TxClock).
 * Without it the pictures sent would be slanted. See docs/HOW_IT_WORKS.md, "The clock".
 */
package org.sstvcenter.core

import kotlin.math.abs
import kotlin.math.roundToLong

/** The drift between a count of the radio's time and this computer's. */
class Drift(private val enough: Int) {
    private var t0 = 0L; private var first = true
    private var window = -1L; private var best = 0.0; private var bestAt = 0.0
    private val points = ArrayDeque<DoubleArray>()          // time, least delay in that second: USB only ever adds some
    /** Parts per million, above 0: the radio is fast. null: not known yet. */
    @Volatile var ppm: Double? = null; private set
    /** Whole seconds measured. */
    val size get() = points.size
    /** The delay of the last seconds, s. */
    val recent get() = points.takeLast(3).minOfOrNull { it[1] } ?: 0.0
    /** The delay at the very start: from the first seconds, by the drift, as a single report may have come late. */
    val base get() = points.take(8).minOfOrNull { it[1] + (ppm ?: 0.0) / 1e6 * it[0] } ?: 0.0

    fun reset() { first = true; points.clear(); ppm = null }
    /** What the radio did after [radioS] seconds of its own time was seen at [now] ns. */
    fun add(radioS: Double, now: Long) {
        if (first) { first = false; t0 = now; window = 0; best = 1e9 }
        val t = (now - t0) / 1e9; val late = t - radioS
        val s = t.toLong()
        if (s <= window) { if (late < best) { best = late; bestAt = t }; return }
        points += doubleArrayOf(bestAt, best); if (points.size > 120) points.removeFirst()
        window = s; best = late; bestAt = t
        if (points.size >= enough) ppm = (-slope() * 1e6).takeIf { abs(it) < LIMIT }
    }
    /** The median of the slopes between points far apart: a second in which the computer was busy does no harm. */
    private fun slope(): Double {
        val half = points.size / 2; val l = ArrayList<Double>()
        for (i in points.indices) for (j in i + half until points.size) l += (points[j][1] - points[i][1]) / (points[j][0] - points[i][0])
        l.sort(); return l[l.size / 2]
    }
    companion object { const val LIMIT = 30_000.0 }
}

/**
 * How fast the radio's clock runs against this computer's, from the numbers of the audio samples it sends.
 * The tones of a transmission are timed by the same clock.
 */
class RadioClock {
    private var last = -1
    private var n = 0L                    // samples since the start
    private var t0 = 0L
    private var late = 0.0                // of the previous frame, s
    private val drift = Drift(15)
    val ppm get() = drift.ppm

    @Synchronized fun reset() { last = -1; drift.reset() }

    /** A frame that starts with sample [idx] (mod 65536) came at [now] ns. [fresh]: does not follow the previous one. */
    @Synchronized fun add(idx: Int, fresh: Boolean, now: Long) {
        if (last >= 0) {
            val step = (idx - last) and 0xFFFF
            val d = (now - t0) / 1e9 - (n + step) / RATE
            // a lost stretch keeps the count, a restarted stream does not
            if (fresh && abs(d - late) > .03) last = -1 else { n += step; late = d }
        }
        if (last < 0) { n = 0; t0 = now; late = 0.0; drift.reset() }
        last = idx
        drift.add(n / RATE, now)
    }
    private companion object { const val RATE = 9600.0 }
}

/**
 * A transmission against the radio's clock, which differs from the one on reception and moves as the radio warms up.
 * The radio tells how many bytes of the stream it has played whenever it starts a sync. From that its clock is measured
 * on the way, and the durations not sent yet are set by it, so that the lines keep time.
 *
 * [stream]: with true durations; they are rewritten in place. [prior]: the clock's error expected, ppm.
 */
class TxClock(private val stream: ByteArray, private val prior: Double) {
    private class Op(val at: Int, val bytes: Int, val s: Double, val start: Double, val reports: Boolean)
    private val ops = ArrayList<Op>()                 // start: true time since the beginning, s
    private val cycles: LongArray                     // of the radio when an operation starts; the last: the end
    private val plan: LongArray                       // the same at the expected error
    private val index = HashMap<Int, Int>()           // bytes taken when a tone starts -> which
    private var set = 0                               // operations whose duration is final
    private var exact = 0.0
    private var hold: Double? = null                  // s behind the true time to keep
    private val radio = Drift(5); private val truth = Drift(5)
    private var seen = 0L; private var seenAt = 0L

    init {
        var i = 0; var t = 0.0
        fun u(j: Int) = stream[i + j].toLong() and 255
        while (i + 7 < stream.size && stream[i].toInt() != 0) {
            val scan = stream[i].toInt() == 2; val n = if (scan) (u(1) or (u(2) shl 8)).toInt() else 0
            val s = (u(3) or (u(4) shl 8) or (u(5) shl 16) or (u(6) shl 24)) / HZ
            if (!scan) index[i + 7] = ops.size
            ops += Op(i, n, s, t, !scan && s >= .004)
            t += s; i += 7 + n
        }
        plan = LongArray(ops.size + 1) { ((if (it < ops.size) ops[it].start else t) * HZ * (1 + prior / 1e6)).roundToLong() }
        cycles = plan.copyOf()
    }

    /** The error measured so far, once it is worth keeping. */
    val ppm get() = if (radio.size >= 12) radio.ppm else null
    /** How late the last lines were, ms. */
    val behindMs get() = behind * 1e3
    private val behind get() = if (radio.ppm == null) 0.0 else truth.recent - radio.base
    /** The error to reckon with now: the expected one at first, more and more the measured one. */
    private val now: Double get() {
        val m = radio.ppm?.takeIf { abs(it - prior) < 6000 } ?: return prior
        val w = (radio.size / 8.0).let { 1 / (1 + it * it) }
        return prior * w + m * (1 - w)
    }

    /** Bytes before [end] are about to be sent: their durations become final. */
    fun fix(end: Int) {
        while (set < ops.size && ops[set].at < end) {
            val o = ops[set]
            // From when the clock is known the lines are held where they are, less a part of what was lost before:
            // making up for all of it would bend the picture back.
            if (hold == null && radio.size >= 8) hold = behind * .6
            val pull = ((hold?.let { behind - it } ?: 0.0) / PULL_S * 1e6).coerceIn(-400.0, 400.0)
            exact += o.s * HZ * (1 + (now - pull) / 1e6)
            val c = exact.roundToLong(); val d = c - cycles[set]
            for (k in 0..3) stream[o.at + 3 + k] = (d shr 8 * k).toByte()
            cycles[++set] = c
        }
    }
    private fun begin(k: Int) = (if (k <= set) cycles[k] else cycles[set] + plan[k] - plan[set]) / HZ

    /** [used]: bytes played, mod 65536, told at [now] ns. */
    fun add(used: Int, now: Long) {
        seen += (used - seen.toInt()) and 0xFFFF; seenAt = now
        index[seen.toInt()]?.let { radio.add(begin(it), now); truth.add(ops[it].start, now) }
    }
    /** What the radio has played for certain, by its clock, once its reports stopped coming. null: they still may. */
    fun overdue(at: Long): Long? {
        val k = index[seen.toInt()] ?: return null
        val gone = (at - seenAt) / 1e9 * (1 + now / 1e6)
        // a write that failed takes the radio 50 ms, in which nothing may be sent
        val next = (k + 1 until ops.size).firstOrNull { ops[it].reports } ?: ops.size
        if (gone < begin(next) - begin(k) + .1) return null
        val t = begin(k) + gone - MARGIN - gone * 2e-4
        var lo = k; var hi = ops.size
        while (lo < hi) { val m = (lo + hi + 1) / 2; if (begin(m) <= t) lo = m else hi = m - 1 }
        if (lo == ops.size) return stream.size.toLong()
        return maxOf(seen, (ops[lo].at + 7 + ops[lo].bytes * ((t - begin(lo)) / (begin(lo + 1) - begin(lo))).coerceAtLeast(0.0)).toLong())
    }
    private companion object { const val HZ = 48e6; const val MARGIN = .06; const val PULL_S = 5.0 }
}
