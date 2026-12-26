/*
 * The heart of the app: holds the state that the screens show and runs the radio, decoder, transmitter and pass tracker.
 * The screens (Ui.kt, Editor.kt, Logbook.kt) read its fields and call its functions; they do no work of their own.
 * Start reading at the init block at the very end: it starts the threads.
 */
package org.sstvcenter.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.sstvcenter.core.*
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URI
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** Key = value pairs in a file, written at every change. All keys are listed in docs/DEVELOPMENT.md. */
class Settings(private val f: File) {
    private val p = Properties().apply { if (f.exists()) runCatching { f.reader().use { load(it) } } }
    operator fun get(k: String, d: String) = p.getProperty(k) ?: d
    @Synchronized operator fun set(k: String, v: String) {
        p.setProperty(k, v); f.absoluteFile.parentFile?.mkdirs()
        val t = File(f.path + ".new"); t.writer().use { p.store(it, null) }
        f.delete(); t.renameTo(f)
    }
}

/** The app's state and work; the screens only show it. */
class Center(val platform: Platform) {
    val settings = Settings(File(platform.dir, "settings.properties"))
    /** The language of the app: chosen in Settings, at first the system's. */
    /** Whose band plan the warnings go by. Region 1 until the user says otherwise; the screen asks before a change. */
    var region by mutableStateOf(Region.of(settings["region", ""])); private set
    fun changeRegion(r: Region) { region = r; settings["region"] = "${r.number}" }
    var language by mutableStateOf(settings["lang", Lang.system()].also(Lang::use)); private set
    fun changeLanguage(code: String) {
        Lang.use(code); language = Lang.current; settings["lang"] = language
        // what was already said would stay in the old language
        if (rx == null) rxNote = tr("Waiting for a picture"); txNote = ""; tuneNote = ""; log.clearNote()
        if (sound) { useSound(false); useSound(true) } else if (info == null) link = tr("The radio is not connected")
        loadTle()
    }
    private val pictures = File(platform.dir, "obrazky").apply { mkdirs() }
    private val sounds = File(platform.dir, "zaznamy")

    // ---- radio ----
    var link by mutableStateOf(tr("The radio is not connected")); private set
    var info by mutableStateOf<RadioInfo?>(null); private set
    var status by mutableStateOf<RadioStatus?>(null); private set
    var level by mutableStateOf(0f); private set
    /** The radio keeps both; the last change, here or by its key 3, holds. */
    var speaker by mutableStateOf(false); private set
    var monitor by mutableStateOf(false); private set
    /** Radios before 0.5 have no monitor and do not tell what their speaker does. */
    val hasMonitor get() = (status?.sound ?: -1) >= 0
    /** The radio's clock error in ppm; kept, so that the first picture after a start is right too. null: never measured. */
    var clockPpm by mutableStateOf(settings["clock.ppm", ""].toDoubleOrNull()); private set
    private fun keepClock() {
        val p = radio?.clock?.ppm ?: return; val old = clockPpm
        if (old == null || kotlin.math.abs(p - old) > 15) { clockPpm = p; settings["clock.ppm"] = "%.0f".format(Locale.ROOT, p) }
    }
    /** While it transmits, the radio's clock runs differently (by some 0.1 %), by how much is only seen then: learned at each power. */
    private fun shiftKey(power: Int?) = "clock.tx.${power ?: "vfo"}"
    private fun txShift(power: Int?) = settings[shiftKey(power), ""].toDoubleOrNull() ?: settings["clock.tx", ""].toDoubleOrNull() ?: 0.0
    private fun learnShift(power: Int?, before: Double, onAir: Double) {
        val s = onAir - before; if (kotlin.math.abs(s) > 5000) return
        val old = settings[shiftKey(power), ""].toDoubleOrNull(); val v = "%.0f".format(Locale.ROOT, if (old == null) s else (old + s) / 2)
        settings[shiftKey(power)] = v; settings["clock.tx"] = v
    }
    @Volatile private var radio: Radio? = null
    @Volatile private var alive = true

