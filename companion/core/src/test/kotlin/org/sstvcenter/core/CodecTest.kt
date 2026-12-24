package org.sstvcenter.core

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal fun each(f: (Mode) -> String) {
    val ex = Executors.newFixedThreadPool(5)
        try { ex.invokeAll(Mode.ALL.map { m -> Callable { f(m) } }).forEach { println(it.get()) } } finally { ex.shutdown() }
}

class CodecTest {
    @Test fun everyModeCleanAndNoisy() = each { m ->
        val pic = testPicture(m.width, m.height)
        val x = Encoder.audio(Encoder.encode(m, pic), 9600)
        val clean = decode(x)
        assertEquals(1, clean.size, "$m clean"); assertEquals(m, clean[0].mode); assertTrue(clean[0].complete)
        val q = psnr(pic, clean[0].picture)
        val rough = decode(noisy(x, 8.0))
        assertTrue(rough.isNotEmpty(), "$m noisy"); assertEquals(m, rough[0].mode, "$m noisy")
        val qn = psnr(pic, rough[0].picture)
        assertTrue(q > 19 && qn > 13, "$m psnr $q / $qn")
        "%-11s %.1f s  PSNR clean %.1f dB, 8 dB SNR %.1f dB, sync %.0f %%".format(m, m.durationS, q, qn, rough[0].quality * 100)
    }
}
class SlantTest {
    /** The sender's clock 0.3 % off: the slant must go. */
    @Test fun slant() = each { m ->
        val pic = testPicture(m.width, m.height)
        val x = resample(Encoder.audio(Encoder.encode(m, pic), 9600), 10000, 10030)
        val r = decode(x)
        assertEquals(1, r.size, "$m")
        val q = psnr(pic, r[0].picture)
        assertTrue(q > 18, "$m slanted psnr $q ppm ${r[0].clockPpm}")
        "%-11s slanted PSNR %.1f dB, clock %.0f ppm".format(m, q, r[0].clockPpm)
    }
}
class JoinTest {
    /** Joined 30 % into the picture: no VIS. */
    @Test fun joinedLate() = each { m ->
        val pic = testPicture(m.width, m.height)
        val x = Encoder.audio(Encoder.encode(m, pic), 9600)
        val r = decode(noisy(x.copyOfRange(x.size * 3 / 10, x.size), 15.0))
        assertTrue(r.isNotEmpty(), "$m not joined"); assertEquals(m, r[0].mode, "joined as ${r[0].mode}")
        assertTrue(r[0].syncs > m.periods * .66, "$m joined late: ${r[0].syncs} of ${m.periods}")
        "%-11s joined, %d of %d periods, first sync %.1f s, %d receptions".format(m, r[0].syncs, m.periods, r[0].periods * m.periodMs / 1000, r.size)
    }
    @Test fun noiseStartsNothing() {
        assertEquals(0, decode(noisy(FloatArray(9600 * 300), 0.0)).size)
    }
    /** Numbers of samples from a radio 0.19 % slow, over a USB that delays them, give its error; a stream made for it has the right length there. */
    @Test fun clockMeasuredAndCorrected() {
        for (real in listOf(-1925.0, 0.0, 8000.0)) {
            val c = RadioClock(); val rnd = java.util.Random(5); val rate = 9600 * (1 + real / 1e6); var idx = 60000; var t = 0.0; var stall = 0.0; var came = 0.0
            fun run(s: Double, fresh: Boolean) {
                val from = t; var k = 0
                while (t < from + s) {
                    t = from + k * 36 / rate; if (rnd.nextInt(3000) == 0) stall = t + rnd.nextDouble() * 1.5      // the computer was busy
                    came = maxOf(came, t + rnd.nextDouble() * .012, stall); c.add(idx, fresh && k == 0, (came * 1e9).toLong()); idx = (idx + 36) and 0xFFFF; k++; t = from + k * 36 / rate
                }
            }
            run(8.0, true); assertEquals(null, c.ppm)
            run(20.0, false); val early = c.ppm!!
            t += 3.0; run(10.0, true); assertEquals(null, c.ppm, "a restarted stream")
            run(50.0, false); val p = c.ppm!!
            println("clock $real ppm, measured %.0f after 28 s, %.0f after 60 s".format(early, p))
            assertEquals(real, early, 150.0); assertEquals(real, p, 40.0)
            val m = Mode.ALL[0]; val ops = Encoder.encode(m, testPicture(m.width, m.height)); val s = Encoder.stream(ops, p)
            assertEquals(ops.sumOf { it.ms } / 1000, length(s) / (48e6 * (1 + real / 1e6)), .002)
        }
    }
    /** A clock not as expected, that also moves as the radio warms up: the lines keep time, as another station sees them. */
    @Test fun clockFollowedOnAir() = each { m ->
        val ops = Encoder.encode(m, testPicture(m.width, m.height), Encoder.columnsFor(m, 81)); val plain = Encoder.stream(ops)
        val said = StringBuilder("%-11s".format(m))
        for ((prior, real, warm) in listOf(Triple(-1000.0, -1961.0, 0.0), Triple(-1900.0, -1800.0, -300.0), Triple(0.0, -2200.0, 0.0), Triple(-900.0, -900.0, 0.0))) {
            val s = plain.copyOf(); val c = TxClock(s, prior); val rnd = java.util.Random(7); var i = 0; var t = 0.0; var want = 0.0; var came = 0.0
            c.fix(2048); val syncs = ArrayList<DoubleArray>()
            while (s[i].toInt() != 0) {
                fun u(b: ByteArray, j: Int) = b[i + j].toLong() and 255
                fun d(b: ByteArray) = u(b, 3) or (u(b, 4) shl 8) or (u(b, 5) shl 16) or (u(b, 6) shl 24)
                val scan = s[i].toInt() == 2; val n = 7 + if (scan) (u(s, 1) or (u(s, 2) shl 8)).toInt() else 0
                if (!scan && d(s) >= 4 * 48000) {
                    came = maxOf(came, t + .001 + rnd.nextDouble() * .006 + if (rnd.nextInt(60) == 0) rnd.nextDouble() * .2 else 0.0)
                    c.add((i + 7) and 0xFFFF, (came * 1e9).toLong()); c.fix(i + 7 + 2048)
                }
                if (!scan) syncs += doubleArrayOf(want, t - want)
                t += d(s) / (48e6 * (1 + (real + warm * minOf(1.0, t / 40)) / 1e6)); want += d(plain) / 48e6; i += n
            }
            // the slant a receiver fits, over the picture
            val p = syncs.filter { it[0] > 2.5 }; val mx = p.sumOf { it[0] } / p.size; val my = p.sumOf { it[1] } / p.size
            val slant = p.sumOf { (it[0] - mx) * (it[1] - my) } / p.sumOf { (it[0] - mx) * (it[0] - mx) } * 1e6
            val off = p.maxOf { kotlin.math.abs(it[1] - my - slant / 1e6 * (it[0] - mx)) } * 1e3
            said.append("  %.0f>%.0f: slant %+.0f ppm, bend %.1f ms".format(prior, real + warm, slant, off))
            assertTrue(kotlin.math.abs(slant) < (if (prior == 0.0) 200 else 100), "$m $said"); assertTrue(off < (if (prior == 0.0) 14 else 6), "$m $said")
        }
        said.toString()
    }
    private fun length(s: ByteArray): Long { var i = 0; var t = 0L
        while (s[i].toInt() != 0) { fun u(j: Int) = s[i + j].toLong() and 255
            t += u(3) or (u(4) shl 8) or (u(5) shl 16) or (u(6) shl 24); i += 7 + if (s[i].toInt() == 2) (u(1) or (u(2) shl 8)).toInt() else 0 }
        return t }
    @Test fun streamHasExactLength() {
        for (m in Mode.ALL) {
            val ops = Encoder.encode(m, testPicture(m.width, m.height), Encoder.columnsFor(m, 150))
            val s = Encoder.stream(ops); var i = 0; var t = 0L
            while (s[i].toInt() != 0) {
                fun u(j: Int) = s[i + j].toLong() and 255
                t += u(3) or (u(4) shl 8) or (u(5) shl 16) or (u(6) shl 24)
                i += 7 + if (s[i].toInt() == 2) (u(1) or (u(2) shl 8)).toInt() else 0
            }
            assertEquals(s.size - 1, i); assertEquals(ops.sumOf { it.ms } * 48000, t.toDouble(), 1.0)
        }
    }
}
class ProgressTest {
    /** The share of the picture computed from bytes and from time agrees with the scan being sent. */
    @Test fun pictureAt() {
        for (m in Mode.ALL) {
            val ops = Encoder.encode(m, testPicture(m.width, m.height), Encoder.columnsFor(m, 150)); val all = Encoder.stream(ops).size; val ms = ops.sumOf { it.ms }
            for (p in intArrayOf(1, m.periods / 2, m.periods - 1)) {
                val done = ops.take(ops.size - 1 - (m.periods - p) * m.segs.size)
                assertEquals(p / m.periods.toDouble(), Encoder.pictureAt(m, ops, (Encoder.stream(done).size - 1.0) / all, true)!!, 1e-9)
                assertEquals(p / m.periods.toDouble(), Encoder.pictureAt(m, ops, done.sumOf { it.ms } / ms, false)!!, 1e-9)
            }
            assertEquals(null, Encoder.pictureAt(m, ops, .001, false)); assertEquals(null, Encoder.pictureAt(m, ops, 1.0, true))
        }
    }
}
