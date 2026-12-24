/*
 * Satellite passes: orbital elements (Tle) -> position (Sgp4) -> direction, distance and Doppler for a place (Tracker).
 */
package org.sstvcenter.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

private const val DEG = PI / 180
private const val TWO_PI = 2 * PI

/** Two-line orbital elements, as CelesTrak publishes them. Columns are fixed by the format. */
class Tle(val name: String, val line1: String, val line2: String) {
    init {
        require(line1.startsWith("1 ") && line2.startsWith("2 ") && line1.length >= 68 && line2.length >= 68) { tr("Invalid TLE") }
        require(sum(line1) && sum(line2)) { tr("Wrong checksum in the TLE") }
    }
    val catalog = line1.substring(2, 7).trim()
    /** Unix time, ms. */
    val epoch: Double = run {
        val y = line1.substring(18, 20).trim().toInt().let { if (it < 57) 2000 + it else 1900 + it }
        java.time.LocalDate.of(y, 1, 1).toEpochDay() * 86400000.0 + (line1.substring(20, 32).trim().toDouble() - 1) * 86400000.0
    }
    val bstar = exp(line1.substring(53, 61))
    val inclo = line2.substring(8, 16).trim().toDouble() * DEG
    val nodeo = line2.substring(17, 25).trim().toDouble() * DEG
    val ecco = ("0." + line2.substring(26, 33).trim()).toDouble()
    val argpo = line2.substring(34, 42).trim().toDouble() * DEG
    val mo = line2.substring(43, 51).trim().toDouble() * DEG
    /** rad/min */
    val no = line2.substring(52, 63).trim().toDouble() * TWO_PI / 1440

    private fun exp(s: String): Double {
        val m = s.substring(0, 6).trim().replace("+", "")
        val sign = if (m.startsWith("-")) -1 else 1
        return sign * ("0." + m.trimStart('-').trim()).toDouble() * 10.0.pow(s.substring(6).trim().ifEmpty { "0" }.toInt())
    }
    private fun sum(l: String) = l.take(68).sumOf { if (it.isDigit()) it - '0' else if (it == '-') 1 else 0 } % 10 ==
        (l.getOrNull(68)?.digitToIntOrNull() ?: -1)

    companion object {
        fun parse(text: String): List<Tle> {
            val l = text.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            return l.indices.filter { l[it].startsWith("1 ") && l.getOrNull(it + 1)?.startsWith("2 ") == true }
                .mapNotNull { i -> runCatching { Tle(l.getOrNull(i - 1)?.takeIf { !it.startsWith("2 ") }?.trim() ?: "", l[i], l[i + 1]) }.getOrNull() }
        }
    }
}

/** SGP4 for near-earth orbits (period under 225 min), WGS-72, after Vallado's "Revisiting Spacetrack Report #3". */
class Sgp4(val tle: Tle) {
    // The names below are those of Vallado's paper and code, on purpose: compare with it when something is in doubt.
    private val re = 6378.135
    private val xke = 60 / sqrt(re * re * re / 398600.8)
    private val j2 = .001082616; private val j3 = -.00000253881; private val j4 = -.00000165597
    private val x2o3 = 2.0 / 3
    private val e = tle.ecco; private val i0 = tle.inclo; private val bstar = tle.bstar
    private val cosio = cos(i0); private val sinio = sin(i0)
    private val con42 = 1 - 5 * cosio * cosio; private val con41 = -con42 - cosio * cosio - cosio * cosio
    private val x1mth2 = 1 - cosio * cosio; private val x7thm1 = 7 * cosio * cosio - 1
    private val no: Double; private val ao: Double
    private val eta: Double; private val cc1: Double; private val cc4: Double; private val cc5: Double
    private val d2: Double; private val d3: Double; private val d4: Double
    private val t2cof: Double; private val t3cof: Double; private val t4cof: Double; private val t5cof: Double
    private val mdot: Double; private val argpdot: Double; private val nodedot: Double; private val nodecf: Double
    private val omgcof: Double; private val xmcof: Double; private val xlcof: Double; private val aycof: Double
    private val delmo: Double; private val sinmao: Double
    private val simple: Boolean

