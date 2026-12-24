package org.sstvcenter.core

import java.io.File
import kotlin.math.abs
import kotlin.math.log2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MelodyTest {
    /** The notes measured in the sound itself, and the picture still received around and in the stripes. */
    @Test fun heardAndReceived() = each { m ->
        Melody.entries.joinToString("\n") { t ->
            val top = m.height / 3; val lv = t.levels(m); assertTrue(top + lv.size < m.height, "$m $t does not fit")
            val pic = testPicture(m.width, m.height).also { p -> p.tones = IntArray(p.height) { lv.getOrElse(it - top) { -1 } } }
            val x = Encoder.audio(Encoder.encode(m, pic), 9600)
            val lineMs = m.periodMs / m.linesPerPeriod; val start = 1910 + m.preMs + (top / m.linesPerPeriod) * m.periodMs
            // the last scan of a period or, in PD, both halves; zero crossings against the wanted pitch
            var worst = 0.0; var tone = 0.0
            for (p in 0 until lv.size / m.linesPerPeriod - 1) {
                var at = start + p * m.periodMs
                for (s in m.segs) {
                    if (s is Scan) {
                        val line = p * m.linesPerPeriod + (if (m.linesPerPeriod == 2 && (s.chan == Chan.BY || s.chan == Chan.Y2)) 1 else 0) - top % m.linesPerPeriod
                        if (line in lv.indices) {
                            val struck = lv[line] >= Melody.STRIKE && s.chan in setOf(Chan.Y, Chan.Y2, Chan.G)
                            val hz = pitch(x, at + s.ms * (if (struck) .25 else .05), at + s.ms * .95)
                            worst = maxOf(worst, abs(1200 * log2(hz / Encoder.levelHz(lv[line] and 255)))); tone += s.ms
                        }
                    }
                    at += s.ms
                }
            }
            assertTrue(worst < 15, "$m $t: $worst cents off")
            val r = decode(noisy(x, 15.0)); assertEquals(1, r.size, "$m $t"); assertEquals(m, r[0].mode); assertTrue(r[0].complete)
            // what is received looks as the preview promised
            val shown = Picture(m.width, m.height, testPicture(m.width, m.height).argb.copyOf())
            Melody.colours(m, lv).forEachIndexed { i, (a, b) -> for (c in 0 until m.width) shown.argb[(top + i) * m.width + c] = if (c < m.width * Melody.STRIKE_WIDTH) a else b }
            val q = psnr(shown, r[0].picture); assertTrue(q > 15, "$m $t psnr $q")
            "%-11s %-20s %3d lines %5.1f s, worst %.1f cents, on the note %.0f %%, PSNR %.1f dB".format(m, t.label, lv.size, t.seconds(m), worst, tone / lineMs / lv.size * 100, q)
        }
    }
    private fun pitch(x: FloatArray, from: Double, to: Double): Double {
        var first = -1.0; var last = 0.0; var n = -1
        for (i in (from * 9.6).toInt()..(to * 9.6).toInt()) if (x[i] < 0 && x[i + 1] >= 0) { last = i + x[i] / (x[i] - x[i + 1]).toDouble(); if (n++ < 0) first = last }
        return n * 9600 / (last - first)
    }
}
