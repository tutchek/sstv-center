package org.sstvcenter.core

import java.io.File
import kotlin.test.*

/** The translations against the sources: nothing missing, nothing left over, the same placeholders in the same order. */
class LangTest {
    private val sources = listOf("src/main", "../app/src").flatMap { File(it).walk().filter { f -> f.extension == "kt" && "Test" !in f.path } }.map { it.readText() }
    private val string = "\"((?:[^\"\\\\]|\\\\.)*)\""
    private fun marks(s: String) = Regex("%[-+0-9.]*[a-z%]").findAll(s).map { it.value }.toList()
    @Test fun complete() {
        assertTrue(sources.size > 15)
        val used = sources.flatMap { s -> Regex("\\btr\\($string").findAll(s).map { it.groupValues[1].replace("\\\"", "\"") } }.toSet()
        // enums hold their English text and translate it when asked
        val labels = Melody.entries.map { it.name } .let { sources.flatMap { s -> Regex("enum class (?:Tab|Tool|Over|TxResult|Melody|Use)\\b.*?;", RegexOption.DOT_MATCHES_ALL).findAll(s)
            .flatMap { e -> Regex("[A-Z]+\\((?:-?\\d+, )?$string").findAll(e.value).map { it.groupValues[1] } } } }.filter { it.isNotEmpty() }.toSet()
        assertTrue(used.size > 180 && labels.size > 30, "${used.size} ${labels.size}")
        for (code in Lang.names.keys - "en") {
            val t = Lang.load(code)
            assertEquals(emptySet(), used + labels - t.keys, "$code: not translated")
            assertEquals(emptySet(), t.keys.filter { k -> sources.none { "\"$k\"" in it } }.toSet(), "$code: not used any more")
            for ((k, v) in t) assertEquals(marks(k), marks(v), "$code: $k")
        }
    }
    @Test fun texts() {
        try {
            assertEquals("Stopped", tr("Stopped")); assertEquals("Error +0.10 %. ", tr("Error %+.2f %%. ", .1))
            Lang.use("cs"); assertEquals("Zastaveno", Radio.TxResult.HOST.text); assertEquals("Ladím 145,5", tr("Tuning to %s", "%.1f".format(Lang.locale, 145.5))); assertEquals("Rolničky", Melody.JINGLE.label)
            Lang.use("xx"); assertEquals("en", Lang.current); assertEquals("Jingle Bells", Melody.JINGLE.label)
        } finally { Lang.use("en") }
    }
}