    // ---- reception ----
    var rx by mutableStateOf<Reception?>(null); private set
    /** Changes whenever the picture did. */
    var rxTick by mutableStateOf(0); private set
    var rxNote by mutableStateOf(tr("Waiting for a picture")); private set
    var rxMode by mutableStateOf<Mode?>(null); private set
    var recording by mutableStateOf(false); private set
    /** The report measured on the last picture from the radio, and its strength; null: not known, as in a recording. */
    var rsv by mutableStateOf<String?>(null); private set
    var rxDbm by mutableStateOf<Int?>(null); private set
    private val strengths = java.util.Collections.synchronizedList(ArrayList<Int>())
    /** The report so far, and the same on the radio's screen. [end]: the picture is finished. */
    @Volatile private var live = false; private var playing = false; private var shownAt = 0L
    private fun measure(r: Reception, end: Boolean) {
        if (!live) return
        val dbm = synchronized(strengths) { if (strengths.isEmpty()) return else strengths.sorted()[strengths.size / 2] }
        rxDbm = dbm; rsv = r.rsv(dbm, status?.rxHz ?: return)
        // the radio's own screen, 17 characters
        val t = System.currentTimeMillis(); if (!end && t - shownAt < 2500 || txProgress != null) return
        shownAt = t; val m = r.mode.name.replace(" ", "")
        io { it.show(if (end) 0 else (r.periods * 100 / r.mode.periods).coerceAtLeast(1), rsv?.let { x -> "RSV $x $m" } ?: "RX $m") }
    }
    private var rec: RandomAccessFile? = null
    private val recLock = Any()
    /** Work for the "decode" thread. Only that thread touches the decoder, so everything that needs it is put here. */
    private val audio = LinkedBlockingQueue<() -> Unit>()

    private val decoder = Decoder(object : Decoder.Listener {
        override fun onStart(r: Reception) { live = !playing && !sound && info != null; strengths.clear(); rsv = null; rxDbm = null; rx = r; rxNote = if (r.fromVis) tr("Receiving %s", r.mode) else tr("Receiving %s, joined on the way", r.mode); rxTick++ }
        override fun onRows(r: Reception, fromRow: Int, toRow: Int) { measure(r, false); rxTick++ }
        override fun onEnd(r: Reception) {
            // a handful of lines is a false start, not a picture
            if (r.syncs < 10 || r.periods < r.mode.periods / 12) { if (live) io { it.show(0, "") }; live = false; rsv = null; rx = null; rxNote = tr("Waiting for a picture"); rxTick++; return }
            measure(r, true); live = false
            val f = File(pictures, "${stamp(r.startedAt)}_${r.mode.name.replace(" ", "")}.png")
            rxNote = runCatching { platform.savePng(r.picture, f); tr("Saved: %s, %d %% of the picture", r.mode, r.periods * 100 / r.mode.periods) }
                .getOrElse { tr("The picture could not be saved: %s", it.message) }
            rxTick++; loadGallery()
        }
    })

    // ---- transmission ----
    /** 1 to 7, or null for whatever the radio's VFO has. Kept between the tabs and the runs of the app. */
    var power by mutableStateOf(settings["tx.power", ""].toIntOrNull()?.takeIf { it in 1..7 }); private set
    fun choosePower(level: Int?) { power = level; settings["tx.power"] = level?.toString() ?: "" }
    var txProgress by mutableStateOf<Double?>(null); private set
    var txNote by mutableStateOf(""); private set
    /** How far down the picture the transmission is, 0..1; null before and after the picture. */
    var txLine by mutableStateOf<Float?>(null); private set

