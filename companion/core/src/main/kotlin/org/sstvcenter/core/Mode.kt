/*
 * The SSTV modes as data. Encoder and Decoder both work from the segment lists here, so a new mode is one line in Mode.ALL
 * (plus a Chan when it carries something new). Also the picture type and the colour conversion.
 */
package org.sstvcenter.core

/** What a picture scan carries. C_ALT: Robot 36's R-Y on even lines, B-Y on odd ones. Y2: PD's second line. */
enum class Chan { Y, Y2, RY, BY, C_ALT, R, G, B }

/** A piece of a period: a fixed tone, a scan of picture data, or Robot 36's alternating separator. [ms] is its length. */
sealed interface Seg { val ms: Double }
data class Tone(val hz: Double, override val ms: Double) : Seg
data class Scan(val chan: Chan, override val ms: Double) : Seg
/** Robot 36's separator: 1500 Hz before R-Y (even lines), 2300 Hz before B-Y. */
data class AltSep(override val ms: Double) : Seg

/**
 * One SSTV mode: a period between two syncs, repeated. Timings after the Dayton paper
 * (JL Barber, "Proposal for SSTV mode specifications", 2000).
 */
class Mode private constructor(
    val name: String, val vis: Int, val width: Int, val height: Int,
    /** Picture lines carried by a period. */
    val linesPerPeriod: Int,
    val segs: List<Seg>,
    /** Scottie's one-off sync after the VIS. */
    val preMs: Double = 0.0,
) {
    val periodMs = segs.sumOf { it.ms }
    val periods = height / linesPerPeriod
    val syncIndex = segs.indexOfFirst { it is Tone && it.hz == SYNC }
    val syncMs = segs[syncIndex].ms
    /** Start of the sync within the period. */
    val syncAtMs = segs.take(syncIndex).sumOf { it.ms }
    val durationS = (preMs + periodMs * periods) / 1000 + VIS_MS / 1000

    override fun toString() = name

    companion object {
        const val SYNC = 1200.0
        const val BLACK = 1500.0
        const val WHITE = 2300.0
        const val LEADER = 1900.0
        const val VIS_MS = 910.0

        private fun robot36() = listOf(Tone(SYNC, 9.0), Tone(BLACK, 3.0), Scan(Chan.Y, 88.0),
            AltSep(4.5), Tone(1900.0, 1.5), Scan(Chan.C_ALT, 44.0))
        private fun robot72() = listOf(Tone(SYNC, 9.0), Tone(BLACK, 3.0), Scan(Chan.Y, 138.0),
            Tone(BLACK, 4.5), Tone(1900.0, 1.5), Scan(Chan.RY, 69.0),
            Tone(WHITE, 4.5), Tone(1900.0, 1.5), Scan(Chan.BY, 69.0))
        private fun martin(s: Double) = listOf(Tone(SYNC, 4.862), Tone(BLACK, .572), Scan(Chan.G, s),
            Tone(BLACK, .572), Scan(Chan.B, s), Tone(BLACK, .572), Scan(Chan.R, s), Tone(BLACK, .572))
        private fun scottie(s: Double) = listOf(Tone(BLACK, 1.5), Scan(Chan.G, s), Tone(BLACK, 1.5),
            Scan(Chan.B, s), Tone(SYNC, 9.0), Tone(BLACK, 1.5), Scan(Chan.R, s))
        private fun pd(s: Double) = listOf(Tone(SYNC, 20.0), Tone(BLACK, 2.08), Scan(Chan.Y, s),
            Scan(Chan.RY, s), Scan(Chan.BY, s), Scan(Chan.Y2, s))

        val ALL = listOf(
            Mode("Robot 36", 8, 320, 240, 1, robot36()),
            Mode("Robot 72", 12, 320, 240, 1, robot72()),
            Mode("PD50", 93, 320, 256, 2, pd(.286 * 320)),
            Mode("PD90", 99, 320, 256, 2, pd(.532 * 320)),
            Mode("PD120", 95, 640, 496, 2, pd(.19 * 640)),
            Mode("PD160", 98, 512, 400, 2, pd(.382 * 512)),
            Mode("PD180", 96, 640, 496, 2, pd(.286 * 640)),
            Mode("PD240", 97, 640, 496, 2, pd(.382 * 640)),
            Mode("PD290", 94, 800, 616, 2, pd(.286 * 800)),
            Mode("Martin M1", 44, 320, 256, 1, martin(146.432)),
            Mode("Martin M2", 40, 320, 256, 1, martin(73.216)),
            Mode("Scottie S1", 60, 320, 256, 1, scottie(138.24), 9.0),
            Mode("Scottie S2", 56, 320, 256, 1, scottie(88.064), 9.0),
            Mode("Scottie DX", 76, 320, 256, 1, scottie(345.6), 9.0),
        )
        fun byVis(v: Int) = ALL.find { it.vis == v }
        fun byName(n: String) = ALL.find { it.name == n }
    }
}

/** An RGB picture, 0xRRGGBB per pixel (0xFF alpha set). */
class Picture(val width: Int, val height: Int, val argb: IntArray = IntArray(width * height) { 0xFF000000.toInt() }) {
    /** For sending: lines that are a tone of a [Melody] in every scan instead of the picture; -1 elsewhere. */
    var tones: IntArray? = null
    operator fun get(x: Int, y: Int) = argb[y * width + x]
}

/** Limited-range YCrCb of the Dayton paper, as MMSSTV uses in Robot and PD. */
internal object Color {
    fun y(r: Int, g: Int, b: Int) = 16.0 + (65.738 * r + 129.057 * g + 25.064 * b) / 256
    fun ry(r: Int, g: Int, b: Int) = 128.0 + (112.439 * r - 94.154 * g - 18.285 * b) / 256
    fun by(r: Int, g: Int, b: Int) = 128.0 + (-37.945 * r - 74.494 * g + 112.439 * b) / 256
    fun rgb(y: Float, ry: Float, by: Float): Int {
        val l = 298.082f * (y - 16); val v = ry - 128; val u = by - 128
        return pack((l + 408.583f * v) / 256, (l - 100.291f * u - 208.120f * v) / 256, (l + 516.411f * u) / 256)
    }
    fun pack(r: Float, g: Float, b: Float) =
        0xFF000000.toInt() or (c(r) shl 16) or (c(g) shl 8) or c(b)
    private fun c(v: Float) = (v + .5f).toInt().coerceIn(0, 255)
}
