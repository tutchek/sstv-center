package org.sstvcenter.core

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** Smooth colour ramps, bars and an edge: what a photo and a test card have. */
fun testPicture(w: Int, h: Int) = Picture(w, h).also { p ->
    for (y in 0 until h) for (x in 0 until w) {
        val u = x.toDouble() / w; val v = y.toDouble() / h
        val c = when {
            v < .25 -> intArrayOf(0xFFFFFF, 0xFFFF00, 0x00FFFF, 0x00FF00, 0xFF00FF, 0xFF0000, 0x0000FF, 0x000000)[(u * 8).toInt()]
            v < .5 -> (u * 255).toInt() * 0x10101
            else -> ((127 + 110 * sin(2 * PI * u)).toInt() shl 16) or ((127 + 110 * cos(2 * PI * v)).toInt() shl 8) or (127 + 100 * sin(2 * PI * (u + v))).toInt()
        }
        p.argb[y * w + x] = c or 0xFF000000.toInt()
    }
}
/** Likeness of two pictures in dB: 13 is recognisable, 20 good, 30 hardly to be told apart. */
fun psnr(a: Picture, b: Picture, rows: IntRange = 0 until a.height): Double {
    var e = 0.0; var n = 0
    for (y in rows) for (x in 0 until a.width) for (s in intArrayOf(0, 8, 16)) {
        val d = (a[x, y] shr s and 255) - (b[x, y] shr s and 255); e += d * d; n++
    }
    return 10 * log10(255.0 * 255 / (e / n + 1e-9))
}
fun noisy(x: FloatArray, snrDb: Double, seed: Long = 1): FloatArray {
    val r = Random(seed); val s = sqrt(.5 / Math.pow(10.0, snrDb / 10))
    return FloatArray(x.size) { (x[it] + r.nextGaussian() * s).toFloat() * .3f }
}
class Sink : Decoder.Listener {
    val all = ArrayList<Reception>()
    override fun onEnd(r: Reception) { all += r }
}
/** Through the decoder in blocks of 500 samples, as sound comes from the radio. */
fun decode(x: FloatArray, setup: Decoder.() -> Unit = {}): List<Reception> {
    val s = Sink(); val d = Decoder(s); d.setup()
    var i = 0
    while (i < x.size) { val n = minOf(500, x.size - i); d.push(x.copyOfRange(i, i + n)); i += n }
    d.push(FloatArray(9600)); d.stop()
    return s.all
}