    // ---- satellite ----
    var observer by mutableStateOf(readObserver()); private set
    var tle by mutableStateOf<Tle?>(null); private set
    var tleNote by mutableStateOf(""); private set
    val passes = mutableStateListOf<Pass>()
    var look by mutableStateOf<Look?>(null); private set
    var now by mutableStateOf(System.currentTimeMillis()); private set
    var satName by mutableStateOf(settings["sat.name", "ISS"]); private set
    var satId by mutableStateOf(settings["sat.id", "25544"]); private set
    var satHz by mutableStateOf(settings["sat.hz", "145800000"].toLong()); private set
    var dopplerOn by mutableStateOf(settings["doppler", "false"] == "true"); private set
    private var doppler = Doppler(satHz.toDouble())
    /** Slow things one after another: downloads, pass predictions, writing files, commands to the radio. */
    @Volatile private var tracker: Tracker? = null
    @Volatile private var tuned = false
    private val work = Executors.newSingleThreadExecutor { Thread(it, "work").apply { isDaemon = true } }

    val draft = Draft(this)
    val log = Logbook(this)
    val gallery = mutableStateListOf<File>()
    var call by mutableStateOf(settings["call", ""]); private set
    /** The operator's name for the texts of a contact; may be empty. */
    var op by mutableStateOf(settings["op", ""]); private set

    // ---- radio ----
    /** Every 1.5 s: opens the port when there is a radio, asks it to introduce itself, and lets go of a radio that stopped answering. */
    private var portBusy = false
    private fun connectLoop() {
        while (alive) {
            if (sound) { Thread.sleep(500); continue }
            if (radio == null) {
                val l = try { platform.openRadio().also { portBusy = false } } catch (e: Exception) { portBusy = true; link = tr("The radio's port cannot be opened (%s). Is it open in another program?", e.message); null }
                if (l != null) {
                    link = tr("The radio is connected, start the SSTV Link app on it")
                    val r = Radio(l, radioEvents)
                    radio = r; r.start()
                } else if (!portBusy) link = tr("The radio is not connected")
            } else if (info == null) runCatching { radio?.refresh() }
            Thread.sleep(1500)
            // the app was left on the radio: no status any more
            if (info != null && System.currentTimeMillis() - lastStatus > 3000 && txProgress == null) {
                info = null; status = null; level = 0f; link = tr("The radio is connected, start the SSTV Link app on it")
                radio?.close(); link = tr("The radio is connected, start the SSTV Link app on it"); continue      // a jammed port works again once opened anew
            }
        }
    }
    /** What comes from the radio, on its reading thread: only short work here, the decoder has its own thread. */
    @Volatile private var lastStatus = 0L
    private val radioEvents = object : Radio.Listener {
        override fun onInfo(i: RadioInfo) {
            val first = info == null
            info = i; lastStatus = System.currentTimeMillis()
            if (i.version.startsWith("!")) { link = tr("The SSTV Link app on the radio is of another version, install the one supplied"); return }
            link = "SSTV Link ${i.version}"
            if (first) audio.offer { radio?.stream(true); tuned = false; doppler.force() }
        }
        override fun onStatus(s: RadioStatus) {
            lastStatus = System.currentTimeMillis()
            if (info == null) runCatching { radio?.refresh() }
            status = s; keepClock(); if (live && s.state == 1) strengths += s.rssi
            if (s.sound >= 0) { speaker = s.sound and 1 != 0; monitor = s.sound and 2 != 0 }
            // the app on the radio started again (a new VFO frequency): the sound and the tuning have to as well
            if (s.state == 0 && txProgress == null && info != null) { runCatching { radio?.stream(true) }; tuned = false; doppler.force() }
            if (planned != 0L && info != null && txProgress == null) applyVfo(planned)
            if (wanted != 0L && s.txHz == wanted) { wanted = 0; tuneNote = "" }
        }
        override fun onAudio(x: FloatArray) = heard(x)
        override fun onClosed(e: Throwable?) { radio = null; info = null; status = null; level = 0f; if (!sound) link = tr("The radio is not connected") }
    }
    private var sum = 0f; private var cnt = 0
    /** Sound from the radio or the microphone: to the level meter, the recording and the decoder's queue. */
    private fun heard(x: FloatArray) {
        for (v in x) sum += v * v
        cnt += x.size
        if (cnt >= 960) { level = sqrt(sum / cnt); sum = 0f; cnt = 0 }
        write(x)
        if (audio.size < 5000) audio.offer { decoder.push(x) }
    }

