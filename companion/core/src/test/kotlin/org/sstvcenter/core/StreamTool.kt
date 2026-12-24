package org.sstvcenter.core

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Exchanges files with radio/test/emu.py: SSTV_EMU=dir. "out" writes the streams, "in" decodes what the emulated radio sent. */
class StreamTool {
    private val dir = System.getenv("SSTV_EMU")?.let(::File)
    private val modes = listOf("Robot 36", "Martin M2", "PD50")
    @Test fun out() {
        dir ?: return
        for (n in modes) {
            val m = Mode.byName(n)!!; val ops = Encoder.encode(m, testPicture(m.width, m.height), Encoder.columnsFor(m, 150))
            File(dir, "$n.stream").writeBytes(Encoder.stream(ops))
        }
    }
    @Test fun back() {
        dir ?: return
        for (n in modes) for (kind in listOf("tx", "rx")) {
            val f = File(dir, "$n.$kind.wav"); if (!f.exists()) continue
            val (x, rate) = f.inputStream().use { Wav.read(it) }
            val r = decodeRecording(x, rate); val m = Mode.byName(n)!!
            assertEquals(1, r.size, "$n $kind")
            val q = psnr(testPicture(m.width, m.height), r[0].picture)
            println("EMU $n $kind: ${r[0].periods}/${m.periods} PSNR %.1f dB, clock %.0f ppm".format(q, r[0].clockPpm))
            assertTrue(q > 18)
        }
    }
}
