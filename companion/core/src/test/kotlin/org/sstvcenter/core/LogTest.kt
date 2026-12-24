package org.sstvcenter.core

import kotlin.test.*

class LogTest {
    private val q = Qso(7, 1_798_156_800_000, 1_798_157_100_000, "DL1ABC/P", 144_500_000, "595", "585", "Jiří <EOR> Š", "JO70AA", "Robot 36", "OK1TEST", "JN79", qrz = true)
    @Test fun adif() {
        val a = Adif.record(q); println(a)
        assertTrue("<QSO_DATE:8>20261225 <TIME_ON:6>000000 " in a && "<BAND:2>2m " in a && "<FREQ:10>144.500000 " in a && "<MODE:4>SSTV " in a && "<NAME:12>Jiri <EOR> S " in a && a.endsWith("<EOR>\n"))
        assertTrue("MY_GRID" !in Adif.record(q, false))
        val back = Adif.parse(Adif.header("1") + Adif.kept(q) + Adif.kept(q.copy(id = 8, rcvd = "", qrz = false, eqsl = true)))
        assertEquals(listOf(q, q.copy(id = 8, rcvd = "", qrz = false, eqsl = true)), back.map { Adif.qso(it) })
        assertEquals("WB4WXX", Adif.parse("Test upload <ADIF_VER:4>1.00 <EOH> <BAND:3:C>30M - <CALL:6:C>WB4WXX <MODE:3:C>SSB <eor>").single()["CALL"])
    }
    @Test fun bands() = assertEquals(listOf("2m", "70cm", "10m", null, "20m"), listOf(145_800_000L, 433_400_000, 28_680_000, 0, 14_230_000).map(Adif::band))
    @Test fun answers() {
        assertTrue(Adif.qrzAnswer("RESULT=OK&LOGID=130877825&COUNT=1").ok)
        // as the server really answers
        Adif.qrzAnswer("STATUS=AUTH&RESULT=AUTH&REASON=invalid api key\n&EXTENDED=").let { assertTrue(!it.ok && it.stop && "(invalid api key)" in it.text) }
        assertTrue(Adif.qrzAnswer("STATUS=FAIL&RESULT=FAIL&REASON=Unable to add QSO to database: duplicate&EXTENDED=").ok)
        Adif.qrzAnswer("RESULT=FAIL&REASON=bad date").let { assertTrue(!it.ok && !it.stop) }; assertTrue(Adif.qrzAnswer("<html>").stop)
        val head = "<!-- Reply form eQSL.cc ADIF Real-time Interface -->\n<HTML>\n<BODY>\n   Information: Received 166 bytes<BR>\n   "
        Adif.eqslAnswer(head + "Error: No match on eQSL_User/eQSL_Pswd for date 20010503 12:25 \n</BODY>").let { assertTrue(!it.ok && it.stop && "does not know" in it.text) }
        assertTrue(Adif.eqslAnswer(head + "Result: 1 out of 1 records added<BR>").ok)
        assertTrue(Adif.eqslAnswer(head + "Warning: Y=2026 M=12 D=25 DL1ABC 2m SSTV Bad record: Duplicate<BR>Result: 0 out of 1 records added<BR>").ok)
        Adif.eqslAnswer(head + "Warning: Y=2026 M=12 D=25 Bad Mode: XX<BR>Result: 0 out of 1 records added<BR>").let { assertTrue(!it.ok && !it.stop && "Bad Mode" in it.text) }
        assertTrue(Adif.eqslAnswer("Error: The system is down until 12:00").stop)
    }
}
