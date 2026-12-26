/*
 * The screens, in Compose. One function per tab: RxScreen, TxScreen, PassScreen, GalleryScreen, SetupScreen; the log has its own file.
 * All state worth keeping is in Center or Draft; "remember" here holds only what may be forgotten when the tab changes.
 */
package org.sstvcenter.app

import androidx.compose.foundation.layout.BoxWithConstraints
import org.sstvcenter.core.Sky
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.drawText
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sstvcenter.core.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private val Dark = darkColorScheme(
    primary = Color(0xFF8FD0B5), onPrimary = Color(0xFF00382A), primaryContainer = Color(0xFF1F4A3C), onPrimaryContainer = Color(0xFFBFEBD8),
    secondary = Color(0xFFE5B567), onSecondary = Color(0xFF3F2D05), secondaryContainer = Color(0xFF2A3A35), onSecondaryContainer = Color(0xFFD5E5DE),
    background = Color(0xFF101614), surface = Color(0xFF101614), surfaceVariant = Color(0xFF202A27),
    surfaceContainer = Color(0xFF18201D), surfaceContainerHighest = Color(0xFF222C28), surfaceContainerHigh = Color(0xFF1D2623),
    onSurface = Color(0xFFE2E9E5), onBackground = Color(0xFFE2E9E5), onSurfaceVariant = Color(0xFFA9B8B1), error = Color(0xFFFF9A8A), outline = Color(0xFF5B6B64),
)

/** The power levels 1 to 7 as the radio itself shows them. */
fun powerName(level: Int) = listOf("L1", "L2", "L3", "L4", "L5", "M", "H")[level - 1]
fun mhz(hz: Long, digits: Int = 3) = String.format(Lang.locale, "%.${digits}f MHz", hz / 1e6)
private fun time(t: Long, p: String = "HH:mm") = SimpleDateFormat(p, Lang.locale).format(Date(t))
private fun compass(az: Double) = tr("N NE E SE S SW W NW").split(' ')[((az + 22.5) / 45).toInt() % 8]
private fun left(ms: Long): String { val s = abs(ms) / 1000; return if (s >= 3600) "${s / 3600} h ${s % 3600 / 60} min" else "%d:%02d".format(s / 60, s % 60) }

/** The tabs in their order. To add one: a value here and a line in App. */
private enum class Tab(private val text: String) { RX("Receive"), TX("Send"), PASS("Passes"), GALLERY("Gallery"), LOG("Log"), SETUP("Settings"); val label get() = tr(text) }

@Composable
fun App(c: Center) = MaterialTheme(Dark) { key(c.language) {
    var tab by remember { mutableStateOf(Tab.RX) }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            RadioBar(c)
            SecondaryScrollableTabRow(tab.ordinal, edgePadding = 8.dp) { Tab.entries.forEach { Tab(tab == it, { tab = it }, text = { Text(it.label, maxLines = 1) }) } }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    Tab.RX -> RxScreen(c) { tab = Tab.TX }
                    Tab.TX -> TxScreen(c)
                    Tab.PASS -> PassScreen(c) { tab = Tab.SETUP }
                    Tab.GALLERY -> GalleryScreen(c) { tab = Tab.TX }
                    Tab.LOG -> LogScreen(c) { tab = Tab.SETUP }
                    Tab.SETUP -> SetupScreen(c)
                }
            }
        }
    }
} }