    // ---- test by sound: the microphone and speaker in place of the radio ----
    var sound by mutableStateOf(false); private set
    var soundIn by mutableStateOf(settings["sound.in", ""]); private set
    var soundOut by mutableStateOf(settings["sound.out", ""]); private set
    @Volatile private var port: SoundPort? = null
    @Volatile private var stopSound = false
    val ready get() = if (sound) port != null else status?.txState == 0
    fun chooseSound(input: String, output: String) {
        soundIn = input; soundOut = output; settings["sound.in"] = input; settings["sound.out"] = output
        if (sound) { useSound(false); useSound(true) }
    }
    /** Switches between the radio and the microphone with speaker. */
    fun useSound(on: Boolean) {
        if (on == sound || txProgress != null) return
        sound = on
        audio.offer { decoder.stop(); decoder.reset() }
        if (!on) { port?.let { p -> port = null; runCatching { p.close() } }; level = 0f; link = tr("The radio is not connected"); return }
        radio?.let { r -> thread(isDaemon = true) { r.close() } }
        link = tr("Sound test: opening the microphone")
        thread(isDaemon = true, name = "sound") {
            while (alive && sound && port == null) {
                val r = runCatching { platform.openSound(soundIn, soundOut) }
                val p = r.getOrNull()
                if (p == null) { link = r.exceptionOrNull()?.let { tr("The sound cannot be opened: %s", it.message) } ?: tr("Allow the app to use the microphone"); Thread.sleep(1000); continue }
                if (!sound || !alive) { p.close(); return@thread }
                port = p; link = tr("Sound test: listening to the microphone")
                val d = Decimator(); val b = FloatArray(2400)
                try {
                    while (port === p) {
                        val n = p.read(b)
                        // half duplex, as a radio: what we send ourselves is not received
                        if (n > 0 && System.currentTimeMillis() > deafUntil) heard(d.push(b, n))
                    }
                } catch (e: Exception) { if (port === p) { port = null; link = tr("The sound broke off: %s", e.message); runCatching { p.close() } } }
            }
        }
    }
    /** The transmission of the sound test. */
    @Volatile private var deafUntil = 0L
    private fun sendSound(p: SoundPort, mode: Mode, pic: Picture) {
        stopSound = false; txProgress = 0.0; txNote = tr("Sending %s by sound", mode.name)
        thread(isDaemon = true, name = "transmit") {
            val r = runCatching {
                deafUntil = Long.MAX_VALUE
                val ops = Encoder.encode(mode, pic); val x = Encoder.audio(ops, 48000); for (i in x.indices) x[i] *= .7f
                p.play(x) { n -> (n.toDouble() / x.size).let { txProgress = it; txLine = Encoder.pictureAt(mode, ops, it, false)?.toFloat() }; !stopSound }
            }
            deafUntil = System.currentTimeMillis() + 400            // what still rings in the room and the buffers
            txNote = r.exceptionOrNull()?.let { tr("Transmission failed: %s", it.message) } ?: if (stopSound) tr("Stopped") else tr("Sent")
            txProgress = null; txLine = null
        }
    }
    var tuneNote by mutableStateOf(""); private set
    @Volatile private var wanted = 0L
    /** Sets the radio's VFO, for receiving and transmitting. */
    fun setVfo(hz: Long) {
        if (txProgress != null) return
        if (dopplerOn) toggleDoppler()
        if (radio == null || info == null) { planned = hz; tuneNote = "" } else applyVfo(hz)
    }
    /** Chosen while no radio was connected; set as soon as one is. */
    var planned by mutableStateOf(0L); private set
    /** The radio confirms by a status with the new frequency (onStatus); after 6 s without one it was refused. */
    private fun applyVfo(hz: Long) {
        val r = radio ?: return; planned = 0
        if (info?.version == "0.1") { tuneNote = tr("Tuning needs SSTV Link 0.2 or later on the radio"); return }
        if (status?.txHz == hz) { tuneNote = ""; return }
        wanted = hz; tuneNote = tr("Tuning to %s", mhz(hz))
        thread(isDaemon = true) {
            runCatching { if (tuned) { r.tune(0); tuned = false }; r.vfo(hz) }
            Thread.sleep(6000)
            if (wanted == hz) { wanted = 0; tuneNote = tr("The radio did not take %s", mhz(hz)) }
        }
    }
    fun toggleSpeaker() { speaker = !speaker; sendSound() }
    fun toggleMonitor() { monitor = !monitor; sendSound() }
    private fun sendSound() { val bits = (if (speaker) 1 else 0) or (if (monitor && hasMonitor) 2 else 0); io { it.speaker(bits) } }
    /** A command to the radio, off the calling thread; without a radio nothing happens. */
    private fun io(f: (Radio) -> Unit) { val r = radio ?: return; work.execute { runCatching { f(r) } } }

