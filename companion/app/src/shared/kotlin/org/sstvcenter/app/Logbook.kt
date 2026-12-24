/*
 * The log of contacts: the file (Logbook), its screen and dialog, and sending to QRZ and eQSL. Formats and answers are in core's Log.kt.
 */
package org.sstvcenter.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.sstvcenter.core.Adif
import org.sstvcenter.core.Observer
import org.sstvcenter.core.Qso
import org.sstvcenter.core.tr
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.math.abs

enum class Service(val label: String) { QRZ("QRZ"), EQSL("eQSL") }

/** The contacts, kept in an ADIF file, and their way to QRZ and eQSL. Nothing is sent unless the user asks. */
class Logbook(private val c: Center) {
    private val file = File(c.platform.dir, "denik.adi")
    /** Apart from the settings: it holds a password. */
    private val secrets = Settings(File(c.platform.privateDir, "prihlaseni.properties"))
    var qrzKey by mutableStateOf(secrets["qrz.key", ""]); private set
    var eqslUser by mutableStateOf(secrets["eqsl.user", ""]); private set
    var eqslPassword by mutableStateOf(secrets["eqsl.password", ""]); private set
    fun changeQrz(k: String) { qrzKey = k.trim().take(60); secrets["qrz.key"] = qrzKey }
    fun changeEqsl(user: String, password: String) { eqslUser = user.trim().take(40); eqslPassword = password.take(60); secrets["eqsl.user"] = eqslUser; secrets["eqsl.password"] = eqslPassword }

    /** Newest first. */
    var list by mutableStateOf(listOf<Qso>()); private set
    var note by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    fun clearNote() { if (!busy) note = "" }
    internal var qrzUrl = "https://logbook.qrz.com/api"
    internal var eqslUrl = "https://www.eQSL.cc/qslcard/ImportADIF.cfm"

