/*
 * A contact and what the log needs of it: ADIF writing and reading, and the answers of QRZ and eQSL.
 * No files and no network here; those are in the app's Logbook.kt.
 */
package org.sstvcenter.core

import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A contact. [on], [off]: ms, UTC. [sstv]: the picture's mode. [qrz], [eqsl]: already there. */
data class Qso(
    val id: Long, val on: Long, val off: Long, val call: String, val hz: Long, val sent: String = "", val rcvd: String = "",
    val name: String = "", val grid: String = "", val sstv: String = "", val myCall: String = "", val myGrid: String = "",
    val qrz: Boolean = false, val eqsl: Boolean = false,
) {
    val band get() = Adif.band(hz)
    /** What an entry cannot do without. */
    val whole get() = call.length >= 3 && band != null && myCall.isNotEmpty()
}

/** The log's exchange format, https://adif.org */
object Adif {
    private val bands = listOf("160m" to 1_800_000L..2_000_000L, "80m" to 3_500_000L..4_000_000L, "60m" to 5_060_000L..5_450_000L, "40m" to 7_000_000L..7_300_000L,
        "30m" to 10_100_000L..10_150_000L, "20m" to 14_000_000L..14_350_000L, "17m" to 18_068_000L..18_168_000L, "15m" to 21_000_000L..21_450_000L,
        "12m" to 24_890_000L..24_990_000L, "10m" to 28_000_000L..29_700_000L, "6m" to 50_000_000L..54_000_000L, "4m" to 70_000_000L..71_000_000L,
        "2m" to 144_000_000L..148_000_000L, "1.25m" to 222_000_000L..225_000_000L, "70cm" to 420_000_000L..450_000_000L, "33cm" to 902_000_000L..928_000_000L, "23cm" to 1_240_000_000L..1_300_000_000L)
    fun band(hz: Long) = bands.find { hz in it.second }?.first

    private fun utc(p: String) = SimpleDateFormat(p, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }
    /** ADIF is plain ASCII: accents go. */
    fun ascii(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).filter { it.code in 32..126 }

    fun header(version: String) = "SSTV Center\n" + tag("ADIF_VER", "3.1.4") + tag("PROGRAMID", "SSTV Center") + tag("PROGRAMVERSION", version) + "<EOH>\n"
    private fun tag(n: String, v: String) = if (v.isEmpty()) "" else "<$n:${v.length}>$v "

    /** For other programs. [grid]: with one's own locator. */
    fun record(q: Qso, grid: Boolean = true) = buildString {
        fun t(n: String, v: String) = append(tag(n, ascii(v)))
        t("CALL", q.call); t("QSO_DATE", utc("yyyyMMdd").format(Date(q.on))); t("TIME_ON", utc("HHmmss").format(Date(q.on)))
        t("QSO_DATE_OFF", utc("yyyyMMdd").format(Date(q.off))); t("TIME_OFF", utc("HHmmss").format(Date(q.off)))
        t("BAND", q.band ?: ""); t("FREQ", String.format(Locale.ROOT, "%.6f", q.hz / 1e6)); t("MODE", "SSTV")
        t("RST_SENT", q.sent); t("RST_RCVD", q.rcvd); t("NAME", q.name); t("GRIDSQUARE", q.grid)
        t("STATION_CALLSIGN", q.myCall); if (grid) t("MY_GRIDSQUARE", q.myGrid); t("COMMENT", q.sstv)
        append("<EOR>\n")
    }

    /** The app's own file: the same with what ADIF has no field for, accents included. */
    fun kept(q: Qso) = record(q).removeSuffix("<EOR>\n") + tag("APP_SSTVCENTER_ID", "${q.id}") + tag("APP_SSTVCENTER_NAME", q.name) +
        tag("QRZCOM_QSO_UPLOAD_STATUS", if (q.qrz) "Y" else "") + tag("EQSL_QSL_SENT", if (q.eqsl) "Y" else "") + "<EOR>\n"

