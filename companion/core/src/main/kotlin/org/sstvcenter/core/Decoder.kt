/*
 * Sound -> picture. The largest algorithm here; docs/HOW_IT_WORKS.md explains it step by step.
 * Order of work for each block of samples: chunk() mixes down, scanVis() looks for a header, then either receive() goes on
 * with the picture or scanSync() looks for one already running. finish() draws it all again with the final clock.
 */
package org.sstvcenter.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A picture being received or finished. [picture] is updated in place while [done] is false. */
class Reception(val mode: Mode, val fromVis: Boolean, val startedAt: Long) {
    val picture = Picture(mode.width, mode.height)
    @Volatile var periods = 0; internal set
    @Volatile var syncs = 0; internal set
    @Volatile var done = false; internal set
    /** Sender's clock against ours, ppm. */
    @Volatile var clockPpm = 0.0; internal set
    /** Noise against the signal, power: the median of the lines so far; the receiver's tone control does not count. */
    @Volatile var noise = 0.0; internal set
    val complete get() = periods >= mode.periods
    /** Share of the periods whose sync was found. */
    val quality get() = if (periods == 0) 0.0 else syncs.toDouble() / periods
}

/** The report: readability from the syncs, strength from the radio's dBm, the picture from its noise. null: too early to say. */
fun Reception.rsv(dbm: Int, hz: Long): String? {
    if (periods < 12) return null
    // signal to noise of about 17, 12, 8 and 3 dB, the same in every mode
    val v = when { noise < .004 -> 5; noise < .013 -> 4; noise < .035 -> 3; noise < .08 -> 2; else -> 1 }
    val r = when { quality >= .95 -> 5; quality >= .85 -> 4; quality >= .6 -> 3; quality >= .3 -> 2; else -> 1 }
    return "${min(r, v + 2)}${sUnits(dbm, hz)}$v"
}
/** IARU: S9 is -93 dBm above 30 MHz and -73 dBm below, 6 dB a step; as the radio's own meter. */
fun sUnits(dbm: Int, hz: Long) = Math.floorDiv(dbm - (if (hz > 30_000_000) -93 else -73), 6).plus(9).coerceIn(1, 9)

/**
 * SSTV receiver. Feed audio of any length with [push].
 *
 * The audio is mixed down from 1900 Hz to a complex baseband that is kept for the whole picture. Syncs are found by
 * a matched filter at 1200 Hz near where the sender's clock puts them, that clock (start and period) is fitted to all
 * of them, and a pixel is the energy-weighted mean frequency over its time. When the picture ends it is drawn again
 * with the final clock, so slant and early sync errors disappear. A picture starts at a VIS code or, joined in the
 * middle (typical for the ISS rising), when syncs repeat at the period of a known mode.
 */
class Decoder(private val listener: Listener, val rate: Int = 9600) {
    interface Listener {
        fun onStart(r: Reception) {}
        /** Rows [fromRow] until [toRow] were drawn. */
        fun onRows(r: Reception, fromRow: Int, toRow: Int) {}
        /** Finished; the whole picture was drawn again. */
        fun onEnd(r: Reception) {}
    }

    /** Join pictures without a VIS. */
    @Volatile var autoSync = true
    /** Only take this mode (null: any). */
    @Volatile var onlyMode: Mode? = null

    // ---- front end ----
    private val taps = lowpass(41, 1000.0)
    private val half = taps.size / 2
    private val hRe = FloatArray(taps.size); private val hIm = FloatArray(taps.size)
    private var hPos = 0
    private var mixN = 0L
    private val mixPeriod = rate / gcd(rate, 1900)
    private val mixC = FloatArray(mixPeriod) { cos(2 * PI * 1900 * it / rate).toFloat() }
    private val mixS = FloatArray(mixPeriod) { -sin(2 * PI * 1900 * it / rate).toFloat() }

    // ---- baseband history; index 0 is sample [base] ----
    private var re = FloatArray(1 shl 16); private var im = FloatArray(1 shl 16)
    private var n = 0
    private var base = 0L
    private val end get() = base + n

    private val ms = rate / 1000.0
    private val syncStep = max(1, rate / 1000)          // 1 ms
    private var visAt = 0L                               // next VIS hypothesis
    private var scoreAt = 0L                             // next sync score
    private val scores = FloatArray(1 shl 14)            // 16 s of 1 ms sync scores (9 ms window)
    private val shortScores = FloatArray(1 shl 14)       // the same, 4.9 ms window (Martin)
    private var scoreN = 0L
    private var nextAuto = 0L

