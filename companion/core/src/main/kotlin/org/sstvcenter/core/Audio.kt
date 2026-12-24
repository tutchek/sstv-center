/*
 * WAV files and sample rate conversion. The decoder wants 9600 Hz, sound cards give 48 kHz.
 */
package org.sstvcenter.core

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

object Wav {
    /** PCM 16-bit WAV to mono; the pair is (samples, rate). */
    fun read(s: InputStream): Pair<FloatArray, Int> {
        val d = ByteBuffer.wrap(s.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        require(d.limit() > 44 && d.getInt(0) == 0x46464952) { tr("The file is not a WAV") }
        var p = 12; var ch = 1; var rate = 0; var bits = 0
        while (p + 8 <= d.limit()) {
            val id = d.getInt(p); val len = d.getInt(p + 4)
            if (id == 0x20746d66) { ch = d.getShort(p + 10).toInt(); rate = d.getInt(p + 12); bits = d.getShort(p + 22).toInt() }
            if (id == 0x61746164) {
                require(bits == 16) { tr("The WAV has to be 16-bit PCM") }
                val n = min(if (len < 0) Int.MAX_VALUE else len, d.limit() - p - 8) / (2 * ch)
                return Pair(FloatArray(n) { i -> (0 until ch).sumOf { c -> d.getShort(p + 8 + 2 * (i * ch + c)).toInt() } / (32768f * ch) }, rate)
            }
            p += 8 + len + (len and 1)
        }
        error(tr("The WAV holds no sound"))
    }
    fun write(o: OutputStream, x: FloatArray, rate: Int) {
        val b = ByteBuffer.allocate(44 + 2 * x.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + 2 * x.size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(2 * x.size)
        for (v in x) b.putShort((v.coerceIn(-1f, 1f) * 32000).toInt().toShort())
        o.write(b.array())
    }
}

/** 48 kHz to 9.6 kHz, block by block. */
class Decimator {
    private val h = FloatArray(101).also { h ->
        for (i in h.indices) { val x = i - 50.0; h[i] = ((if (x == 0.0) .16 else sin(PI * .16 * x) / (PI * x)) * (.54 + .46 * cos(PI * x / 50))).toFloat() }
    }
    private val z = FloatArray(h.size); private var p = 0; private var phase = 0
    fun push(x: FloatArray, len: Int): FloatArray {
        val out = FloatArray((phase + len) / 5); var n = 0
        for (i in 0 until len) {
            z[p] = x[i]; if (++p == z.size) p = 0
            if (++phase < 5) continue
            phase = 0
            var s = 0f; var q = p
            for (c in h) { s += c * z[q]; if (++q == z.size) q = 0 }
            out[n++] = s
        }
        return out
    }
}

/** Windowed-sinc resampling of a whole recording. */
fun resample(x: FloatArray, from: Int, to: Int): FloatArray {
    if (from == to) return x
    val ratio = from.toDouble() / to
    val cut = min(1.0, 1 / ratio) * .92
    val half = (16 / cut).toInt()
    return FloatArray((x.size / ratio).toInt()) { i ->
        val c = i * ratio; val c0 = c.toInt()
        var s = 0.0
        for (j in maxOf(0, c0 - half + 1)..minOf(x.size - 1, c0 + half)) {
            val d = c - j
            val u = if (abs(d) < 1e-9) cut else sin(PI * cut * d) / (PI * d)
            s += x[j] * u * (.5 + .5 * cos(PI * d / (half + 1)))
        }
        s.toFloat()
    }
}