    init {
        val eccsq = e * e; val omeosq = 1 - eccsq; val rteosq = sqrt(omeosq); val cosio2 = cosio * cosio
        val ak = (xke / tle.no).pow(x2o3)
        val d1 = .75 * j2 * (3 * cosio2 - 1) / (rteosq * omeosq)
        var del = d1 / (ak * ak)
        val adel = ak * (1 - del * del - del * (1.0 / 3 + 134 * del * del / 81))
        del = d1 / (adel * adel)
        no = tle.no / (1 + del)
        require(TWO_PI / no < 225) { tr("Orbits with a period over 225 minutes are not supported") }
        ao = (xke / no).pow(x2o3)
        val po = ao * omeosq; val posq = po * po; val rp = ao * (1 - e)
        simple = rp < 220 / re + 1
        var sfour = 78 / re + 1; var qzms24 = ((120 - 78) / re).pow(4)
        val perige = (rp - 1) * re
        if (perige < 156) {
            val s = if (perige < 98) 20.0 else perige - 78
            qzms24 = ((120 - s) / re).pow(4); sfour = s / re + 1
        }
        val pinvsq = 1 / posq; val tsi = 1 / (ao - sfour)
        eta = ao * e * tsi
        val etasq = eta * eta; val eeta = e * eta; val psisq = abs(1 - etasq)
        val coef = qzms24 * tsi.pow(4); val coef1 = coef / psisq.pow(3.5)
        val cc2 = coef1 * no * (ao * (1 + 1.5 * etasq + eeta * (4 + etasq)) +
            .375 * j2 * tsi / psisq * con41 * (8 + 3 * etasq * (8 + etasq)))
        cc1 = bstar * cc2
        val cc3 = if (e > 1e-4) -2 * coef * tsi * (j3 / j2) * no * sinio / e else 0.0
        cc4 = 2 * no * coef1 * ao * omeosq * (eta * (2 + .5 * etasq) + e * (.5 + 2 * etasq) - j2 * tsi / (ao * psisq) *
            (-3 * con41 * (1 - 2 * eeta + etasq * (1.5 - .5 * eeta)) + .75 * x1mth2 * (2 * etasq - eeta * (1 + etasq)) * cos(2 * tle.argpo)))
        cc5 = 2 * coef1 * ao * omeosq * (1 + 2.75 * (etasq + eeta) + eeta * etasq)
        val cosio4 = cosio2 * cosio2
        val t1 = 1.5 * j2 * pinvsq * no; val t2 = .5 * t1 * j2 * pinvsq; val t3 = -.46875 * j4 * pinvsq * pinvsq * no
        mdot = no + .5 * t1 * rteosq * con41 + .0625 * t2 * rteosq * (13 - 78 * cosio2 + 137 * cosio4)
        argpdot = -.5 * t1 * con42 + .0625 * t2 * (7 - 114 * cosio2 + 395 * cosio4) + t3 * (3 - 36 * cosio2 + 49 * cosio4)
        val xhdot1 = -t1 * cosio
        nodedot = xhdot1 + (.5 * t2 * (4 - 19 * cosio2) + 2 * t3 * (3 - 7 * cosio2)) * cosio
        omgcof = bstar * cc3 * cos(tle.argpo)
        xmcof = if (e > 1e-4) -x2o3 * coef * bstar / eeta else 0.0
        nodecf = 3.5 * omeosq * xhdot1 * cc1
        t2cof = 1.5 * cc1
        xlcof = -.25 * (j3 / j2) * sinio * (3 + 5 * cosio) / (if (abs(cosio + 1) > 1.5e-12) 1 + cosio else 1.5e-12)
        aycof = -.5 * (j3 / j2) * sinio
        delmo = (1 + eta * cos(tle.mo)).pow(3); sinmao = sin(tle.mo)
        if (!simple) {
            val c1sq = cc1 * cc1
            d2 = 4 * ao * tsi * c1sq
            val temp = d2 * tsi * cc1 / 3
            d3 = (17 * ao + sfour) * temp
            d4 = .5 * temp * ao * tsi * (221 * ao + 31 * sfour) * cc1
            t3cof = d2 + 2 * c1sq
            t4cof = .25 * (3 * d3 + cc1 * (12 * d2 + 10 * c1sq))
            t5cof = .2 * (3 * d4 + 12 * cc1 * d3 + 6 * d2 * d2 + 15 * c1sq * (2 * d2 + c1sq))
        } else { d2 = 0.0; d3 = 0.0; d4 = 0.0; t3cof = 0.0; t4cof = 0.0; t5cof = 0.0 }
    }