    // ---- the picture ----
    private var rx: Reception? = null
    private var a = 0.0; private var b = 0.0             // sync k starts at sample a + b k
    private var k = 0
    private var lastSync = 0
    private var ks = DoubleArray(0); private var ps = DoubleArray(0); private var ws = DoubleArray(0); private var nSync = 0
    private var rough = FloatArray(0)                    // envelope noise per period
    private val noises = ArrayList<Double>()
    val current get() = rx

    fun push(x: FloatArray, len: Int = x.size) {
        var off = 0
        while (off < len) { val m = min(2048, len - off); chunk(x, off, m); off += m }
    }

    /** Ends the picture being received, if any. */
    fun stop() { rx?.let { finish(it) } }

    fun reset() { rx = null; n = 0; base = 0; visAt = 0; scoreAt = 0; scoreN = 0; nextAuto = 0; mixN = 0 }

    /** One block: mixed down from 1900 Hz to baseband, filtered and kept in re/im, then handed to whichever search is on. */
    private fun chunk(x: FloatArray, off: Int, len: Int) {
        room(len)
        for (i in off until off + len) {
            val m = (mixN++ % mixPeriod).toInt()
            hRe[hPos] = x[i] * mixC[m]; hIm[hPos] = x[i] * mixS[m]
            if (++hPos == taps.size) hPos = 0
            var sr = 0f; var si = 0f; var q = hPos
            for (t in taps) { sr += t * hRe[q]; si += t * hIm[q]; if (++q == taps.size) q = 0 }
            re[n] = sr; im[n] = si; n++
        }
        scanVis()
        rx?.let { receive(it) } ?: scanSync()
    }

    /** Makes room for [len] samples: drops what is no longer needed, else grows the history. */
    private fun room(len: Int) {
        if (n + len <= re.size) return
        // while hunting only the last 20 s matter (a picture joined late starts back there)
        val keepFrom = if (rx == null) (n - 20 * rate).coerceAtLeast(0) else ((a - base).toInt() - rate).coerceIn(0, n)
        if (keepFrom > re.size / 4) {
            re.copyInto(re, 0, keepFrom, n); im.copyInto(im, 0, keepFrom, n); n -= keepFrom; base += keepFrom
        }
        if (n + len > re.size) { re = re.copyOf(re.size * 2); im = im.copyOf(im.size * 2) }
    }

    /** Share of the energy in [t, t+len) that is a steady tone at [hz], 0..1. */
    private fun tone(t: Long, len: Int, hz: Double): Double {
        val o = (t - base).toInt()
        if (o < 0 || o + len > n) return 0.0
        val w = -2 * PI * (hz - 1900) / rate
        val cw = cos(w); val sw = sin(w)
        var c = 1.0; var s = 0.0; var sr = 0.0; var si = 0.0; var e = 1e-12
        for (i in o until o + len) {
            val r = re[i]; val m = im[i]
            sr += r * c - m * s; si += r * s + m * c
            e += r * r + m * m
            val c1 = c * cw - s * sw; s = c * sw + s * cw; c = c1
        }
        return (sr * sr + si * si) / (len * e)
    }

    // ---- VIS ----
    /** Looks for a header: leader 1900 Hz, start bit 1200 Hz, 8 bits (1100 = 1, 1300 = 0, even parity), stop bit. It starts a picture, also over one being received. */
    private fun scanVis() {
        val bit = (30 * ms).toInt(); val need = bit * 10
        val step = 2L * syncStep
        if (visAt < base + 200 * syncStep) visAt = base + 200 * syncStep
        while (visAt + need + step < end) {
            val t = visAt
            visAt += step
            if (tone(t, bit, 1200.0) < .5 || tone(t - bit, bit, 1900.0) < .4) continue
            // the best alignment around: start and stop bits and the leader before
            var best = 0.0; var at = t
            for (d in -12L * syncStep..12L * syncStep step (syncStep / 2).coerceAtLeast(1).toLong()) {
                val u = t + d
                if (u + need > end) break
                val q = tone(u, bit, 1200.0) + tone(u + 9 * bit, bit, 1200.0) + tone(u - bit, bit, 1900.0)
                if (q > best) { best = q; at = u }
            }
            if (best < 1.5 || leader(at) < .4) continue
            var code = 0; var sure = 0.0
            for (i in 0..7) {
                val u = at + (i + 1) * bit
                val one = tone(u, bit, 1100.0); val zero = tone(u, bit, 1300.0)
                if (one > zero) code = code or (1 shl i)
                sure += abs(one - zero)
            }
            if (sure / 8 < .25 || Integer.bitCount(code) and 1 != 0) continue
            val mode = Mode.byVis(code and 127) ?: continue
            if (onlyMode != null && onlyMode !== mode) continue
            visAt = at + need
            rx?.let { finish(it) }
            begin(mode, true, at + (300 + mode.preMs + mode.syncAtMs) * ms)
            return
        }
    }
    /** How surely 1900 Hz was on for the 150 ms before [t], 0..1. */
    private fun leader(t: Long): Double {
        val l = (50 * ms).toInt()
        return (1..3).sumOf { tone(t - it * l, l, 1900.0) } / 3
    }

