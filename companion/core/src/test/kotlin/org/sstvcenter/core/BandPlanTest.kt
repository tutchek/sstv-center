package org.sstvcenter.core

import kotlin.test.*

class BandPlanTest {
    private fun use(r: Region, mhz: Double) = r.use(Math.round(mhz * 1e6))
    @Test fun offeredFrequenciesPass() { for (r in Region.entries) for ((hz, n) in r.spots) assertEquals(Use.FM, r.use(hz), "$r $n") }
    @Test fun parts() {
        for ((mhz, one, two, three) in listOf(
            listOf(144.3, Use.NARROW, Use.NARROW, Use.FM), listOf(144.5, Use.FM, Use.NATIONAL, Use.FM), listOf(144.8, Use.DIGITAL, Use.REPEATER, Use.DIGITAL),
            listOf(145.5, Use.FM, Use.FM, Use.FM), listOf(145.65, Use.REPEATER, Use.FM, Use.FM), listOf(145.8, Use.SATELLITE, Use.SATELLITE, Use.SATELLITE),
            listOf(146.52, Use.OUT, Use.FM, Use.FM), listOf(223.5, Use.OUT, Use.NATIONAL, Use.OUT), listOf(433.4, Use.FM, Use.NATIONAL, Use.FM),
            listOf(433.5, Use.FM, Use.NATIONAL, Use.FM), listOf(435.0, Use.SATELLITE, Use.SATELLITE, Use.SATELLITE), listOf(446.0, Use.OUT, Use.NATIONAL, Use.OUT),
            listOf(70.45, Use.UNFILTERED, Use.OUT, Use.OUT), listOf(29.6, Use.UNFILTERED, Use.UNFILTERED, Use.UNFILTERED), listOf(51.51, Use.UNFILTERED, Use.UNFILTERED, Use.UNFILTERED),
            listOf(156.8, Use.OUT, Use.OUT, Use.OUT), listOf(121.5, Use.OUT, Use.OUT, Use.OUT), listOf(1296.5, Use.UNPLANNED, Use.UNPLANNED, Use.UNPLANNED)))
            assertEquals(listOf(one, two, three), Region.entries.map { use(it, mhz as Double) }, "$mhz")
    }
    /** The signal is as wide as its sidebands: right at the edge it is already outside. */
    @Test fun edges() { assertEquals(Use.OUT, use(Region.ONE, 144.0)); assertEquals(Use.OUT, use(Region.ONE, 145.995)); assertEquals(Use.OUT, use(Region.THREE, 147.995)); assertEquals(Use.FM, use(Region.THREE, 147.99)) }
    @Test fun regions() {
        assertEquals(Region.ONE, Region.of("")); assertEquals(Region.THREE, Region.of("3"))
        for ((grid, r) in listOf("JO70" to 1, "KG33" to 1, "KO85" to 1, "FN31" to 2, "GF05" to 2, "DM12" to 2, "PM95" to 3, "QF56" to 3, "MK82" to 3))
            for (x in Region.entries) assertEquals(x.number != r, x.unlikely(Observer.fromLocator(grid)!!), "$grid $x")
    }
}