    /** TEME position (km) and velocity (km/s) at [unixMs]: x y z vx vy vz. */
    fun at(unixMs: Double): DoubleArray {
        val t = (unixMs - tle.epoch) / 60000
        val xmdf = tle.mo + mdot * t; val argpdf = tle.argpo + argpdot * t; val nodedf = tle.nodeo + nodedot * t
        var argpm = argpdf; var mm = xmdf
        val t2 = t * t
        val nodem = nodedf + nodecf * t2
        var tempa = 1 - cc1 * t; var tempe = bstar * cc4 * t; var templ = t2cof * t2
        if (!simple) {
            val temp = omgcof * t + xmcof * ((1 + eta * cos(xmdf)).pow(3) - delmo)
            mm = xmdf + temp; argpm = argpdf - temp
            val t3 = t2 * t; val t4 = t3 * t
            tempa += -d2 * t2 - d3 * t3 - d4 * t4
            tempe += bstar * cc5 * (sin(mm) - sinmao)
            templ += t3cof * t3 + t4 * (t4cof + t * t5cof)
        }
        val am = (xke / no).pow(x2o3) * tempa * tempa
        val nm = xke / am.pow(1.5)
        val em = max(e - tempe, 1e-6)
        mm += no * templ
        val xl = mm + argpm + nodem
        val axnl = em * cos(argpm)
        val tl = 1 / (am * (1 - em * em))
        val aynl = em * sin(argpm) + tl * aycof
        val u = (xl + tl * xlcof * axnl - nodem).mod(TWO_PI)
        var eo1 = u; var sineo1 = 0.0; var coseo1 = 0.0
        for (i in 0 until 10) {
            sineo1 = sin(eo1); coseo1 = cos(eo1)
            val d = ((u - aynl * coseo1 + axnl * sineo1 - eo1) / (1 - coseo1 * axnl - sineo1 * aynl)).coerceIn(-.95, .95)
            eo1 += d
            if (abs(d) < 1e-12) break
        }
        sineo1 = sin(eo1); coseo1 = cos(eo1)
        val ecose = axnl * coseo1 + aynl * sineo1; val esine = axnl * sineo1 - aynl * coseo1
        val el2 = axnl * axnl + aynl * aynl; val pl = am * (1 - el2)
        val rl = am * (1 - ecose); val rdotl = sqrt(am) * esine / rl; val rvdotl = sqrt(pl) / rl
        val betal = sqrt(1 - el2); val tp = esine / (1 + betal)
        val sinu = am / rl * (sineo1 - aynl - axnl * tp); val cosu = am / rl * (coseo1 - axnl + aynl * tp)
        val su0 = atan2(sinu, cosu); val sin2u = 2 * cosu * sinu; val cos2u = 1 - 2 * sinu * sinu
        val temp1 = .5 * j2 / pl; val temp2 = temp1 / pl
        val mrt = rl * (1 - 1.5 * temp2 * betal * con41) + .5 * temp1 * x1mth2 * cos2u
        val su = su0 - .25 * temp2 * x7thm1 * sin2u
        val xnode = nodem + 1.5 * temp2 * cosio * sin2u
        val xinc = i0 + 1.5 * temp2 * cosio * sinio * cos2u
        val mvt = rdotl - nm * temp1 * x1mth2 * sin2u / xke
        val rvdot = rvdotl + nm * temp1 * (x1mth2 * cos2u + 1.5 * con41) / xke
        val ss = sin(su); val cs = cos(su); val sn = sin(xnode); val cn = cos(xnode); val si = sin(xinc); val ci = cos(xinc)
        val xmx = -sn * ci; val xmy = cn * ci
        val ux = xmx * ss + cn * cs; val uy = xmy * ss + sn * cs; val uz = si * ss
        val vx = xmx * cs - cn * ss; val vy = xmy * cs - sn * ss; val vz = si * cs
        val v = re * xke / 60; val r = mrt * re
        return doubleArrayOf(r * ux, r * uy, r * uz, v * (mvt * ux + rvdot * vx), v * (mvt * uy + rvdot * vy), v * (mvt * uz + rvdot * vz))
    }
}

/** Latitude and longitude in degrees, altitude in metres. */
data class Observer(val lat: Double, val lon: Double, val alt: Double = 0.0) {
    companion object {
        /** Centre of a Maidenhead locator (4, 6 or 8 characters), or null. */
        fun fromLocator(s: String): Observer? {
            val l = s.trim().uppercase()
            if (!Regex("[A-R]{2}[0-9]{2}([A-X]{2}([0-9]{2})?)?").matches(l)) return null
            var lon = (l[0] - 'A') * 20.0 - 180; var lat = (l[1] - 'A') * 10.0 - 90
            lon += (l[2] - '0') * 2; lat += (l[3] - '0')
            var w = 2.0; var h = 1.0
            if (l.length >= 6) { w = 1 / 12.0; h = 1 / 24.0; lon += (l[4] - 'A') * w; lat += (l[5] - 'A') * h }
            if (l.length == 8) { w /= 10; h /= 10; lon += (l[6] - '0') * w; lat += (l[7] - '0') * h }
            return Observer(lat + h / 2, lon + w / 2)
        }
    }
    fun locator(): String {
        val x = (lon + 180).coerceIn(0.0, 359.9999); val y = (lat + 90).coerceIn(0.0, 179.9999)
        return "${'A' + (x / 20).toInt()}${'A' + (y / 10).toInt()}${(x % 20 / 2).toInt()}${(y % 10).toInt()}" +
            "${'a' + (x % 2 * 12).toInt()}${'a' + (y % 1 * 24).toInt()}"
    }
}