    // ---- joining without a VIS ----
    /** A picture whose header was missed: for every mode, do 1200 Hz pulses repeat with its period over 8 lines? Runs twice a second. */
    private fun scanSync() {
        val w9 = (9 * ms).toInt(); val w5 = (4.862 * ms).toInt()
        if (scoreAt < base) { scoreAt = base; scoreN = 0 }
        while (scoreAt + w9 < end) {
            val i = (scoreN++ and (scores.size - 1).toLong()).toInt()
            scores[i] = tone(scoreAt, w9, Mode.SYNC).toFloat()
            shortScores[i] = tone(scoreAt, w5, Mode.SYNC).toFloat()
            scoreAt += syncStep
        }
        if (!autoSync || scoreN < nextAuto) return
        nextAuto = scoreN + 500
        val modes = (onlyMode?.let { listOf(it) } ?: Mode.ALL).sortedBy { it.periodMs }
        for (m in modes) {
            val lines = 8
            val per = m.periodMs * ms / syncStep         // in score steps
            val span = (per * lines).toInt() + 12
            if (span >= min(scoreN, scores.size.toLong())) continue
            val s = if (m.syncMs < 6) shortScores else scores
            val first = scoreN - span
            var top = 0f; var at = 0; var sum = 0.0
            val phases = per.toInt(); val comb = FloatArray(phases)
            for (p in 0 until phases) {
                var q = 0f; var low = 1f
                for (j in 0 until lines) {
                    val v = s[((first + p + (j * per + .5).toLong()) and (s.size - 1).toLong()).toInt()]
                    q += v; if (v < low) low = v
                }
                q = (q - low) / (lines - 1)              // one line may be lost
                sum += q; comb[p] = q
                if (q > top) { top = q; at = p }
            }
            if (top < .72 || top < 2.2 * sum / phases) continue
            // PD's 20 ms sync holds the 9 ms window anywhere: its first place is the sync's start
            var back0 = (m.syncMs / 1000 * rate / syncStep).toInt()
            while (back0-- > 0 && comb[(at - 1).mod(phases)] > .95f * top) at--
            // a steady carrier also scores: what follows the sync must not be 1200 Hz, and the sync must be as long
            val t0 = scoreAt - (scoreN - first - at) * syncStep
            if (!looksLike(m, t0, lines)) continue
            var start = t0.toDouble()
            // go back as long as syncs are there
            var miss = 0; var back = start
            while (miss < 6) {
                back -= m.periodMs * ms
                if (back < base + 5 * ms) break
                if (find(back, m, 3.0).second > .5) { start = back; miss = 0 } else miss++
            }
            begin(m, false, start)
            return
        }
    }
    /** Whether the pulses found have the length of [m]'s sync, not longer. */
    private fun looksLike(m: Mode, t0: Long, lines: Int): Boolean {
        val w = (4 * ms).toInt(); var inside = 0.0; var outside = 0.0
        for (j in 0 until lines) {
            val t = t0 + (j * m.periodMs * ms).toLong()
            inside += tone(t + (m.syncMs * ms).toInt() - w, w, Mode.SYNC)
            outside += tone(t + ((m.syncMs + 2) * ms).toInt(), w, Mode.SYNC) + tone(t - (3 * ms).toInt() - w, w, Mode.SYNC)
        }
        return inside / lines > .55 && outside / (2 * lines) < .55
    }

