package org.sstvcenter.core

import kotlin.math.abs
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Against radio/test/sky_ref.py (Skyfield): Vega, Sirius, Polaris and the sun as azimuth, elevation. */
class SkyTest {
    private val site = Observer(50.0, 15.0)
    private val tle = Tle.parse("ISS\n1 25544U 98067A   26357.96178094  .00004904  00000+0  93929-4 0  9999\n2 25544  51.6328  80.8067 0006726 160.5949 199.5297 15.49970573601178")[0]
    @Test fun starsAndSun() {
        var worst = 0.0
        for (l in """1798113600 211.809 77.254 11.163 -56.345 0.841 49.694 194.367 15.371
            1798138800 312.12 16.101 117.175 0.404 0.234 50.604 276.964 -36.866
            1798164000 29.615 5.256 216.781 15.711 359.033 49.98 69.599 -46.143
            1798189200 100.364 62.569 304.008 -45.051 0.276 49.404 152.031 11.935
            1798214400 285.008 40.811 83.906 -27.095 0.826 50.328 243.735 -8.686
            1798239600 356.12 -1.089 172.584 22.955 359.282 50.419 359.862 -63.373
            1798264800 68.892 34.727 265.108 -17.944 359.56 49.446 116.155 -8.749""".lines()) {
            val v = l.trim().split(' ').map { it.toDouble() }; val s = Sky(site, v[0].toLong() * 1000)
            for ((i, got) in listOf(s.at(279.23, 38.78), s.at(101.29, -16.72), s.at(37.95, 89.26), s.sun).withIndex()) {
                val da = (got.first - v[1 + 2 * i] + 540).mod(360.0) - 180
                worst = maxOf(worst, abs(da) * cos(Math.toRadians(got.second)), abs(got.second - v[2 + 2 * i]))
            }
        }
        println("    sky: worst error %.3f degrees".format(worst)); assertTrue(worst < .05)
    }
    @Test fun shadow() {
        val g = Sgp4(tle); val t0 = 1798113600_000L; val out = ArrayList<Int>(); var prev: Boolean? = null
        for (s in 0 until 6 * 3600 step 5) { val t = t0 + s * 1000L; val v = sunlit(g.at(t.toDouble()), t); if (prev != null && v != prev) out += if (v) s else -s; prev = v }
        println("    shadow: $out")
        val want = listOf(-2980, 5145, -8555, 10715, -14130, 16290, -19705)
        assertEquals(want.size, out.size); for ((a, b) in want.zip(out)) assertTrue(abs(a - b) <= 15, "$a $b")
    }
    /** What is called visible is lit, high enough and in the dark. */
    @Test fun visiblePasses() {
        val k = Tracker(tle, site); val p = k.passes(1798113600_000L, 168, 5.0)
        println("    ${p.size} passes in 7 days, ${p.count { it.seen != null }} visible")
        assertTrue(p.any { it.seen != null } && p.any { it.seen == null })
        for (x in p) for (t in x.aos..x.los step 5000) {
            val ok = k.lit(t) && k.look(t).el >= 10 && Sky(site, t).sun.second < -6
            assertEquals(ok, x.seen?.let { t in it } ?: false, "$t")
        }
        assertNotNull(Sky(site, p[0].aos).stars.find { it.name == "Vega" }); assertTrue(Sky(site, p[0].aos).lines.size > 100)
    }
}