    init {
        if (file.exists()) runCatching { list = Adif.parse(file.readText()).mapNotNull(Adif::qso).sortedByDescending { it.on } }
            .onFailure { note = tr("The log cannot be read: %s", it.message); file.copyTo(File(file.path + ".vadny"), true) }
    }
    @Synchronized private fun change(f: (List<Qso>) -> List<Qso>) {
        val l = f(list).sortedByDescending { it.on }
        val t = File(file.path + ".new"); t.writeText(Adif.header(APP_VERSION) + l.joinToString("") { Adif.kept(it) })
        Files.move(t.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        list = l
    }
    /** Adds the contact, or replaces the one with the same id. False: it could not be written. */
    fun save(q: Qso): Boolean = runCatching { change { l -> l.filterNot { it.id == q.id } + q }; note = "" }.onFailure { note = tr("The log cannot be saved: %s", it.message) }.isSuccess
    fun delete(q: Qso) { runCatching { change { l -> l.filterNot { it.id == q.id } } }.onFailure { note = tr("The log cannot be saved: %s", it.message) } }

    /** The contact in the draft; one already logged in the last half an hour is completed. */
    fun current(his: String = c.draft.his): Qso {
        val d = c.draft; val now = System.currentTimeMillis(); val hz = c.status?.txHz ?: 0; val since = d.since?.takeIf { now - it in 0..3 * 3600_000L } ?: now
        val q = Qso(now, since, now, his, hz, d.rsv, d.hisRsv, d.hisName.trim(), d.hisGrid, d.mode.name, c.call, c.observer?.locator() ?: "")
        val old = list.find { it.call == his && it.band == q.band && abs(now - it.off) < 1800_000L } ?: return q
        return old.copy(off = now, sent = q.sent.ifEmpty { old.sent }, rcvd = q.rcvd.ifEmpty { old.rcvd }, name = q.name.ifEmpty { old.name }, grid = q.grid.ifEmpty { old.grid })
    }

    /** The whole log for other programs. */
    fun export(): File {
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        return File(File(c.platform.dir, "denik").apply { mkdirs() }, "denik_${c.call.replace('/', '-').ifEmpty { "SSTV" }}_$day.adi")
            .apply { writeText(Adif.header(APP_VERSION) + list.reversed().joinToString("") { Adif.record(it) }) }
    }
    fun hand(save: Boolean) { runCatching { export().let { if (save) c.platform.saveAs(it) else c.platform.share(it) } }.onFailure { note = tr("The ADIF cannot be saved: %s", it.message) } }

    fun sent(q: Qso, s: Service) = if (s == Service.QRZ) q.qrz else q.eqsl
    fun ready(s: Service) = if (s == Service.QRZ) qrzKey.isNotEmpty() else eqslUser.isNotEmpty() && eqslPassword.isNotEmpty()
    fun waiting(s: Service) = list.filter { !sent(it, s) && it.whole }

    /** One contact a request, so that it is known which got through. */
    fun upload(s: Service) {
        if (busy || !ready(s)) return
        busy = true; val l = waiting(s).reversed()
        thread(isDaemon = true, name = "upload") {
            var done = 0; val bad = ArrayList<String>()
            for ((n, q) in l.withIndex()) {
                note = tr("Uploading to %s: %d of %d", s.label, n + 1, l.size)
                val a = runCatching { if (s == Service.QRZ) Adif.qrzAnswer(toQrz(q)) else Adif.eqslAnswer(toEqsl(q)) }
                    .getOrElse { Adif.Answer(false, tr("%s is not available (%s)", s.label, it.message ?: it.javaClass.simpleName), true) }
                if (a.ok) {
                    done++
                    // the entry may have been edited or deleted meanwhile
                    runCatching { change { x -> x.map { if (it.id != q.id) it else if (s == Service.QRZ) it.copy(qrz = true) else it.copy(eqsl = true) } } }.onFailure { bad += tr("The log cannot be saved: %s", it.message) }
                } else bad += if (a.stop) a.text else "${q.call}: ${a.text}"
                if (a.stop) break
            }
            note = tr("%s: %d of %d uploaded", s.label, done, l.size) + if (bad.isEmpty()) "" else ". " + bad.take(3).joinToString(". ")
            busy = false
        }
    }
    private fun post(url: String, type: String, body: ByteArray): String {
        val h = URI(url).toURL().openConnection() as HttpURLConnection
        h.connectTimeout = 15_000; h.readTimeout = 40_000; h.requestMethod = "POST"; h.doOutput = true; h.instanceFollowRedirects = false
        h.setRequestProperty("User-Agent", "SSTVCenter/$APP_VERSION"); h.setRequestProperty("Content-Type", type)
        try {
            h.outputStream.use { it.write(body) }
            val code = h.responseCode
            val t = (if (code < 400) h.inputStream else h.errorStream)?.use { it.readBytes().decodeToString() } ?: ""
            // QRZ refuses a key with 401 and says so in the text
            if (code != 200 && !t.contains("RESULT=")) throw java.io.IOException("HTTP $code")
            return t
        } finally { h.disconnect() }
    }
    private fun toQrz(q: Qso): String {
        fun e(s: String) = URLEncoder.encode(s, "UTF-8")
        return post(qrzUrl, "application/x-www-form-urlencoded", "KEY=${e(qrzKey)}&ACTION=INSERT&ADIF=${e(Adif.record(q).trim())}".toByteArray())
    }
    private fun toEqsl(q: Qso): String {
        val b = "sstv-center-${System.nanoTime()}"; val o = ByteArrayOutputStream()
        fun part(head: String, v: String) = o.write("--$b\r\nContent-Disposition: form-data; $head\r\n\r\n$v\r\n".toByteArray())
        part("name=\"EQSL_USER\"", eqslUser); part("name=\"EQSL_PSWD\"", eqslPassword)
        // without one's own locator: it would have to match the eQSL profile exactly
        part("name=\"Filename\"; filename=\"log.adi\"\r\nContent-Type: text/plain", Adif.header(APP_VERSION) + Adif.record(q, false))
        o.write("--$b--\r\n".toByteArray())
        return post(eqslUrl, "multipart/form-data; boundary=$b", o.toByteArray())
    }
}

private fun utc(p: String) = SimpleDateFormat(p, Locale.ROOT).apply { timeZone = TimeZone.getTimeZone("UTC"); isLenient = false }

@Composable
fun LogScreen(c: Center, setup: () -> Unit) {
    val b = c.log; var edit by remember { mutableStateOf<Qso?>(null) }; var ask by remember { mutableStateOf<Service?>(null) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (b.list.isEmpty()) tr("The log is empty") else tr("Contacts in the log: %d", b.list.size), style = MaterialTheme.typography.titleLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ edit = b.current("") }) { Text(tr("Add a contact")) }
                OutlinedButton({ b.hand(true) }, enabled = b.list.isNotEmpty()) { Text(tr("Download ADIF")) }
                OutlinedButton({ b.hand(false) }, enabled = b.list.isNotEmpty()) { Text("ADIF: " + c.platform.shareLabel.lowercase()) }
                for (s in Service.entries) { val n = b.waiting(s).size
                    if (b.ready(s)) OutlinedButton({ ask = s }, enabled = n > 0 && !b.busy) { Text(if (n > 0) tr("Upload to %s (%d)", s.label, n) else tr("%s: all uploaded", s.label)) } }
            }
            if (Service.entries.any { !b.ready(it) }) TextButton(setup) { Text(tr("Set up QRZ and eQSL")) }
            if (b.note.isNotEmpty()) Text(b.note, color = MaterialTheme.colorScheme.secondary)
            if (b.list.isEmpty()) Text(tr("A contact is written by itself when you send the template 73 to the other station. To write it sooner, use the button Write to the log on the tab Send."), color = MaterialTheme.colorScheme.onSurfaceVariant)
        } }
        items(b.list, key = { it.id }) { q -> Column(Modifier.fillMaxWidth().clickable { edit = q }.padding(vertical = 8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(q.call, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(utc(tr("yyyy-MM-dd HH:mm")).format(Date(q.on)) + " UTC")
            }
            Text(listOfNotNull(if (q.hz > 0) mhz(q.hz) else null, q.sstv.ifEmpty { null }, q.sent.ifEmpty { null }?.let { tr("sent %s", it) }, q.rcvd.ifEmpty { null }?.let { tr("received %s", it) }, q.name.ifEmpty { null }, q.grid.ifEmpty { null }).joinToString(", "),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val s = Service.entries.filter { b.sent(q, it) }.joinToString(", ") { it.label }
            if (!q.whole) Text(tr("Incomplete: callsign or frequency missing"), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            else if (s.isNotEmpty()) Text(tr("Uploaded to %s", s), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
        } }
    }
    edit?.let { q -> QsoDialog(c, q) { edit = null } }
    ask?.let { s -> val n = b.waiting(s).size
        AlertDialog({ ask = null }, title = { Text(tr("Upload to %s?", s.label)) }, text = { Text(tr("Contacts: %d. They cannot be taken back from the app, only deleted directly at %s.", n, s.label)) },
            confirmButton = { Button({ ask = null; b.upload(s) }) { Text(tr("Upload")) } }, dismissButton = { TextButton({ ask = null }) { Text(tr("Cancel")) } }) }
}

@Composable
fun QsoDialog(c: Center, q: Qso, close: () -> Unit) {
    val known = c.log.list.any { it.id == q.id }
    var call by remember { mutableStateOf(q.call) }; var at by remember { mutableStateOf(utc("yyyy-MM-dd HH:mm").format(Date(q.on))) }
    var f by remember { mutableStateOf(if (q.hz > 0) "%.3f".format(Locale.ROOT, q.hz / 1e6) else "") }
    var sent by remember { mutableStateOf(q.sent) }; var rcvd by remember { mutableStateOf(q.rcvd) }
    var name by remember { mutableStateOf(q.name) }; var grid by remember { mutableStateOf(q.grid) }; var sure by remember { mutableStateOf(false) }
    val hz = f.replace(',', '.').toDoubleOrNull()?.let { Math.round(it * 1e6) }?.let { if (kotlin.math.abs(it - q.hz) < 1000) q.hz else it }?.takeIf { Adif.band(it) != null }
    val on = runCatching { utc("yyyy-MM-dd HH:mm").parse(at.trim())!!.time }.getOrNull()?.let { if (it == q.on / 60000 * 60000) q.on else it }?.takeIf { it <= System.currentTimeMillis() }
    val gridOk = grid.isEmpty() || Observer.fromLocator(grid) != null
    AlertDialog(close, title = { Text(if (known) tr("Edit the contact") else tr("Write the contact")) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(call, { call = sign(it) }, Modifier.fillMaxWidth(), label = { Text(tr("Other station's callsign")) }, singleLine = true)
        OutlinedTextField(at, { at = it.take(16) }, Modifier.fillMaxWidth(), label = { Text(tr("Start, UTC")) }, singleLine = true, isError = on == null)
        OutlinedTextField(f, { f = it.take(10) }, Modifier.fillMaxWidth(), label = { Text(tr("Frequency in MHz")) }, singleLine = true, isError = hz == null)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(sent, { sent = report(it) }, Modifier.weight(1f), label = { Text(tr("RSV sent")) }, singleLine = true)
            OutlinedTextField(rcvd, { rcvd = report(it) }, Modifier.weight(1f), label = { Text(tr("RSV received")) }, singleLine = true)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(name, { name = it.take(30) }, Modifier.weight(1f), label = { Text(tr("Name")) }, singleLine = true)
            OutlinedTextField(grid, { grid = locator(it) }, Modifier.weight(1f), label = { Text(tr("Locator")) }, singleLine = true, isError = !gridOk)
        }
        if (c.call.isEmpty() && q.myCall.isEmpty()) Text(tr("Fill in your callsign in Settings first."), color = MaterialTheme.colorScheme.error)
        if (q.qrz || q.eqsl) Text(tr("The contact is uploaded already, the change stays in this log only."), color = MaterialTheme.colorScheme.secondary)
        if (known) TextButton({ if (sure) { c.log.delete(q); close() } else sure = true }) { Text(if (sure) tr("Really delete from the log") else tr("Delete"), color = MaterialTheme.colorScheme.error) }
    } }, confirmButton = { Button({
        val x = q.copy(on = on!!, off = if (known && on == q.on) q.off else maxOf(on, if (on == q.on) q.off else on), call = call, hz = hz!!, sent = sent, rcvd = rcvd, name = name.trim(), grid = grid, myCall = q.myCall.ifEmpty { c.call })
        if (c.log.save(x)) { c.draft.logged(x.call); close() }
    }, enabled = call.length >= 3 && on != null && hz != null && gridOk && (c.call.isNotEmpty() || q.myCall.isNotEmpty())) { Text(tr("Save")) } }, dismissButton = { TextButton(close) { Text(tr("Cancel")) } })
}
fun sign(s: String) = s.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' || it == '/' }.take(13)
fun report(s: String) = s.filter { it.isDigit() }.take(3)
fun locator(s: String) = s.filter { it.isLetterOrDigit() }.uppercase().take(8)

