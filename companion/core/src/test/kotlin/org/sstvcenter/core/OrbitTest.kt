package org.sstvcenter.core

import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class OrbitTest {
    /** Positions from the reference implementation (python sgp4, WGS-72): see radio/test/sgp4_ref.py. */
    @Test fun matchesReference() {
        val rows = javaClass.getResource("/sgp4_ref.csv")!!.readText().lines().filter { it.isNotBlank() }
        var worst = 0.0
        for (l in rows) {
            val f = l.split(';')
            val v = Sgp4(Tle("", f[0], f[1])).at(f[2].toDouble())
            val r = f.drop(3).map { it.toDouble() }
            worst = maxOf(worst, sqrt((0..2).sumOf { (v[it] - r[it]) * (v[it] - r[it]) }))
            assertTrue((3..5).all { abs(v[it] - r[it]) < 1e-5 }, l)
        }
        println("SGP4: ${rows.size} positions, worst error ${"%.6f".format(worst * 1000)} m")
        assertTrue(worst < 1e-3)
    }
    @Test fun passesAndDoppler() {
        val tle = Tle("ISS", "1 25544U 98067A   26357.96178094  .00004904  00000+0  93929-4 0  9999", "2 25544  51.6328  80.8067 0006726 160.5949 199.5297 15.49970573601178")
        val t = Tracker(tle, Observer(50.08, 14.42, 250.0))
        val p = t.passes(tle.epoch.toLong(), 48)
        // independent list: radio/test/passes_ref.py (minutes after the epoch, highest elevation)
        val ref = listOf(11.6 to .5, 103.5 to 18.5, 199.3 to 72.3, 296.1 to 64.2, 393.0 to 78.7, 489.8 to 20.7, 588.5 to 1.4,
            1495.7 to 12.3, 1591.0 to 52.6, 1687.7 to 67.4, 1784.6 to 83.4, 1881.4 to 29.9, 1979.1 to 5.1)
        assertEquals(ref.size, p.size)
        for ((q, r) in p.zip(ref)) { assertEquals(r.first, (q.aos - tle.epoch) / 60000, .25); assertEquals(r.second, q.maxEl, .3) }
        for (q in p) {
            assertTrue(abs(t.look(q.aos).el) < .05 && abs(t.look(q.los).el) < .05 && q.los - q.aos in 30_000..700_000)
            // the range rate against the range's difference
            val m = q.aos + 60_000
            assertEquals((t.look(m + 500).range - t.look(m - 500).range), t.look(m).rate, 2e-3)
        }
        val best = p.maxBy { it.maxEl }
        val shift = t.look(best.aos).downlink(145.8e6) - 145.8e6
        println("best pass ${best.maxEl} deg, shift at AOS $shift Hz")
        assertTrue(shift in 3000.0..3700.0)
    }
    @Test fun locator() {
        val o = Observer.fromLocator("JO70FC")!!
        assertEquals("JO70fc", o.locator()); assertTrue(abs(o.lat - 50.1) < .05 && abs(o.lon - 14.46) < .05)
        assertEquals(null, Observer.fromLocator("ZZ99"))
    }
}
