/*
 * Tunes hidden in a picture. The level of a line is chosen so that its tone is a note.
 */
package org.sstvcenter.core

import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * A tune hidden in a picture: a line of one brightness is a steady tone between 1500 and 2300 Hz, 7.4 semitones in all.
 * [notes]: semitones above the lowest note and length in eighths; [eighthMs] is the tempo to come near to,
 * the tone can only change with a line.
 */
enum class Melody(private val text: String, private val eighthMs: Double, private val notes: List<Pair<Int, Int>>) {
    JINGLE("Jingle Bells", 170.0, listOf(4 to 2, 4 to 2, 4 to 4, 4 to 2, 4 to 2, 4 to 4, 4 to 2, 7 to 2, 0 to 3, 2 to 1, 4 to 8,
        5 to 2, 5 to 2, 5 to 3, 5 to 1, 5 to 2, 4 to 2, 4 to 2, 4 to 1, 4 to 1, 4 to 2, 2 to 2, 2 to 2, 4 to 2, 2 to 4, 7 to 4)),
    SILENT("Silent Night", 300.0, listOf(3 to 3, 5 to 1, 3 to 2, 0 to 6, 3 to 3, 5 to 1, 3 to 2, 0 to 6)),
    KOROBEINIKI("Korobeiniki (Tetris)", 160.0, listOf(7 to 2, 2 to 1, 3 to 1, 5 to 2, 3 to 1, 2 to 1, 0 to 2, 0 to 1, 3 to 1, 7 to 2, 5 to 1, 3 to 1,
        2 to 3, 3 to 1, 5 to 2, 7 to 2, 3 to 2, 0 to 2, 0 to 4)),
    JOY("Ode to Joy", 220.0, listOf(4 to 2, 4 to 2, 5 to 2, 7 to 2, 7 to 2, 5 to 2, 4 to 2, 2 to 2, 0 to 2, 0 to 2, 2 to 2, 4 to 2, 2 to 3, 0 to 1, 0 to 4));

    val label get() = tr(text)
    /** Lines of [mode] an eighth takes. */
    private fun step(mode: Mode) = maxOf(1, (eighthMs / lineMs(mode)).roundToInt())
    private fun lineMs(mode: Mode) = mode.periodMs / mode.linesPerPeriod
    fun lines(mode: Mode) = notes.sumOf { it.second } * step(mode)
    fun seconds(mode: Mode) = lines(mode) * lineMs(mode) / 1000

    /** Levels of the lines; those that start a note of the same pitch as the one before carry [STRIKE]. */
    fun levels(mode: Mode): IntArray {
        val low = sqrt(Mode.BLACK * Mode.WHITE) / 2.0.pow(notes.maxOf { it.first } / 24.0)
        val out = IntArray(lines(mode)); var i = 0; var last = -1
        for ((n, len) in notes) {
            val v = ((low * 2.0.pow(n / 12.0) - Mode.BLACK) * 255 / (Mode.WHITE - Mode.BLACK)).roundToInt().coerceIn(0, 255)
            for (k in 0 until len * step(mode)) out[i++] = if (k == 0 && n == last) v or STRIKE else v
            last = n
        }
        return out
    }

    companion object {
        const val STRIKE = 256
        /** A struck line begins with this share of the opposite brightness, else two equal notes would run together. */
        const val STRIKE_WIDTH = .2
        fun strike(level: Int) = if (level and 255 < 128) 255 else 0

        /** How lines [levels] of [mode] look when received: (struck part, rest). */
        fun colours(mode: Mode, levels: IntArray): List<Pair<Int, Int>> {
            val chroma = mode.segs.any { it is Scan && it.chan == Chan.Y }
            return levels.map { l ->
                val v = l and 255; val s = if (l >= STRIKE) strike(l) else v
                fun c(first: Int) = if (chroma) Color.rgb(first.toFloat(), v.toFloat(), v.toFloat()) else Color.pack(v.toFloat(), first.toFloat(), v.toFloat())
                c(s) to c(v)
            }
        }
    }
}