/** For the settings screen. */
@Composable
fun LogSetup(c: Center) {
    val b = c.log; var show by remember { mutableStateOf(false) }; val v = if (show) VisualTransformation.None else PasswordVisualTransformation(); val k = KeyboardOptions(keyboardType = KeyboardType.Password)
    var user by remember { mutableStateOf(b.eqslUser) }; var pass by remember { mutableStateOf(b.eqslPassword) }
    Text(tr("Log at QRZ and eQSL"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
    OutlinedTextField(b.qrzKey, { b.changeQrz(it) }, Modifier.fillMaxWidth(), label = { Text(tr("QRZ: the logbook's API key")) }, supportingText = { Text(tr("You find it at QRZ.com in the settings of your logbook. Writing by the API needs a QRZ subscription.")) }, singleLine = true, visualTransformation = v, keyboardOptions = k)
    OutlinedTextField(user, { user = it; b.changeEqsl(user, pass) }, label = { Text(tr("eQSL: user name")) }, supportingText = { Text(tr("Usually your callsign.")) }, singleLine = true)
    OutlinedTextField(pass, { pass = it; b.changeEqsl(user, pass) }, label = { Text(tr("eQSL: password")) }, singleLine = true, visualTransformation = v, keyboardOptions = k)
    TextButton({ show = !show }) { Text(if (show) tr("Hide the key and password") else tr("Show the key and password")) }
    Text(tr("The key and password stay on this device only, not encrypted. Contacts are uploaded only after you confirm it on the tab Log."), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}