    // ---- a picture ----
    /** Starts a picture whose first sync is expected at sample [firstSync]. */
    private fun begin(m: Mode, vis: Boolean, firstSync: Double) {
        val r = Reception(m, vis, System.currentTimeMillis())
        rx = r; noises.clear()
        a = firstSync; b = m.periodMs * ms; k = 0; lastSync = 0; nSync = 0
        ks = DoubleArray(m.periods); ps = DoubleArray(m.periods); ws = DoubleArray(m.periods); rough = FloatArray(m.periods)
        listener.onStart(r)
        receive(r)
    }

    /**
     * SSTV has a constant envelope, so how much it varies tells the noise: 0 clean, 0.03 at 8 dB, 0.27 noise alone.
     * The sync's own purity would not do: a discriminator's noise grows with frequency, 1200 Hz is its quiet end.
     */
    private fun envelopeNoise(sync: Double, m: Mode): Float {
        val from = max(0, (sync + (m.syncMs + 5) * ms - base).toInt()); val to = min(n, (sync + (m.periodMs - 25) * ms - base).toInt())
        if (to - from < 100) return 0f
        var e = 0.0; var e2 = 1e-12
        for (i in from until to) { val v = (re[i] * re[i] + im[i] * im[i]).toDouble(); e += sqrt(v); e2 += v }
        return (e2 * (to - from) / max(1e-12, e * e) - 1).toFloat()
    }

    /** The same with what depends on the frequency taken off: a radio's audio falls towards 2300 Hz, which a busy picture turns into a varying envelope. */
    private fun lineNoise(sync: Double, m: Mode): Double {
        val from = max(1, (sync + (m.syncMs + 5) * ms - base).toInt()); val to = min(n, (sync + (m.periodMs - 25) * ms - base).toInt())
        if (to - from < 100) return -1.0
        // least squares of the envelope by 1, f, f^2
        val s = DoubleArray(5); val t = DoubleArray(3); var ee = 0.0
        for (i in from until to) {
            val e = sqrt((re[i] * re[i] + im[i] * im[i]).toDouble())
            val f = atan2((im[i] * re[i - 1] - re[i] * im[i - 1]).toDouble(), (re[i] * re[i - 1] + im[i] * im[i - 1]).toDouble()).coerceIn(-.4, .4) / .4
            var p = 1.0; for (j in 0..4) { s[j] += p; if (j < 3) t[j] += p * e; p *= f }
            ee += e * e
        }
        val g = arrayOf(doubleArrayOf(s[0], s[1], s[2], t[0]), doubleArrayOf(s[1], s[2], s[3], t[1]), doubleArrayOf(s[2], s[3], s[4], t[2]))
        for (i in 0..2) { g[i][i] += 1e-6 * s[0]; for (r in i + 1..2) { val q = g[r][i] / g[i][i]; for (c in i..3) g[r][c] -= q * g[i][c] } }
        val x = DoubleArray(3); for (i in 2 downTo 0) { var v = g[i][3]; for (c in i + 1..2) v -= g[i][c] * x[c]; x[i] = v / g[i][i] }
        val rest = ee - (0..2).sumOf { x[it] * t[it] }; val mean = t[0] / s[0]
        return max(0.0, rest) / s[0] / max(1e-12, mean * mean)
    }

    /** The sync start nearest to [at], within +-[range] ms: position and score. */
    private fun find(at: Double, m: Mode, range: Double): Pair<Double, Double> {
        val w = (m.syncMs * ms).toInt()
        val from = (at - range * ms).toLong(); val to = (at + range * ms).toLong()
        var best = -1.0; var pos = from
        val v = DoubleArray((to - from + 1).toInt()) { i ->
            val t = from + i
            // edges: 1200 Hz inside, something else right after
            tone(t, w, Mode.SYNC) - .5 * tone(t + w, (2 * ms).toInt(), Mode.SYNC) - .25 * tone(t - (2 * ms).toInt(), (2 * ms).toInt(), Mode.SYNC)
        }
        for (i in v.indices) if (v[i] > best) { best = v[i]; pos = from + i }
        val i = (pos - from).toInt()
        var frac = 0.0
        if (i > 0 && i < v.size - 1) {
            val d = v[i - 1] - 2 * v[i] + v[i + 1]
            if (d < -1e-9) frac = (.5 * (v[i - 1] - v[i + 1]) / d).coerceIn(-.5, .5)
        }
        return Pair(pos + frac, tone(pos, w, Mode.SYNC))
    }

