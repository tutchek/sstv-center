package org.sstvcenter.core

import java.util.Random
import java.util.stream.IntStream
import kotlin.math.*
import kotlin.test.*

class RsvTest {
    /** Audio as a radio gives it: [tilt]: falling by 6 dB an octave; [fm]: noise that grows with the frequency. */
    private fun heard(x: FloatArray, snr: Double, tilt: Boolean, fm: Boolean): FloatArray {
        val r = Random(3); val s = sqrt(.5 / 10.0.pow(snr / 10)); var last = 0.0; var lp = 0.0
        return FloatArray(x.size) { val g = r.nextGaussian() * s; var v = x[it] + if (fm) (g - last) * .95 else g; last = g
            if (tilt) { lp += .3 * (v - lp); v = lp }; (v * .3).toFloat() }
    }
    @Test fun table() {
        val jobs = listOf("Robot 36", "PD120", "Martin M2", "Scottie S1").flatMap { m -> listOf(40.0, 25.0, 20.0, 15.0, 12.0, 9.0, 6.0, 3.0, 0.0).flatMap { s -> listOf(false to false, true to true).map { Triple(m, s, it) } } }
        val out = arrayOfNulls<String>(jobs.size); val got = arrayOfNulls<Reception>(jobs.size)
        IntStream.range(0, jobs.size).parallel().forEach { i -> val (n, s, k) = jobs[i]; val m = Mode.byName(n)!!; val p = testPicture(m.width, m.height)
            val r = decode(heard(Encoder.audio(Encoder.encode(m, p), 9600), s, k.first, k.second)).firstOrNull(); got[i] = r
            out[i] = "%-10s snr %4.0f %s: noise %.4f  sync %3.0f %%  psnr %.1f".format(n, s, if (k.first) "radio" else "plain", r?.noise ?: -1.0, (r?.quality ?: 0.0) * 100, r?.let { psnr(p, it.picture) } ?: 0.0) }
        out.forEach(::println)
        jobs.zip(got).forEach { (j, r) -> assertEquals(when (j.second) { 40.0, 25.0, 20.0 -> 5; 15.0 -> 4; 9.0 -> 3; 6.0 -> 2; 0.0 -> 1; else -> null } ?: return@forEach, r!!.rsv(-93, 145_800_000)!![2] - '0', "$j") }
    }
    @Test fun strength() {
        assertEquals(listOf(9, 9, 8, 5, 1, 1), listOf(-50, -93, -94, -117, -141, -160).map { sUnits(it, 144_500_000) }); assertEquals(9, sUnits(-73, 28_680_000)); assertEquals(5, sUnits(-93, 28_680_000))
        assertNull(Reception(Mode.ALL[0], true, 0).rsv(-93, 144_500_000))
    }
}