    // ---- reception ----
    fun chooseMode(m: Mode?) { rxMode = m; decoder.onlyMode = m }
    fun stopReception() { audio.offer { decoder.stop() } }
    /** Decodes a recording picked by the user, by the same decoder as live sound. */
    fun decodeFile() = platform.pick(false) { s ->
        val r = runCatching { s.use { platform.decodeAudio(it) } }
        val (x, rate) = r.getOrElse { rxNote = tr("The recording cannot be read: %s", it.message ?: it); return@pick }
        rxNote = tr("Decoding the recording")
        audio.offer {
            decoder.stop(); playing = true
            try { decoder.push(resample(x, rate, decoder.rate)); decoder.push(FloatArray(decoder.rate / 2)); decoder.stop() } finally { playing = false }
            if (rxNote == tr("Decoding the recording")) rxNote = tr("No picture found in the recording")
        }
    }
    /** The WAV header is written at the end, once the length is known. */
    fun toggleRecording() = synchronized(recLock) {
        val f = rec
        if (f == null) {
            sounds.mkdirs()
            rec = RandomAccessFile(File(sounds, "${stamp(System.currentTimeMillis())}.wav"), "rw").apply { write(ByteArray(44)) }
            recording = true
        } else {
            rec = null; recording = false
            val n = (f.length() - 44).toInt()
            val h = java.io.ByteArrayOutputStream().also { Wav.write(it, FloatArray(0), 9600) }.toByteArray()
            java.nio.ByteBuffer.wrap(h).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(4, 36 + n).putInt(40, n)
            f.seek(0); f.write(h); f.close()
            rxNote = tr("Sound saved to the folder %s", sounds.path)
        }
    }
    private fun write(x: FloatArray) = synchronized(recLock) {
        val f = rec ?: return
        val b = ByteArray(2 * x.size)
        for (i in x.indices) { val v = (x[i] * 32767).toInt().coerceIn(-32768, 32767); b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() }
        f.write(b)
    }