    /** All whole periods that have arrived: finds the sync of each, corrects the clock by it and draws the lines. */
    private fun receive(r: Reception) {
        val m = r.mode
        val tail = (m.periodMs - m.syncAtMs + 25) * ms        // the sync to the end of its period
        val from = k
        while (k < m.periods) {
            val pred = a + b * k
            if (pred + tail > end) break
            val lost = k - lastSync
            val range = when { nSync < 4 -> 16.0; nSync < 10 -> 10.0; lost > 12 -> 9.0; else -> 4.0 }
            val (pos, q) = find(pred, m, min(range, m.periodMs / 10))
            rough[k] = envelopeNoise(pred, m)
            lineNoise(pred, m).let { if (it >= 0) noises += it }
            if (q > .5) {
                ks[nSync] = k.toDouble(); ps[nSync] = pos; ws[nSync] = q * q; nSync++
                lastSync = k
                fit(m, live = true)
            }
            draw(r, k)
            k++
            r.periods = k; r.syncs = nSync
            if (k % 8 == 0 || k == m.periods) r.noise = noises.sorted().let { if (it.isEmpty()) 0.0 else it[it.size / 2] }
            // gone: 25 s (or a third of the picture) without a sync
            if ((k - lastSync) * m.periodMs > min(25_000.0, m.periodMs * m.periods / 3) && k > 12) { finish(r); return }
        }
        r.clockPpm = (b / (m.periodMs * ms) - 1) * 1e6
        if (k > from) listener.onRows(r, max(0, from - 1) * m.linesPerPeriod, k * m.linesPerPeriod)
        if (k >= m.periods) finish(r)
    }

    /** The sender's clock from the syncs found: weighted least squares, outliers dropped. */
    private fun fit(m: Mode, live: Boolean) {
        val nominal = m.periodMs * ms
        if (nSync < 4) { if (nSync > 0) { a = ps[nSync - 1] - nominal * ks[nSync - 1]; b = nominal }; return }
        val lo = if (live) max(0, nSync - 60) else 0
        var tol = 8 * ms
        var fa = a; var fb = b
        // start from the median offset at the present period, so one bad sync cannot lead
        val res = DoubleArray(nSync - lo) { ps[lo + it] - fb * ks[lo + it] }.also { it.sort() }
        fa = res[res.size / 2]
        repeat(4) {
            var sw = 0.0; var sx = 0.0; var sy = 0.0; var sxx = 0.0; var sxy = 0.0
            val x0 = ks[lo]; val y0 = ps[lo]
            for (i in lo until nSync) {
                if (abs(ps[i] - fa - fb * ks[i]) > tol) continue
                val w = ws[i]; val x = ks[i] - x0; val y = ps[i] - y0 - nominal * x
                sw += w; sx += w * x; sy += w * y; sxx += w * x * x; sxy += w * x * y
            }
            if (sw <= 0) return
            // the nominal period weighs in: 0.4 ms of sync jitter against a clock within 0.3 %
            val prior = (.4 / (.003 * m.periodMs)).let { it * it }
            val det = sw * (sxx + prior) - sx * sx
            val slope = (sw * sxy - sx * sy) / det
            fb = (nominal + slope).coerceIn(nominal * .97, nominal * 1.03)
            fa = y0 + (sy - slope * sx) / sw - fb * x0
            tol = max(1.2 * ms, tol / 2)
        }
        a = fa; b = fb
    }

    /** The end, complete or not: the last clock fit over all syncs, and everything drawn again with it. */
    private fun finish(r: Reception) {
        rx = null
        val m = r.mode
        if (nSync >= 4) fit(m, live = false)
        r.clockPpm = (b / (m.periodMs * ms) - 1) * 1e6
        // after the last sync there is only noise
        val kept = min(k, lastSync + 3)
        r.picture.argb.fill(0xFF000000.toInt())
        for (i in 0 until kept) draw(r, i)
        r.periods = kept
        r.done = true
        scoreAt = max(scoreAt, end - 9 * syncStep); scoreN = 0; nextAuto = 0
        listener.onEnd(r)
    }