/** Azimuth and elevation in degrees, range in km, range rate in km/s (negative: approaching). */
data class Look(val az: Double, val el: Double, val range: Double, val rate: Double) {
    /** What a downlink of [hz] is received on. */
    fun downlink(hz: Double) = hz * (1 - rate / 299792.458)
}
/** [seen]: when the satellite shines in a dark sky, over 10 degrees; null when it does not. */
data class Pass(val aos: Long, val los: Long, val maxAt: Long, val maxEl: Double, val aosAz: Double, val losAz: Double, val seen: LongRange? = null)

/** A satellite seen from [obs]: directions now and passes ahead. */
class Tracker(tle: Tle, private val obs: Observer) {
    private val sgp = Sgp4(tle)

    /** Satellite position turned with the earth (gmst), minus the observer's, then to east, north and up. */
    fun look(unixMs: Long): Look {
        val s = sgp.at(unixMs.toDouble())
        val g = gmst(unixMs)
        val cg = cos(g); val sg = sin(g); val w = 7.292115e-5
        val x = cg * s[0] + sg * s[1]; val y = -sg * s[0] + cg * s[1]; val z = s[2]
        val vx = cg * s[3] + sg * s[4] + w * y; val vy = -sg * s[3] + cg * s[4] - w * x; val vz = s[5]
        val la = obs.lat * DEG; val lo = obs.lon * DEG; val a = 6378.137; val f = 1 / 298.257223563
        val c = a / sqrt(1 - f * (2 - f) * sin(la) * sin(la)); val h = obs.alt / 1000
        val dx = x - (c + h) * cos(la) * cos(lo); val dy = y - (c + h) * cos(la) * sin(lo); val dz = z - (c * (1 - f) * (1 - f) + h) * sin(la)
        val r = sqrt(dx * dx + dy * dy + dz * dz)
        val e = -sin(lo) * dx + cos(lo) * dy
        val n = -sin(la) * cos(lo) * dx - sin(la) * sin(lo) * dy + cos(la) * dz
        val u = cos(la) * cos(lo) * dx + cos(la) * sin(lo) * dy + sin(la) * dz
        return Look((atan2(e, n) / DEG).mod(360.0), asin(u / r) / DEG, r, (dx * vx + dy * vy + dz * vz) / r)
    }

    /** Passes over the horizon that end after [from] and start before [from] + [hours], at least [minEl] degrees high. */
    fun passes(from: Long, hours: Int = 48, minEl: Double = 0.0): List<Pass> {
        val out = ArrayList<Pass>()
        val step = 30_000L; val stop = from + hours * 3600_000L
        var t = from
        if (look(t).el > 0) while (look(t).el > 0 && from - t < 3600_000) t -= step
        var up = false; var aos = 0L
        var prev = look(t).el
        while (t < stop || up) {
            t += step
            val el = look(t).el
            if (!up && prev <= 0 && el > 0) { up = true; aos = cross(t - step, t) }
            else if (up && el <= 0) {
                up = false
                val los = cross(t - step, t)
                var lo = aos; var hi = los
                while (hi - lo > 200) { val m1 = lo + (hi - lo) / 3; val m2 = hi - (hi - lo) / 3; if (look(m1).el < look(m2).el) lo = m1 else hi = m2 }
                val top = look(lo)
                if (top.el >= minEl) out += Pass(aos, los, lo, top.el, look(aos).az, look(los).az, seen(aos, los))
            }
            if (up && t - aos > 6 * 3600_000L) break
            prev = el
        }
        return out
    }
    /** Out of the earth's shadow. */
    fun lit(unixMs: Long) = sunlit(sgp.at(unixMs.toDouble()), unixMs)
    /** The part of the pass that can be seen by eye: over 10 degrees, satellite in the sun, sun 6 degrees under the horizon. */
    private fun seen(aos: Long, los: Long): LongRange? {
        val l = (aos..los step 5000).filter { look(it).el >= 10 && lit(it) && Sky(obs, it).sun.second < -6 }
        return if (l.isEmpty()) null else l.first()..l.last()
    }
    /** When the horizon is crossed between two times, to 50 ms, by halving. */
    private fun cross(a0: Long, b0: Long): Long {
        var a = a0; var b = b0; val rising = look(b).el > 0
        while (b - a > 50) { val m = (a + b) / 2; if ((look(m).el > 0) == rising) b = m else a = m }
        return b
    }
}