@Composable
private fun RadioBar(c: Center) = Row(Modifier.fillMaxWidth().padding(16.dp, 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    val on = c.info != null
    Box(Modifier.size(10.dp).background(if (on || c.sound && c.ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small))
    Column(Modifier.weight(1f)) {
        val s = c.status
        if (s == null) Text(c.link) else {
            Text(mhz(s.rxHz, 5), style = MaterialTheme.typography.titleLarge)
            Text("${c.link}, ${s.rssi} dBm" + if (s.lost > 0) ", " + tr("sound dropouts: %d", s.lost) else "", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (c.tuneNote.isNotEmpty()) Text(c.tuneNote, color = MaterialTheme.colorScheme.secondary)
    }
    if (on) TextButton({ c.toggleSpeaker() }) { Text(if (c.speaker) tr("Mute") else tr("Listen")) }
}

/** The frequency and its choice; [tx] is what the radio transmits on, which Doppler correction does not touch. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FrequencyField(c: Center, tx: Boolean) {
    var open by remember { mutableStateOf(false) }
    val s = c.status; val enabled = !c.sound && c.txProgress == null
    val value = when {
        c.sound -> tr("Sound test, no radio")
        !tx && c.dopplerOn -> tr("%s, %s with Doppler correction", mhz(c.satHz), c.satName)
        c.planned != 0L -> tr("%s, to be set once the radio is connected", mhz(c.planned))
        s == null -> tr("Choose")
        else -> (if (tx) s.txHz else s.rxHz).let { mhz(it, if (it % 1000 == 0L) 3 else 5) }
    }
    Box {
        OutlinedTextField(value, {}, Modifier.fillMaxWidth(), readOnly = true, enabled = enabled, singleLine = true,
            label = { Text(if (tx) tr("Transmit frequency") else tr("Receive frequency")) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) })
        Box(Modifier.matchParentSize().clickable(enabled, onClickLabel = tr("Change the frequency")) { open = true })
    }
    if (open) TuneDialog(c, tx) { open = false }
}

@Composable
private fun Shot(c: Center, p: Picture, tick: Int, modifier: Modifier = Modifier) {
    val b = remember(p, tick) { c.platform.bitmap(p) }
    Image(b, null, modifier.aspectRatio(p.width / p.height.toFloat()), contentScale = ContentScale.Fit)
}

@Composable
private fun RxScreen(c: Center, toTx: () -> Unit) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
    val r = c.rx
    Box(Modifier.widthIn(max = 800.dp).fillMaxWidth()) { FrequencyField(c, false) }
    Box(Modifier.widthIn(max = 800.dp).fillMaxWidth(), Alignment.Center) {
        if (r != null) Shot(c, r.picture, c.rxTick, Modifier.fillMaxWidth())
        else Box(Modifier.fillMaxWidth().aspectRatio(4 / 3f).background(Color.Black), Alignment.Center) {
            Text(if (c.info == null && !c.sound) tr("Connect the radio or open a recording") else tr("Listening"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Column(Modifier.widthIn(max = 800.dp).fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        c.rxTick // redraw with the picture
        Text(c.rxNote, style = MaterialTheme.typography.titleMedium)
        if (r != null && !r.done) {
            LinearProgressIndicator({ r.periods.toFloat() / r.mode.periods }, Modifier.fillMaxWidth())
            Text(tr("Line %d of %d, sync %d %%", r.periods * r.mode.linesPerPeriod, r.mode.height, (r.quality * 100).toInt()), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        c.rsv?.let { Text("RSV $it" + (c.rxDbm?.let { d -> ", " + tr("signal %d dBm", d) } ?: ""), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary) }
        if (c.info != null || c.sound) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Sound level"), Modifier.width(120.dp)); LinearProgressIndicator({ (c.level * 3).coerceIn(0f, 1f) }, Modifier.weight(1f))
        }
        ModeField(tr("Picture mode"), c.rxMode?.name ?: tr("Detect by itself"), listOf<Mode?>(null) + Mode.ALL, { it?.name ?: tr("Detect by itself") }) { c.chooseMode(it) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (r != null && r.done) Button({ c.reply(); toTx() }) { Text(tr("Reply")) }
            if (r != null && !r.done) OutlinedButton({ c.stopReception() }) { Text(tr("End the picture")) }
            OutlinedButton({ c.toggleRecording() }, enabled = c.info != null || c.sound || c.recording) { Text(if (c.recording) tr("Stop recording") else tr("Record the sound")) }
            OutlinedButton({ c.decodeFile() }) { Text(tr("Open a recording")) }
        }
    }
}

@Composable
private fun <T> Choice(label: String, items: List<T>, text: (T) -> String, enabled: Boolean = true, pick: (T) -> Unit) = Box {
    var open by remember { mutableStateOf(false) }
    OutlinedButton({ open = true }, enabled = enabled) { Text(label) }
    DropdownMenu(open, { open = false }) { items.forEach { DropdownMenuItem({ Text(text(it)) }, { open = false; pick(it) }) } }
}

@Composable
private fun TxScreen(c: Center) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
    val d = c.draft; val mode = d.mode
    val power = c.power; val powerText = power?.let { tr("Power %s", powerName(it)) } ?: tr("Power as the VFO")
    var ask by remember { mutableStateOf(false) }; var entry by remember { mutableStateOf<org.sstvcenter.core.Qso?>(null) }
    val busy = c.txProgress != null
    val measurer = rememberTextMeasurer(); val r = remember(measurer) { Renderer(measurer) }
    val base = remember(d.source, mode, d.fill) { c.platform.bitmap(c.platform.fit(d.source, mode.width, mode.height, d.fill)) }
    val image = remember(base, mode, d.items) { r.render(base, d.items, mode) }
    Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        FrequencyField(c, true)
        (if (c.planned != 0L) c.planned else c.status?.txHz)?.takeIf { !c.sound }?.let { warning(c, it) }?.let { Warning(it) }
        ModeField(tr("Picture mode"), mode.name, Mode.ALL, { "${it.name}   ${it.width} × ${it.height}   ${it.durationS.toInt() + 1} s" }, !busy) { d.choose(it) }
        Editor(c, d, !busy, image, r)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ c.pickImage() }, enabled = !busy) { Text(tr("Choose a photo")) }
            if (d.source != null) FilterChip(d.fill, { d.fill = !d.fill }, { Text(tr("Crop to fill")) }, enabled = !busy)
            c.rx?.takeIf { it.done }?.let { x -> OutlinedButton({ d.insert(x.picture) }, enabled = !busy) { Text(tr("Insert the received picture")) } }
            if (!busy) Choice(d.items.filterIsInstance<Tune>().lastOrNull()?.let { tr("Tune: %s", it.melody.label) } ?: tr("Hide a tune"), listOf<Melody?>(null) + Melody.entries,
                { m -> m?.let { "${it.label}   ${it.seconds(mode).toInt() + 1} s" } ?: tr("No tune") }) { d.hide(it) }
        }
        Text(tr("Contact"), style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(d.his, { d.changeHis(sign(it)) }, Modifier.weight(1f), label = { Text(tr("Other station's callsign")) }, singleLine = true, enabled = !busy)
            OutlinedTextField(d.rsv, { d.rsv = report(it) }, Modifier.width(100.dp), label = { Text("RSV") }, singleLine = true, enabled = !busy)
        }
        c.rsv?.takeIf { it != d.rsv && c.rx?.done == true }?.let { v -> OutlinedButton({ d.report(v) }, enabled = !busy) { Text(tr("Use the measured RSV %s", v)) } }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Over.entries.forEach { o -> FilledTonalButton({ d.template(o) }, enabled = !busy && (o == Over.CQ || d.his.isNotEmpty())) { Text(o.label) } }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(d.hisRsv, { d.hisRsv = report(it) }, Modifier.weight(.8f), label = { Text(tr("RSV received"), maxLines = 1) }, singleLine = true)
            OutlinedTextField(d.hisName, { d.hisName = it.take(30) }, Modifier.weight(1f), label = { Text(tr("Name"), maxLines = 1) }, singleLine = true)
            OutlinedTextField(d.hisGrid, { d.hisGrid = locator(it) }, Modifier.weight(1f), label = { Text(tr("Locator"), maxLines = 1) }, singleLine = true)
        }
        OutlinedButton({ entry = c.log.current() }, enabled = d.his.length >= 3) { Text(tr("Write to the log")) }
        entry?.let { QsoDialog(c, it) { entry = null } }
        if (c.call.isEmpty()) Text(tr("Transmitting needs an amateur radio licence. Fill in your callsign in Settings."), color = MaterialTheme.colorScheme.secondary)
        val s = c.status
        if (!c.sound && s != null) FilterChip(c.monitor, { c.toggleMonitor() }, { Text(if (c.hasMonitor) tr("Monitor while transmitting") else tr("Monitor while transmitting (SSTV Link 0.5 or later)")) }, enabled = c.hasMonitor)
        if (busy) {
            LinearProgressIndicator({ (c.txProgress ?: 0.0).toFloat() }, Modifier.fillMaxWidth())
            Button({ c.stopSending() }, colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, Color.Black)) { Text(tr("Stop the transmission")) }
        } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button({ if (c.sound) c.send(mode, r.picture(image, d.items), null) else ask = true }, enabled = c.ready) { Text(if (c.sound) tr("Send by sound") else if (s == null) tr("Transmit") else tr("Transmit on %s", mhz(s.txHz))) }
            if (!c.sound) Choice(powerText, listOf<Int?>(null) + (1..7), { it?.let(::powerName) ?: tr("As the VFO") }) { c.choosePower(it) }
            OutlinedButton({ c.exportWav(mode, r.picture(image, d.items)) }) { Text(tr("Save as WAV")) }
        }
        if (!busy && s != null && s.txState != 0) Text(Radio.TxResult.of(s.txState).text, color = MaterialTheme.colorScheme.secondary)
        if (!busy && !c.sound && s != null && c.clockPpm == null) Text(tr("Measuring the radio's clock, it takes about 20 seconds. A picture sent earlier may be slanted."), color = MaterialTheme.colorScheme.secondary)
        if (c.txNote.isNotEmpty()) Text(c.txNote)
        // keyed by the frequency: turning the radio's knob meanwhile takes the consent back
        val warn = s?.let { warning(c, it.txHz) }; var sure by remember(ask, s?.txHz) { mutableStateOf(false) }
        if (ask && s != null) AlertDialog({ ask = false }, title = { Text(tr("Transmit %s on %s?", mode.name, mhz(s.txHz))) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                Text(tr("The radio will transmit for %d seconds without a break. You can stop it here or by the EXIT key on the radio.", mode.durationS.toInt() + 2) + " $powerText.")
                if (c.call.isEmpty()) Text(tr("Only a licensed radio amateur may transmit, on frequencies and with a power allowed by the law of the country. No callsign is filled in in Settings."), color = MaterialTheme.colorScheme.secondary)
                if (warn != null) {
                    Warning(warn)
                    Row(Modifier.clickable { sure = !sure }, verticalAlignment = Alignment.CenterVertically) { Checkbox(sure, { sure = it }); Text(tr("I may transmit here by my licence and the law of the country")) }
                }
            } },
            confirmButton = { Button({ ask = false; c.send(mode, r.picture(image, d.items), power) }, enabled = warn == null || sure) { Text(tr("Transmit")) } }, dismissButton = { TextButton({ ask = false }) { Text(tr("Cancel")) } })
    }
}

/** A labelled choice that looks like one. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun <T> ModeField(label: String, value: String, items: List<T>, text: (T) -> String, enabled: Boolean = true, pick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(open, { if (enabled) open = it }) {
        OutlinedTextField(value, {}, Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled).fillMaxWidth(), readOnly = true, enabled = enabled,
            label = { Text(label) }, trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) }, singleLine = true)
        ExposedDropdownMenu(open, { open = false }) { items.forEach { DropdownMenuItem({ Text(text(it)) }, { open = false; pick(it) }) } }
    }
}

/** The region with the parts of the world in it, so that nobody takes another one by mistake. */
private fun regionName(r: Region) = when (r) {
    Region.ONE -> tr("Region 1: Europe, Africa, Middle East, former USSR")
    Region.TWO -> tr("Region 2: North and South America")
    Region.THREE -> tr("Region 3: southern and eastern Asia, Australia, Oceania")
}

/** Why one should not transmit an FM picture on [hz], or null when the band plan has nothing against it. */
private fun warning(c: Center, hz: Long): String? = c.region.use(hz).takeIf { it != Use.FM }?.let { tr("Warning: %s", it.text) + " " + tr("(IARU Region %d)", c.region.number) }

@Composable
private fun Warning(text: String) = Text(text, color = MaterialTheme.colorScheme.error)

@Composable
private fun TuneDialog(c: Center, tx: Boolean, close: () -> Unit) {
    var f by remember { mutableStateOf("") }
    val hz = f.replace(',', '.').toDoubleOrNull()?.takeIf { it in 18.0..1300.0 }?.let { Math.round(it * 1e5) * 10 }
    AlertDialog(close, title = { Text(tr("Frequency")) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(4.dp)) {
        c.region.spots.forEach { (v, n) -> TextButton({ c.setVfo(v); close() }, Modifier.fillMaxWidth()) { Text(mhz(v), Modifier.weight(1f)); Text(if (n.startsWith("FM")) tr(n) else n) } }
        if (!tx) TextButton({ if (!c.dopplerOn) c.toggleDoppler(); close() }, Modifier.fillMaxWidth()) { Text(mhz(c.satHz), Modifier.weight(1f)); Text(tr("%s, receive only", c.satName)) }
        OutlinedTextField(f, { f = it.take(10) }, Modifier.fillMaxWidth(), label = { Text(tr("Other, in MHz")) }, singleLine = true, isError = f.isNotEmpty() && hz == null)
        if (tx) hz?.let { warning(c, it) }?.let { Warning(it) }
        if (tx && c.region.spots.none { it.second.startsWith("SSTV") }) Text(tr("The band plan of this region names no frequency for SSTV on VHF and UHF. Ask the radio club of your country."), style = MaterialTheme.typography.bodySmall)
        Text(tr("Sets the radio's VFO to simplex FM without a tone, for receiving and transmitting."), style = MaterialTheme.typography.bodySmall)
    } }, confirmButton = { Button({ hz?.let(c::setVfo); close() }, enabled = hz != null) { Text(tr("Tune")) } }, dismissButton = { TextButton(close) { Text(tr("Cancel")) } })
}

@Composable
private fun PassScreen(c: Center, setup: () -> Unit) {
    if (c.observer == null) { Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Text(tr("Your location is needed to compute the passes.")); Button(setup) { Text(tr("Enter the location")) } }; return }
    var pick by remember { mutableStateOf<Long?>(null) }                 // its start; null: the next one
    val next = c.passes.firstOrNull(); val shown = c.passes.find { it.aos == pick } ?: next
    val k = remember(c.tle, c.observer) { c.tle?.let { t -> runCatching { Tracker(t, c.observer!!) }.getOrNull() } }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            Text(c.satName, style = MaterialTheme.typography.titleLarge)
            if (next != null) Text(if (c.now < next.aos) tr("Rises in %s", left(next.aos - c.now)) else tr("Sets in %s", left(next.los - c.now)), color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.titleMedium)
            c.look?.let { l -> Text(tr("Now: azimuth %d° %s, elevation %d°, %s km, Doppler %+.2f kHz", l.az.toInt(), compass(l.az), l.el.toInt(), l.range.toInt(), (l.downlink(c.satHz.toDouble()) - c.satHz) / 1000)) }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Switch(c.dopplerOn, { c.toggleDoppler() })
                Text(if (c.dopplerOn) tr("The radio listens to %s on %s with Doppler correction", c.satName, mhz(c.satHz)) else tr("The radio listens on its VFO"))
            }
        }
        if (shown != null && k != null) item { BoxWithConstraints(Modifier.fillMaxWidth()) {
            if (maxWidth > 760.dp) Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) { SkyMap(c, shown, k, Modifier.weight(1.4f).widthIn(max = 620.dp)); PassDetail(c, shown, k, Modifier.weight(1f)) }
            else Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { SkyMap(c, shown, k, Modifier.fillMaxWidth()); PassDetail(c, shown, k, Modifier.fillMaxWidth()) }
        } }
        item { Text(tr("Passes for 7 days"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium) }
        if (c.passes.isEmpty()) item { Text(if (c.tle == null) c.tleNote.ifEmpty { tr("Waiting for orbital elements") } else tr("No pass over 5°")) }
        items(c.passes) { p ->
            Row(Modifier.fillMaxWidth().background(if (p == shown) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent, MaterialTheme.shapes.small).clickable { pick = p.aos }.padding(8.dp, 10.dp), Arrangement.spacedBy(12.dp)) {
                Text(time(p.aos, tr("EEE d MMM")), Modifier.width(80.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("${time(p.aos)}–${time(p.los)}", Modifier.width(96.dp))
                Text("${p.maxEl.toInt()}°", Modifier.width(36.dp), color = if (p.maxEl >= 30) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                Text("${compass(p.aosAz)} → ${compass(p.losAz)}", Modifier.width(72.dp))
                if (p.seen != null) Text(tr("visible"), color = Lit)
            }
        }
        item { Text(tr("Times some days ahead may shift by tens of seconds, the station corrects its orbit now and then.") + " ${c.tleNote}", Modifier.padding(top = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
}
private val Lit = Color(0xFFFFD54A)

/** Where to look and what to expect on the dial through the pass. */
@Composable
private fun PassDetail(c: Center, p: Pass, k: Tracker, m: Modifier) = Column(m, Arrangement.spacedBy(6.dp)) {
    Text(time(p.aos, tr("EEEE d MMMM")), style = MaterialTheme.typography.titleMedium)
    for ((n, t) in listOf(tr("Rise") to p.aos, tr("Highest") to p.maxAt, tr("Set") to p.los)) {
        val l = remember(p, k, t) { k.look(t) }
        Column { Text("$n ${time(t, "HH:mm:ss")}, ${compass(l.az)} ${l.az.toInt()}°" + if (t == p.maxAt) ", " + tr("%d° above the horizon", l.el.toInt()) else "")
            Text(tr("receive on %s", mhz(l.downlink(c.satHz.toDouble()).toLong(), 4)), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
    }
    val seen = p.seen
    if (seen != null) Text(tr("Visible to the eye %s–%s, yellow on the map", time(seen.first, "HH:mm:ss"), time(seen.last, "HH:mm:ss")), color = Lit)
    else Text(if (remember(p) { Sky(c.observer!!, p.maxAt).sun.second } >= -6) tr("Not visible to the eye, the sky is light") else tr("Not visible to the eye, it flies in the earth's shadow or low"))
}

/** The sky as seen lying on one's back, head to the north: east is on the left. The stars are those of the pass, or of now while it lasts. */
@Composable
private fun SkyMap(c: Center, p: Pass, k: Tracker, m: Modifier) {
    val o = c.observer ?: return
    val live = c.now in p.aos..p.los; val at = if (live) c.now / 20000 * 20000 else p.maxAt
    val sky = remember(o, at) { Sky(o, at) }; val stars = remember(sky) { sky.stars.filter { it.el > 0 } }; val figures = remember(sky) { sky.lines }
    val track = remember(p, k) { (0..90).map { p.aos + (p.los - p.aos) * it / 90 }.map { t -> Triple(t, k.look(t), p.seen?.contains(t) == true) } }
    val marks = remember(p, k) { (p.aos / 60000 + 1..p.los / 60000).map { it * 60000 }.map { it to k.look(it) } }
    val text = rememberTextMeasurer(); val path = MaterialTheme.colorScheme.primary; val rim = MaterialTheme.colorScheme.outline
    val day = sky.sun.second > -6
    Column(m) {
        Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
            val pad = 22.dp.toPx(); val r = size.minDimension / 2 - pad; val u = 1.dp.toPx()
            fun at(az: Double, el: Double): Offset { val d = r * ((90 - el) / 90).toFloat(); val a = Math.toRadians(az); return Offset(center.x - d * sin(a).toFloat(), center.y - d * cos(a).toFloat()) }
            val taken = ArrayList<androidx.compose.ui.geometry.Rect>()
            fun label(s: String, at: Offset, color: Color, sp: Int, mid: Boolean = false) {
                val l = text.measure(s, androidx.compose.ui.text.TextStyle(color = color, fontSize = sp.sp)); val x = if (mid) at.x - l.size.width / 2 else if (at.x + l.size.width > size.width) at.x - l.size.width - 12 * u else at.x
                val b = androidx.compose.ui.geometry.Rect(x, at.y - l.size.height / 2, x + l.size.width, at.y + l.size.height / 2)
                if (taken.any { it.overlaps(b) }) return
                taken += b; drawText(l, topLeft = b.topLeft)
            }
            drawCircle(if (day) Color(0xFF24466B) else Color(0xFF060B1C), r)
            clipPath(Path().apply { addOval(androidx.compose.ui.geometry.Rect(center, r)) }) {
                for (l in figures) l.zipWithNext { a, b -> if (a.second > -15 && b.second > -15) drawLine(Color(0x557FA8D8), at(a.first, a.second), at(b.first, b.second), u) }
                for (e in listOf(30.0, 60.0)) drawCircle(Color(0x33FFFFFF), r * ((90 - e) / 90).toFloat(), style = Stroke(u))
                for (s in stars) drawCircle(Color.White.copy(alpha = (if (day) .6f else 1f) * (1.05f - s.mag.toFloat() * .13f).coerceIn(.35f, 1f)), u * (3.2f - .55f * s.mag.toFloat()).coerceIn(.7f, 4f), at(s.az, s.el))
                if (sky.sun.second > 0) drawCircle(Color(0xFFFFC107), 9 * u, at(sky.sun.first, sky.sun.second))
            }
            drawCircle(rim, r, style = Stroke(1.5f * u))
            for (a in listOf(0.0, 90.0, 180.0, 270.0)) label(compass(a), at(a, -9.0 * 90 / (r / u) * 1.3), rim, 14, true)
            track.zipWithNext { a, b -> drawLine(if (a.third && b.third) Lit else path, at(a.second.az, a.second.el.coerceAtLeast(0.0)), at(b.second.az, b.second.el.coerceAtLeast(0.0)), (if (a.third && b.third) 4 else 3) * u, cap = androidx.compose.ui.graphics.StrokeCap.Round) }
            // the minutes; the times where there is room
            var last: Offset? = null
            for ((t, l) in marks) { val q = at(l.az, l.el); drawCircle(Color.White, 3 * u, q)
                if (last == null || (q - last!!).getDistance() > 34 * u) { label(time(t), q + Offset(8 * u, 9 * u), Color.White, 11); last = q } }
            for (s in stars) if (s.name.isNotEmpty() && s.el > 4) label(s.name, at(s.az, s.el) + Offset(6 * u, 0f), Color(0xFFB8C7E0), 10)
            val now = if (live) c.look else null
            if (now != null && now.el > 0) { drawCircle(Color.Black, 9 * u, at(now.az, now.el)); drawCircle(Color(0xFFFF5252), 7 * u, at(now.az, now.el)) }
            else track.last().second.let { e -> // the way it flies
                val q = at(e.az, 0.0); val z = track[track.size - 6].second.let { at(it.az, it.el) }; val a = kotlin.math.atan2(q.y - z.y, q.x - z.x)
                for (s in listOf(2.6f, -2.6f)) drawLine(path, q, q + Offset(kotlin.math.cos(a + s), kotlin.math.sin(a + s)) * (12 * u), 3 * u) }
        }
        Text(tr("Looking up, east is on the left. The sky at %s.", time(at)) + if (day) " " + tr("It is light, no stars will be seen.") else "", color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun GalleryScreen(c: Center, toTx: () -> Unit) {
    var open by remember { mutableStateOf<File?>(null) }
    fun load(f: File): Picture? = runCatching { f.inputStream().use { c.platform.decodeImage(it) } }.getOrNull()
    val f = open
    if (f != null) Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        val p = remember(f) { load(f) }
        if (p != null) Shot(c, p, 0, Modifier.widthIn(max = 800.dp).fillMaxWidth())
        Text(f.nameWithoutExtension.replace('_', ' '))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ open = null }) { Text(tr("Back")) }
            OutlinedButton({ c.platform.share(f) }) { Text(c.platform.shareLabel) }
            OutlinedButton({ c.useForTx(f); toTx() }) { Text(tr("Transmit")) }
        }
        return
    }
    if (c.gallery.isEmpty()) { Text(tr("No pictures received yet. They are saved here by themselves."), Modifier.padding(16.dp)); return }
    LazyVerticalGrid(GridCells.Adaptive(160.dp), contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(c.gallery, key = { it.name }) { g ->
            Column(Modifier.clickable { open = g }) {
                val b by produceState<ImageBitmap?>(null, g) { value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { load(g)?.let(c.platform::bitmap) } }
                Box(Modifier.fillMaxWidth().aspectRatio(4 / 3f).background(Color.Black)) { b?.let { Image(it, null, Modifier.fillMaxSize()) } }
                Text(g.nameWithoutExtension.replace('_', ' '), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun SetupScreen(c: Center) = Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp).widthIn(max = 640.dp), Arrangement.spacedBy(12.dp)) {
    Text("SSTV Center $APP_VERSION", style = MaterialTheme.typography.titleMedium)
    Text(if (c.sound) tr("Sound test, the radio is not used") else c.info?.let { tr("SSTV Link %s runs on the radio", it.version.removePrefix("!")) } ?: tr("The radio is not connected"), color = MaterialTheme.colorScheme.onSurfaceVariant)
    ModeField(tr("Language"), Lang.names[c.language] ?: c.language, Lang.names.keys.toList(), { Lang.names.getValue(it) }, c.txProgress == null) { c.changeLanguage(it) }
    OutlinedTextField(c.call, { c.changeCall(it) }, label = { Text(tr("Callsign")) }, singleLine = true)
    OutlinedTextField(c.op, { c.changeOp(it) }, label = { Text(tr("Operator's name")) }, supportingText = { Text(tr("Optional. Goes into the templates CQ call and Answer.")) }, singleLine = true)
    var loc by remember(c.observer) { mutableStateOf(c.observer?.locator() ?: "") }
    val o = Observer.fromLocator(loc)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(loc, { loc = it.take(8) }, Modifier.width(180.dp), label = { Text(tr("Locator")) }, singleLine = true, isError = loc.isNotEmpty() && o == null)
        Button({ o?.let { c.changeObserver(it.copy(alt = c.observer?.alt ?: 250.0)) } }, enabled = o != null) { Text(tr("Use")) }
        c.platform.locate?.let { f -> OutlinedButton({ f { p -> p?.let(c::changeObserver) } }) { Text(tr("From GPS")) } }
    }
    var newRegion by remember { mutableStateOf<Region?>(null) }
    ModeField(tr("Band plan"), regionName(c.region), Region.entries, ::regionName) { if (it != c.region) newRegion = it }
    c.observer?.let { if (c.region.unlikely(it)) Warning(tr("Your locator lies in another region.")) }
    Text(tr("Transmit only with an amateur radio licence and on frequencies allowed in your country. The app warns by the IARU band plan, which does not replace the law."), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    newRegion?.let { r -> AlertDialog({ newRegion = null }, title = { Text(tr("Change the band plan?")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(regionName(r)); Text(tr("Frequencies that are amateur ones there may belong to other services elsewhere. Choose the region you transmit from."))
            if (c.observer?.let(r::unlikely) == true) Warning(tr("Your locator lies in another region."))
        } }, confirmButton = { Button({ c.changeRegion(r); newRegion = null }) { Text(tr("Change")) } }, dismissButton = { TextButton({ newRegion = null }) { Text(tr("Cancel")) } }) }
    Text(tr("Satellite"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
    var name by remember { mutableStateOf(c.satName) }; var id by remember { mutableStateOf(c.satId) }; var f by remember { mutableStateOf("%.3f".format(Locale.ROOT, c.satHz / 1e6)) }
    OutlinedTextField(name, { name = it.take(20) }, label = { Text(tr("Title")) }, singleLine = true)
    OutlinedTextField(id, { v -> id = v.filter { it.isDigit() }.take(9) }, label = { Text(tr("NORAD number")) }, singleLine = true)
    OutlinedTextField(f, { f = it.take(10) }, label = { Text(tr("Frequency in MHz")) }, singleLine = true)
    val hz = f.replace(',', '.').toDoubleOrNull()?.takeIf { it in 18.0..1300.0 }?.let { Math.round(it * 1e6) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ hz?.let { c.changeSatellite(name.ifBlank { id }, id, it) } }, enabled = hz != null && id.isNotEmpty()) { Text(tr("Save the satellite")) }
        OutlinedButton({ name = "ISS"; id = "25544"; f = "145.800"; c.changeSatellite("ISS", "25544", 145_800_000) }) { Text(tr("Back to the ISS")) }
        OutlinedButton({ c.loadTle(true) }) { Text(tr("Update the elements")) }
    }
    Text(c.tleNote, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(tr("The radio's clock"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
    Text(c.clockPpm?.let { tr("Error %+.2f %%. It is measured on reception by itself and transmissions are corrected by it.", it / 1e4) } ?: tr("Not measured yet. Just leave the radio connected for about 20 seconds with the SSTV Link app running."), color = MaterialTheme.colorScheme.onSurfaceVariant)
    LogSetup(c)
    Text(tr("Sound test"), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Switch(c.sound, { c.useSound(it) }, enabled = c.txProgress == null); Text(tr("Use the microphone and speaker instead of the radio"))
    }
    Text(tr("Switch it on on two devices side by side, or in two windows on one computer. What one sends the other receives. The radio is not used."), color = MaterialTheme.colorScheme.onSurfaceVariant)
    val ins = remember { c.platform.soundInputs() }; val outs = remember { c.platform.soundOutputs() }
    if (ins.isNotEmpty()) ModeField(tr("Microphone"), c.soundIn.ifEmpty { tr("Default") }, listOf("") + ins, { it.ifEmpty { tr("Default") } }, c.txProgress == null) { c.chooseSound(it, c.soundOut) }
    if (outs.isNotEmpty()) ModeField(tr("Speaker"), c.soundOut.ifEmpty { tr("Default") }, listOf("") + outs, { it.ifEmpty { tr("Default") } }, c.txProgress == null) { c.chooseSound(c.soundIn, it) }
    if (c.txLog.exists()) OutlinedButton({ c.platform.share(c.txLog) }) { Text(tr("Record of transmissions: %s", c.platform.shareLabel.lowercase())) }
    Text(tr("The app's data: %s", c.platform.dir.path), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}