    // ---- transmission ----
    fun pickImage() = platform.pick(true) { s ->
        val p = runCatching { s.use { platform.decodeImage(it) } }.getOrNull()
        if (p == null) txNote = tr("The picture cannot be read") else { draft.source = p; txNote = "" }
    }
    /** Sends the picture by the radio, on a thread of its own. The result is told in txNote, logged in vysilani.log, and a 73 goes into the log of contacts. */
    fun send(mode: Mode, pic: Picture, power: Int?) {
        if (txProgress != null) return
        if (sound) { port?.let { sendSound(it, mode, pic) } ?: run { txNote = tr("The sound is not open") }; return }
        val r = radio; val i = info
        if (r == null || i == null) { txNote = tr("The radio is not connected"); return }
        draft.sending(); val bye = draft.farewell
        txProgress = 0.0; txNote = tr("Preparing"); val rxPpm = clockPpm; val ppm = (rxPpm ?: 0.0) + txShift(power); val hz = status?.txHz
        thread(isDaemon = true, name = "transmit") {
            val res = runCatching {
                val ops = Encoder.encode(mode, pic, Encoder.columnsFor(mode, i.writeUs))
                val seconds = ops.sumOf { it.ms } / 1000
                txNote = tr("Sending %s", mode.name)
                r.show(0, mode.name)
                var last = 0L
                r.transmit(Encoder.stream(ops), seconds.toInt() + 5, power, ppm) { p ->
                    txProgress = p; txLine = Encoder.pictureAt(mode, ops, p, true)?.toFloat()
                    if (System.currentTimeMillis() - last > 2000) { last = System.currentTimeMillis(); r.show((p * 100).toInt(), mode.name) }
                }
            }
            val x = res.getOrNull()
            txNote = (x?.text ?: tr("Transmission failed: %s", res.exceptionOrNull()?.message)) + if (r.latePixels > 0) " " + tr("(%d late pixels)", r.latePixels) else ""
            runCatching {
                val f = txLog; if (f.length() > 200_000) f.delete()
                f.appendText("${stamp(System.currentTimeMillis())} app $APP_VERSION link ${i.version} ${mode.name} $hz Hz power ${power?.let(::powerName) ?: "VFO"} write ${i.writeUs} us clock ${rxPpm?.let { "%.0f ppm".format(Locale.ROOT, it) } ?: "not measured"} corrected ${"%.0f ppm".format(Locale.ROOT, ppm)}: ${r.trace} ${res.exceptionOrNull() ?: ""}\n")
            }
            r.txPpm?.let { if (rxPpm != null) learnShift(power, rxPpm, it) }
            if (bye != null && call.isNotEmpty() && (x == Radio.TxResult.OK || x == Radio.TxResult.UNSURE)) {
                val q = log.current(bye).copy(hz = hz ?: 0)
                if (log.save(q)) { draft.logged(bye); txNote += ". " + tr("The contact with %s is in the log.", bye) }
            }
            lastStatus = System.currentTimeMillis()
            txProgress = null; txLine = null
            if (x == Radio.TxResult.UNSURE || x == Radio.TxResult.DEAF) r.close() else runCatching { r.show(0, "") }
        }
    }
    /** One line for every transmission. */
    val txLog get() = File(platform.dir, "vysilani.log")
    fun stopSending() { stopSound = true; io { it.abort() } }
    fun exportWav(mode: Mode, pic: Picture) = work.execute {
        val f = File(sounds, "${stamp(System.currentTimeMillis())}_${mode.name.replace(" ", "")}_tx.wav")
        txNote = runCatching {
            sounds.mkdirs(); f.outputStream().use { Wav.write(it, Encoder.audio(Encoder.encode(mode, pic), 48000), 48000) }
            platform.share(f); tr("Saved: %s", f.name)
        }.getOrElse { tr("The WAV could not be saved: %s", it.message) }
    }