    // ---- pixels ----
    /** Level 0..255 of the time [t0, t1) (samples): the energy-weighted mean frequency. */
    private fun level(t0: Double, t1: Double, least: Double): Float {
        var lo = t0 - base + .5; var hi = t1 - base + .5     // a phase step lies between two samples
        if (hi - lo < least) { val c = (lo + hi) / 2; lo = c - least / 2; hi = c + least / 2 }
        val i0 = lo.toInt(); val i1 = hi.toInt()
        if (i0 < 1 || i1 + 1 >= n) return 0f
        var sr = 0f; var si = 0f
        for (i in i0..i1) {
            val w = (min(hi, i + 1.0) - max(lo, i.toDouble())).toFloat()
            if (w <= 0f) continue
            sr += w * (re[i] * re[i - 1] + im[i] * im[i - 1])
            si += w * (im[i] * re[i - 1] - re[i] * im[i - 1])
        }
        val hz = 1900 + atan2(si, sr) * rate / (2 * PI).toFloat()
        return ((hz - 1500) * 255 / 800).coerceIn(0f, 255f)
    }

    private val line = Array(Chan.entries.size) { FloatArray(800) }
    private val chroma = Array(2) { FloatArray(800) }        // Robot 36: the last R-Y and B-Y lines

    /** Period [p] of the picture from the baseband: every scan of the mode to its channel, then the channels to RGB. */
    private fun draw(r: Reception, p: Int) {
        val m = r.mode; val w = m.width
        val scale = b / m.periodMs
        // the noisier the lines around, the longer a pixel is averaged (samples at 9.6 kHz; colour twice as long)
        var q = 0f; var c = 0
        for (i in max(0, p - 4)..min(m.periods - 1, p + 4)) if (rough[i] > 0) { q += rough[i]; c++ }
        val wide = (1.6 * max(1.0, (if (c == 0) 0.0 else q / c.toDouble()) / .02).pow(.85)).coerceAtMost(10.0) * rate / 9600
        var t = a + b * p - m.syncAtMs * scale
        for (s in m.segs) {
            if (s is Scan) {
                val l = line[s.chan.ordinal]; val px = s.ms * scale / w
                val least = if (wide > 2 && (s.chan == Chan.RY || s.chan == Chan.BY || s.chan == Chan.C_ALT)) wide * 1.6 else wide
                for (x in 0 until w) l[x] = level(t + x * px, t + (x + 1) * px, least)
            }
            t += s.ms * scale
        }
        val out = r.picture.argb
        fun l(c: Chan) = line[c.ordinal]
        when {
            m.linesPerPeriod == 2 -> {
                val o = p * 2 * w; val y = l(Chan.Y); val y2 = l(Chan.Y2); val v = l(Chan.RY); val u = l(Chan.BY)
                for (x in 0 until w) { out[o + x] = Color.rgb(y[x], v[x], u[x]); out[o + w + x] = Color.rgb(y2[x], v[x], u[x]) }
            }
            m.vis == 8 -> {
                // Robot 36: line pairs share their chroma; the pair is drawn again when its B-Y is in
                val y = l(Chan.Y); l(Chan.C_ALT).copyInto(chroma[p and 1], 0, 0, w)
                if (p and 1 == 0) {
                    y.copyInto(prevY, 0, 0, w)
                    if (p == 0) chroma[1].fill(128f)
                    for (x in 0 until w) out[p * w + x] = Color.rgb(y[x], chroma[0][x], chroma[1][x])
                } else for (x in 0 until w) {
                    out[(p - 1) * w + x] = Color.rgb(prevY[x], chroma[0][x], chroma[1][x])
                    out[p * w + x] = Color.rgb(y[x], chroma[0][x], chroma[1][x])
                }
            }
            m.vis == 12 -> { val y = l(Chan.Y); for (x in 0 until w) out[p * w + x] = Color.rgb(y[x], l(Chan.RY)[x], l(Chan.BY)[x]) }
            else -> for (x in 0 until w) out[p * w + x] = Color.pack(l(Chan.R)[x], l(Chan.G)[x], l(Chan.B)[x])
        }
    }
    private val prevY = FloatArray(800)

    /** A windowed-sinc low pass, [cut] in Hz. */
    private fun lowpass(size: Int, cut: Double): FloatArray {
        val h = DoubleArray(size) { i ->
            val x = i - (size - 1) / 2.0
            val s = if (x == 0.0) 2 * cut / rate else sin(2 * PI * cut * x / rate) / (PI * x)
            s * (.54 + .46 * cos(2 * PI * x / (size - 1)))
        }
        val sum = h.sum()
        return FloatArray(size) { (h[it] / sum).toFloat() }
    }
    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
