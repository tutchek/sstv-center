/*
 * Stars, the sun and the earth's shadow for the map of a pass. The catalogue is the resource sky.txt:
 * "s ra dec magnitude name" is a star, "l ra dec ra dec ..." a line of a constellation.
 */
package org.sstvcenter.core

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

private const val DEG = PI / 180
/** Days from J2000. */
private fun days(unixMs: Long) = unixMs / 86400000.0 + 2440587.5 - 2451545.0

/** Greenwich mean sidereal time, rad. */
internal fun gmst(unixMs: Long): Double {
    val tu = days(unixMs) / 36525
    return ((67310.54841 + (3155760000.0 + 8640184.812866) * tu + .093104 * tu * tu - 6.2e-6 * tu * tu * tu) * DEG / 240).mod(2 * PI)
}

/** Direction to the sun, equator of date (Astronomical Almanac's low precision formula, 0.01 degrees). */
internal fun sun(unixMs: Long): DoubleArray {
    val n = days(unixMs); val g = (357.529 + .98560028 * n) * DEG
    val l = (280.459 + .98564736 * n + 1.915 * sin(g) + .020 * sin(2 * g)) * DEG; val e = (23.439 - 3.6e-7 * n) * DEG
    return doubleArrayOf(cos(l), cos(e) * sin(l), sin(e) * sin(l))
}

/** Whether something at [p] (km from the earth's centre) is out of the earth's shadow. */
internal fun sunlit(p: DoubleArray, unixMs: Long): Boolean {
    val s = sun(unixMs); val a = p[0] * s[0] + p[1] * s[1] + p[2] * s[2]
    return a > 0 || sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2] - a * a) > 6371
}

/** [name] only for the brightest. */
class StarAt(val az: Double, val el: Double, val mag: Double, val name: String)

/** The stars and the sun over [o] at one moment. Directions as (azimuth, elevation) in degrees, without refraction. */
class Sky(private val o: Observer, unixMs: Long) {
    private val th = gmst(unixMs) + o.lon * DEG
    private val T = days(unixMs) / 36525
    private fun local(x: Double, y: Double, z: Double): Pair<Double, Double> {
        val a = cos(th) * x + sin(th) * y; val e = -sin(th) * x + cos(th) * y; val la = o.lat * DEG
        val n = -sin(la) * a + cos(la) * z; val u = cos(la) * a + sin(la) * z
        return (atan2(e, n) / DEG).mod(360.0) to asin(u.coerceIn(-1.0, 1.0)) / DEG
    }
    /** From J2000 coordinates in degrees. */
    fun at(ra: Double, dec: Double): Pair<Double, Double> {
        // precession since 2000
        val z = 2306.2181 / 3600 * DEG * T; val t = 2004.3109 / 3600 * DEG * T
        val r = ra * DEG + z; val d = dec * DEG
        val x = cos(d) * cos(r); val y = cos(d) * sin(r); val w = sin(d)
        val x1 = cos(t) * x - sin(t) * w; val w1 = sin(t) * x + cos(t) * w
        return local(cos(z) * x1 - sin(z) * y, sin(z) * x1 + cos(z) * y, w1)
    }
    val sun = sun(unixMs).let { local(it[0], it[1], it[2]) }
    val stars get() = catalogue.map { s -> at(s.ra, s.dec).let { StarAt(it.first, it.second, s.mag, s.name) } }
    /** The constellations' figures. */
    val lines get() = figures.map { l -> l.map { at(it.first, it.second) } }

    private class Star(val ra: Double, val dec: Double, val mag: Double, val name: String)
    companion object {
        private val data by lazy { Sky::class.java.getResourceAsStream("/org/sstvcenter/core/sky.txt")!!.bufferedReader().readLines().map { it.split(' ') } }
        private val catalogue by lazy { data.filter { it[0] == "s" }.map { Star(it[1].toDouble(), it[2].toDouble(), it[3].toDouble(), it.drop(4).joinToString(" ")) } }
        private val figures by lazy { data.filter { it[0] == "l" }.map { l -> l.drop(1).map(String::toDouble).chunked(2).map { it[0] to it[1] } } }
    }
}
