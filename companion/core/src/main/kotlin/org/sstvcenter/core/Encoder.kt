/*
 * Picture -> list of tones -> WAV samples or the radio's byte stream.
 * encode() is common to all outputs; audio() makes sound of it, stream() the format of docs/PROTOCOL.md.
 */
package org.sstvcenter.core

import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/** A transmission as a list of tones and picture scans; the WAV and the radio stream are made from it. */
sealed interface TxOp { val ms: Double }
class TxTone(val hz: Double, override val ms: Double) : TxOp
class TxScan(val levels: ByteArray, override val ms: Double) : TxOp

object Encoder {
    /**
     * [pic] must have the mode's size. [columns] is the most pixels a scan may carry:
     * the radio needs time for each tone change (see [columnsFor]).
     */
    fun encode(mode: Mode, pic: Picture, columns: Int = Int.MAX_VALUE, leadMs: Double = 1000.0): List<TxOp> {
        require(pic.width == mode.width && pic.height == mode.height) { "picture is not ${mode.width}x${mode.height}" }
        val out = ArrayList<TxOp>()
        fun tone(hz: Double, ms: Double) { out += TxTone(hz, ms) }
        tone(Mode.LEADER, leadMs + 300); tone(1200.0, 10.0); tone(Mode.LEADER, 300.0); tone(1200.0, 30.0)
        val code = mode.vis or ((Integer.bitCount(mode.vis) and 1) shl 7)
        for (i in 0..7) tone(if (code shr i and 1 == 1) 1100.0 else 1300.0, 30.0)
        tone(1200.0, 30.0)
        if (mode.preMs > 0) tone(Mode.SYNC, mode.preMs)
        for (p in 0 until mode.periods) for (s in mode.segs) when (s) {
            is Tone -> tone(s.hz, s.ms)
            is AltSep -> tone(if (p and 1 == 0) Mode.BLACK else Mode.WHITE, s.ms)
            is Scan -> out += TxScan(scan(mode, pic, p, s.chan, columns), s.ms)
        }
        tone(Mode.LEADER, 100.0)
        return out
    }

    /** Which part of the picture is out (0..1, null outside it) after [progress] of the transmission, measured in time or in bytes of [stream]. */
    fun pictureAt(mode: Mode, ops: List<TxOp>, progress: Double, bytes: Boolean): Double? {
        fun size(l: List<TxOp>) = l.sumOf { if (!bytes) it.ms else if (it is TxScan) 7.0 + it.levels.size else 7.0 }
        val end = ops.size - 1; val start = end - mode.periods * mode.segs.size
        val a = size(ops.subList(0, start)); val b = size(ops.subList(start, end))
        return ((progress * (size(ops) + if (bytes) 1 else 0) - a) / b).takeIf { it in 0.0..1.0 }
    }

    /** The brightness values 0..255 of one scan: [chan] of period [p], averaged to at most [columns] of them. */
    private fun scan(mode: Mode, pic: Picture, p: Int, chan: Chan, columns: Int): ByteArray {
        val w = mode.width
        val n = when (chan) { Chan.C_ALT -> minOf(columns, w / 2); else -> minOf(columns, w) }
        val y0 = p * mode.linesPerPeriod
        // chroma shared by two lines is their average
        val rows = when {
            chan == Chan.Y2 -> intArrayOf(y0 + 1)
            mode.linesPerPeriod == 2 && (chan == Chan.RY || chan == Chan.BY) -> intArrayOf(y0, y0 + 1)
            chan == Chan.C_ALT -> (y0 and 1.inv()).let { intArrayOf(it, it + 1) }
            else -> intArrayOf(y0)
        }
        // every scan of a melody's line holds the note, colour included: that is what makes it a tune
        val row = if (mode.linesPerPeriod == 2 && (chan == Chan.BY || chan == Chan.Y2)) y0 + 1 else y0
        pic.tones?.get(row)?.takeIf { it >= 0 }?.let { l ->
            val struck = if (l >= Melody.STRIKE && (chan == Chan.Y || chan == Chan.Y2 || chan == Chan.G)) (n * Melody.STRIKE_WIDTH).toInt() else 0
            return ByteArray(n) { (if (it < struck) Melody.strike(l) else l).toByte() }
        }
        val c = if (chan == Chan.C_ALT) (if (p and 1 == 0) Chan.RY else Chan.BY) else chan
        return ByteArray(n) { i ->
            val a = i * w / n; val b = maxOf(a + 1, (i + 1) * w / n)
            var sum = 0.0
            for (row in rows) for (x in a until b) {
                val v = pic[x, row]; val r = v shr 16 and 255; val g = v shr 8 and 255; val bl = v and 255
                sum += when (c) {
                    Chan.R -> r.toDouble(); Chan.G -> g.toDouble(); Chan.B -> bl.toDouble()
                    Chan.RY -> Color.ry(r, g, bl); Chan.BY -> Color.by(r, g, bl)
                    else -> Color.y(r, g, bl)
                }
            }
            (sum / (rows.size * (b - a))).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    /** Pixels per scan a radio can send when a tone change costs [writeUs]. */
    fun columnsFor(mode: Mode, writeUs: Int): Int {
        val shortest = mode.segs.filterIsInstance<Scan>().filter { it.chan != Chan.C_ALT }.minOf { it.ms }
        val slot = maxOf(writeUs, 40) * 1.35 + 30              // the write, the serial port, the loop
        return minOf(320, mode.width, (shortest * 1000 / slot).toInt()) and 1.inv()
    }

    fun levelHz(v: Int) = Mode.BLACK + v * (Mode.WHITE - Mode.BLACK) / 255

    /** Phase-continuous audio, -1..1. */
    fun audio(ops: List<TxOp>, rate: Int): FloatArray {
        val out = FloatArray((ops.sumOf { it.ms } * rate / 1000).toInt())
        var phase = 0.0; var i = 0; var end = 0.0
        fun put(hz: Double, ms: Double) {
            end += ms * rate / 1000
            while (i < end && i < out.size) { out[i++] = sin(phase).toFloat(); phase = (phase + 2 * PI * hz / rate) % (2 * PI) }
        }
        for (op in ops) when (op) {
            is TxTone -> put(op.hz, op.ms)
            is TxScan -> { val d = op.ms / op.levels.size; for (b in op.levels) put(levelHz(b.toInt() and 255), d) }
        }
        return out
    }

    /** The radio's tone stream (docs/PROTOCOL.md): durations in 48 MHz cycles, no rounding drift.
     * [ppm]: how much too fast the radio counts them ([RadioClock]). */
    fun stream(ops: List<TxOp>, ppm: Double = 0.0): ByteArray {
        val o = ByteArrayOutputStream()
        var t = 0.0; var sent = 0L
        fun u16(v: Int) { o.write(v); o.write(v shr 8) }
        for (op in ops) {
            t += op.ms * 48000 * (1 + ppm / 1e6)
            val d = (t.roundToLong() - sent).toInt(); sent += d
            when (op) {
                is TxTone -> { o.write(1); u16(reg71(op.hz)) }
                is TxScan -> { o.write(2); u16(op.levels.size) }
            }
            u16(d); u16(d ushr 16)
            if (op is TxScan) o.write(op.levels)
        }
        o.write(0)
        return o.toByteArray()
    }
    /** BK4829 tone generator code. */
    fun reg71(hz: Double) = (hz * 1353245 / 131072).roundToInt()
}