    /** Records as field name in capitals -> value. */
    fun parse(s: String): List<Map<String, String>> {
        val out = ArrayList<Map<String, String>>(); var r = HashMap<String, String>()
        val tags = Regex("<([A-Za-z0-9_]+)(?::(\\d+)(?::[^>]*)?)?>"); var i = 0
        while (true) {
            val m = tags.find(s, i) ?: break; i = m.range.last + 1
            val n = m.groupValues[1].uppercase(); val len = m.groupValues[2].toIntOrNull()
            when {
                n == "EOH" -> r = HashMap()
                n == "EOR" -> { if (r.isNotEmpty()) out += r; r = HashMap() }
                len != null -> { val e = minOf(s.length, i + len); r[n] = s.substring(i, e); i = e }
            }
        }
        return out
    }
    fun qso(r: Map<String, String>): Qso? {
        fun at(d: String?, t: String?): Long? = if (d == null || t == null) null else runCatching { utc("yyyyMMddHHmmss").parse(d + t.padEnd(6, '0'))!!.time }.getOrNull()
        val on = at(r["QSO_DATE"], r["TIME_ON"]) ?: return null
        return Qso(r["APP_SSTVCENTER_ID"]?.toLongOrNull() ?: on, on, at(r["QSO_DATE_OFF"], r["TIME_OFF"]) ?: on, r["CALL"] ?: return null,
            Math.round((r["FREQ"]?.toDoubleOrNull() ?: 0.0) * 1e6), r["RST_SENT"] ?: "", r["RST_RCVD"] ?: "", r["APP_SSTVCENTER_NAME"] ?: r["NAME"] ?: "", r["GRIDSQUARE"] ?: "",
            r["COMMENT"] ?: "", r["STATION_CALLSIGN"] ?: "", r["MY_GRIDSQUARE"] ?: "", r["QRZCOM_QSO_UPLOAD_STATUS"] == "Y", r["EQSL_QSL_SENT"] == "Y")
    }

    /** A service's answer. [stop]: no other contact would get through either. */
    data class Answer(val ok: Boolean, val text: String = "", val stop: Boolean = false)

    /** https://www.qrz.com/docs/logbook/QRZLogbookAPI.html */
    fun qrzAnswer(s: String): Answer {
        fun f(n: String) = Regex("(?:^|&)$n=(.*?)(?=&[A-Z_]+=|$)", RegexOption.DOT_MATCHES_ALL).find(s.trim())?.groupValues?.get(1)?.trim()
        val r = f("RESULT"); val why = f("REASON") ?: ""
        return when {
            r == "OK" || r == "REPLACE" || why.contains("duplicate", true) -> Answer(true)
            r == "AUTH" || why.contains("api key", true) || why.contains("subscription", true) || why.contains("privilege", true) -> Answer(false, tr("QRZ refused access, check the key and the subscription") + if (why.isEmpty()) "" else " ($why)", true)
            r == "FAIL" -> Answer(false, "QRZ: ${why.ifEmpty { tr("the entry was not taken") }}")
            else -> Answer(false, tr("QRZ's answer makes no sense"), true)
        }
    }
    /** https://www.eqsl.cc/qslcard/ImportADIF.txt */
    fun eqslAnswer(s: String): Answer {
        val t = s.replace(Regex("(?i)<br[^>]*>"), "\n").replace(Regex("<[^>]*>"), " ")
        fun line(k: String) = t.lines().map { it.trim() }.find { it.startsWith("$k:") }?.substringAfter(':')?.trim()
        val n = Regex("Result:\\s*(\\d+) out of (\\d+) records? added").find(t)?.groupValues?.get(1)?.toInt()
        val bad = line("Error"); val warn = line("Warning")
        return when {
            n != null && n > 0 -> Answer(true)
            warn != null && warn.contains("duplicate", true) -> Answer(true)
            bad != null && bad.contains("No match on eQSL_User", true) -> Answer(false, tr("eQSL does not know this user name and password, or the account was not valid on the date of the contact"), true)
            bad != null -> Answer(false, "eQSL: $bad", true)
            warn != null -> Answer(false, "eQSL: $warn")
            else -> Answer(false, tr("eQSL's answer makes no sense"), true)
        }
    }
}