    // ---- satellite ----
    private fun readObserver(): Observer? = settings["qth", ""].split(' ').mapNotNull { it.toDoubleOrNull() }.let { if (it.size == 3) Observer(it[0], it[1], it[2]) else null }
    fun changeObserver(o: Observer) { observer = o; settings["qth"] = "${o.lat} ${o.lon} ${o.alt}"; recompute() }
    fun changeCall(c: String) { call = c.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' || it == '/' }.take(12); settings["call"] = call }
    fun changeOp(n: String) { op = n.filter { it.isLetter() || it in " -.'" }.trimStart().take(16); settings["op"] = op.trim() }
    fun changeSatellite(name: String, id: String, hz: Long) {
        satName = name; satId = id; satHz = hz
        settings["sat.name"] = name; settings["sat.id"] = id; settings["sat.hz"] = "$hz"
        doppler = Doppler(hz.toDouble()); tle = null; tracker = null; look = null; passes.clear()
        loadTle()
    }
    fun toggleDoppler() { dopplerOn = !dopplerOn; settings["doppler"] = "$dopplerOn"; doppler.force() }

    /** Orbital elements: from the file, downloaded when older than 12 hours. */
    fun loadTle(force: Boolean = false) = work.execute {
        val id = satId; val f = File(platform.dir, "tle-$id.txt")
        val age = System.currentTimeMillis() - f.lastModified()
        // CelesTrak asks for one download per 2 hours at most
        if (!f.exists() || age > 12 * 3600_000L || (force && age > 2 * 3600_000L)) runCatching {
            tleNote = tr("Downloading orbital elements")
            val c = URI("https://celestrak.org/NORAD/elements/gp.php?CATNR=$id&FORMAT=TLE").toURL().openConnection() as HttpURLConnection
            c.connectTimeout = 10_000; c.readTimeout = 15_000; c.setRequestProperty("User-Agent", "sstv-center")
            val t = c.inputStream.use { it.readBytes().decodeToString() }
            require(Tle.parse(t).isNotEmpty()) { tr("no elements for number %s", id) }
            f.writeText(t)
        }.onFailure { tleNote = tr("The elements cannot be downloaded: %s", it.message) }
        val t = if (f.exists()) Tle.parse(f.readText()).firstOrNull() else null
        tle = t
        if (t != null) tleNote = tr("Elements of %s", SimpleDateFormat(tr("yyyy-MM-dd HH:mm"), Locale.ROOT).format(Date(t.epoch.toLong())))
        recompute()
    }
    /** A new pass list after a change of the place, the satellite or its elements. */
    private fun recompute() { work.execute {
        val o = observer; val t = tle
        val k = if (o != null && t != null) runCatching { Tracker(t, o) }.onFailure { tleNote = it.message ?: tr("The orbit cannot be computed") }.getOrNull() else null
        tracker = k
        val l = k?.passes(System.currentTimeMillis(), 168, 5.0) ?: emptyList()
        passes.clear(); passes.addAll(l)
    } }
    /** Twice a second: where the satellite is, and the receiver retuned when Doppler correction is on. */
    private fun trackLoop() {
        while (alive) {
            Thread.sleep(500)
            now = System.currentTimeMillis()
            val l = tracker?.look(now)
            look = l
            if (passes.isNotEmpty() && passes[0].los < now) recompute()
            val r = radio
            if (r == null || info == null || txProgress != null) continue
            runCatching {
                if (dopplerOn) doppler.update(l)?.let { r.tune(it); tuned = true }
                else if (tuned) { r.tune(0); tuned = false }
            }
        }
    }

    // ---- gallery ----
    fun loadGallery() { val l = pictures.listFiles { f -> f.extension == "png" }?.sortedByDescending { it.name } ?: emptyList(); gallery.clear(); gallery.addAll(l) }
    fun useForTx(f: File) { draft.source = f.inputStream().use { platform.decodeImage(it) } }
    /** Answers the picture just received: its mode, and the picture itself in the corner. */
    fun reply() { val r = rx ?: return; draft.answering(r.startedAt); rsv?.let { draft.rsv = it }; draft.choose(r.mode); draft.insert(r.picture); draft.template(Over.ANSWER) }

    fun close() { if (recording) toggleRecording(); alive = false; port?.let { p -> port = null; runCatching { p.close() } }; radio?.close() }

    private fun stamp(t: Long) = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).format(Date(t))

    // last: the threads use everything above
    init {
        loadGallery()
        thread(isDaemon = true, name = "decode") { while (alive) runCatching { audio.take()() }.onFailure { it.printStackTrace() } }
        thread(isDaemon = true, name = "connect") { connectLoop() }
        thread(isDaemon = true, name = "track") { trackLoop() }
        loadTle()
    }
}
