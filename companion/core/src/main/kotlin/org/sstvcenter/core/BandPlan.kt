/*
 * What the band plans of the three IARU regions say to an FM picture on a frequency. The app only warns by it:
 * a band plan is not the law, and the law of the country goes first. When in doubt a part of a band is marked, not passed.
 *
 * Sources: Region 1 VHF Handbook 10.03 (2026), Region 2 band plan (2020), Region 3 document R3-004 rev. 2 (2024).
 */
package org.sstvcenter.core

/** What a part of a band is for. The English text is translated when asked for. */
enum class Use(private val english: String) {
    FM(""),
    NARROW("This part of the band is for narrow modes, FM is too wide for it."),
    REPEATER("This part of the band is for repeaters."),
    SATELLITE("This part of the band is for satellites."),
    DIGITAL("This part of the band is for digital modes and gateways."),
    TELEVISION("This part of the band is for amateur television."),
    NATIONAL("This part of the band differs from country to country."),
    UNFILTERED("The radio is made for 2 m and 70 cm. Here it has no fitting output filter and transmits strong harmonics too. Do not transmit without an external filter, and check the band plan."),
    UNPLANNED("The app does not know the plan of this band."),
    OUT("This frequency is outside the amateur bands or too close to their edge.");
    val text get() = tr(english)
}

private class Part(val from: Long, val to: Long, val use: Use)
private fun hz(mhz: String) = mhz.toBigDecimal().movePointRight(6).toLong()

/** An IARU region. [plan]: "MHz use, MHz use, ..., MHz" a band a line, each use holding from the frequency before it to the next one. */
enum class Region(val number: Int, val spots: List<Pair<Long, String>>, plan: String) {
    ONE(1, listOf(144_500_000L to "SSTV 2 m", 433_400_000L to "SSTV 70 cm", 145_500_000L to "FM calling 2 m", 433_500_000L to "FM calling 70 cm"), """
        70 UNFILTERED 70.5
        144 NARROW 144.5 FM 144.794 DIGITAL 144.975 REPEATER 145.194 SATELLITE 145.206 FM 145.575 REPEATER 145.794 SATELLITE 146
        430 NATIONAL 432 NARROW 432.5 DIGITAL 432.6 REPEATER 433.394 FM 433.6 DIGITAL 433.8 FM 434.44 DIGITAL 434.594 REPEATER 435 SATELLITE 438 DIGITAL 438.544 FM 438.631 REPEATER 439.6 FM 439.794 DIGITAL 440
        1240 UNPLANNED 1300"""),
    TWO(2, listOf(146_520_000L to "FM calling 2 m"), """
        144 NARROW 144.36 DIGITAL 144.4 NARROW 144.5 NATIONAL 144.6 REPEATER 144.9 NARROW 145 DIGITAL 145.1 NATIONAL 145.2 REPEATER 145.5 FM 145.79 SATELLITE 146 REPEATER 146.39 FM 146.6 REPEATER 147.4 FM 147.59 REPEATER 148
        220 DIGITAL 222 NARROW 222.15 NATIONAL 222.25 REPEATER 223.38 NATIONAL 223.52 DIGITAL 223.75 NATIONAL 223.85 REPEATER 225
        420 TELEVISION 432 NARROW 433 DIGITAL 433.1 NATIONAL 435 SATELLITE 438 NATIONAL 450
        902 UNPLANNED 928
        1240 UNPLANNED 1300"""),
    THREE(3, emptyList(), """
        144 NARROW 144.035 FM 144.09 NARROW 144.11 FM 144.38 DIGITAL 144.4 FM 144.48 NARROW 144.5 FM 144.63 DIGITAL 144.65 FM 144.79 DIGITAL 144.81 FM 145.79 SATELLITE 146 FM 148
        430 FM 431.9 NARROW 432.24 FM 435 SATELLITE 438 FM 440
        1240 UNPLANNED 1300""");

    private val bands: List<List<Part>> by lazy { (LOW + plan).lines().filter { it.isNotBlank() }.map { l ->
        val w = l.trim().split(' ')
        (0 until w.size - 2 step 2).map { Part(hz(w[it]), hz(w[it + 2]), Use.valueOf(w[it + 1])) }
    } }

    /** What an FM transmission on [hz] would meet; [Use.FM] when it belongs there. */
    fun use(hz: Long): Use {
        val b = bands.find { hz - HALF >= it.first().from && hz + HALF <= it.last().to } ?: return Use.OUT
        return b.first { hz < it.to }.use
    }

    /** Whether a station at [o] clearly lies in another region. Near the borders, and on the islands between, it stays silent. */
    fun unlikely(o: Observer) = when (this) {
        ONE -> o.lon in -168.0..-40.0 || o.lon > 62 && o.lat < 35 || o.lon > 138 && o.lat < 45
        TWO -> o.lon > -20 && o.lon < 165
        THREE -> o.lon > -120 && o.lon < 40
    }

    companion object {
        fun of(number: String) = entries.find { "${it.number}" == number } ?: ONE
        /** Half of what an FM picture takes up, with some spare. */
        private const val HALF = 8_000L
        /** Without a plan: whatever it says, this radio should not transmit there as it is. */
        private const val LOW = """
        18.068 UNFILTERED 18.168
        21 UNFILTERED 21.45
        24.89 UNFILTERED 24.99
        28 UNFILTERED 29.7
        50 UNFILTERED 54
"""
    }
}
