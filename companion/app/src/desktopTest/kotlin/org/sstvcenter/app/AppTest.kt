package org.sstvcenter.app

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import org.jetbrains.skia.EncodedImageFormat
import org.sstvcenter.core.*
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The radio's side of docs/PROTOCOL.md; audio runs [speed] times real time. */
/** [clock]: transmits in real time by a clock that many ppm off; null: as fast as it goes. */
class FakeRadio(private val audio: FloatArray, private val speed: Int, private val clock: Double? = null, private val jamAt: Int = Int.MAX_VALUE) : SerialLink {
    private val out = LinkedBlockingQueue<ByteArray>()
    @Volatile private var open = true
    @Volatile var streaming = false
    @Volatile var tuned = 0; val received = java.io.ByteArrayOutputStream()
    @Volatile private var tx = false
    private var started = false
    private val parser = Wire.Parser(::got)
    private fun u32(v: Int) = intArrayOf(v and 255, v shr 8 and 255, v shr 16 and 255, v ushr 24)
    init { thread(isDaemon = true) { while (open) { status(); Thread.sleep(100) } } }
    @Volatile var vfo = 14550000
    private fun rx() = if (tuned != 0) tuned else vfo
    private fun status() { out += Wire.frame(Wire.STATUS, if (tx) 2 else if (streaming) 1 else 0, -97 and 255, 255, *u32(rx()), *u32(vfo), 0, 0, sound) }
    /** As kept in the radio; [sounds]: what the companion asked for. */
    val shown = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var sound = 1; val sounds = java.util.concurrent.CopyOnWriteArrayList<Int>()
    private fun got(t: Int, p: ByteArray, len: Int) { when (t) {
        Wire.PING -> if (p[0].toInt() == 1) out += Wire.frame(Wire.HELLO, 1, 0, 5, 5, *u32(rx()), *u32(vfo), 0, 150, 0, 0, 8, *IntArray(11))
        Wire.TUNE -> tuned = (p[0].toInt() and 255) or (p[1].toInt() and 255 shl 8) or (p[2].toInt() and 255 shl 16) or (p[3].toInt() and 255 shl 24)
        Wire.VFO -> { vfo = (p[0].toInt() and 255) or (p[1].toInt() and 255 shl 8) or (p[2].toInt() and 255 shl 16) or (p[3].toInt() and 255 shl 24); tuned = 0; streaming = false }   // started again
        Wire.STREAM -> { streaming = p[0].toInt() == 1; if (streaming && !started) { started = true; thread(isDaemon = true) { play() } } }
        Wire.SPEAKER -> { sound = p[0].toInt(); sounds += sound }
        Wire.TXBEGIN -> { received.reset(); tx = true; out += Wire.frame(Wire.CREDIT, 0, 0, 0, 0); thread(isDaemon = true) { transmit() } }
        Wire.ABORT -> tx = false
        Wire.INFO -> { val s = p.copyOfRange(1, len).decodeToString(); assertTrue(s.length <= 17, s); if (shown.lastOrNull() != s) shown += s }
        Wire.TXDATA -> synchronized(received) { assertTrue(received.size() - used <= 2048 - (len - 1), "fifo overrun"); received.write(p, 1, len - 1) }
    } }
    @Volatile var used = 0; @Volatile var unread = -1
    private fun transmit() {
        used = 0
        while (open && received.size() < 1024) Thread.sleep(1)
        // keying: the real radio reads nothing meanwhile and its USB ring holds 256 bytes
        val n = received.size(); Thread.sleep(80); unread = received.size() - n
        if (clock != null) { play(clock); return }
        while (open) {
            Thread.sleep(5)
            synchronized(received) { used = minOf(received.size(), used + 700); if (received.size() > 1024 && used == received.size() && received.toByteArray().last().toInt() == 0 && done()) { tx = false } }
            out += Wire.frame(Wire.CREDIT, used and 255, used shr 8 and 255, 0, 0)
            if (!tx) { out += Wire.frame(Wire.TXDONE, 0, 0, 0); return }
        }
    }
    /** As the radio does: bytes are used and reported as each sync starts. */
    private fun play(ppm: Double) {
        val t0 = System.nanoTime(); var i = 0; var t = 0L
        while (open && tx) {
            while (received.size() < i + 7 && open && tx) { if (received.size() > i && received.toByteArray()[i].toInt() == 0) { tx = false; whole = true; lasted = t / (48e6 * (1 + ppm / 1e6)); out += Wire.frame(Wire.TXDONE, 0, 0, 0); return }; Thread.sleep(1) }
            val s = synchronized(received) { received.toByteArray() }; if (s.size < i + 7) return
            fun u(j: Int) = s[i + j].toLong() and 255
            val d = u(3) or (u(4) shl 8) or (u(5) shl 16) or (u(6) shl 24); val scan = s[i].toInt() == 2
            while (System.nanoTime() - t0 < t / (48e6 * (1 + ppm / 1e6)) * 1e9) Thread.sleep(1)
            t += d; i += 7 + if (scan) (u(1) or (u(2) shl 8)).toInt() else 0; used = minOf(i, s.size); if (t > 3 * 48_000_000L && s.last().toInt() != 0) least = minOf(least, received.size() - i)
            if (!scan && d >= 4 * 48000) out += Wire.frame(Wire.CREDIT, used and 255, used shr 8 and 255, 0, 0)
        }
    }
    private fun done(): Boolean { val s = received.toByteArray(); var i = 0
        while (i < s.size) { if (s[i].toInt() == 0) return true; i += 7 + if (s[i].toInt() == 2) (s[i + 1].toInt() and 255) + (s[i + 2].toInt() and 255) * 256 else 0 }
        return false }
    private fun play() {
        val t0 = System.nanoTime(); var i = 0
        while (open && i + 36 <= audio.size) {
            val f = IntArray(57); f[0] = i and 255; f[1] = i shr 8 and 255
            for (j in 0 until 18) { val a = (audio[i + 2 * j] * 2000).toInt() + 2048; val b = (audio[i + 2 * j + 1] * 2000).toInt() + 2048
                f[3 + 3 * j] = a and 255; f[4 + 3 * j] = a shr 8 or (b and 15 shl 4); f[5 + 3 * j] = b shr 4 }
            out += Wire.frame(Wire.AUDIO, *f); i += 36
            while (System.nanoTime() - t0 < i * 1e9 / 9600 / speed) Thread.sleep(1)
        }
    }
    /** Nothing comes out any more once [jamAt] bytes were played; what goes in still does. */
    private val jammed get() = clock != null && used >= jamAt
    @Volatile var least = Int.MAX_VALUE; @Volatile var whole = false; @Volatile var lasted = 0.0
    override fun read(buf: ByteArray): Int { if (!open) throw IOException("closed"); if (jammed) { Thread.sleep(50); return 0 }; val f = out.poll(50, TimeUnit.MILLISECONDS) ?: return 0; if (jammed) return 0; f.copyInto(buf); return f.size }
    override fun write(buf: ByteArray, len: Int) { if (!open) throw IOException("closed"); parser.feed(buf, len) }
    override fun close() { open = false }
}

/** The durations left out: the companion sets them on the way. */
private fun masked(s: ByteArray, size: Int = s.size): ByteArray { val o = s.copyOf(); var i = 0
    while (i + 7 < o.size && o[i].toInt() != 0) { for (k in 3..6) o[i + k] = 0; i += 7 + if (o[i].toInt() == 2) (o[i + 1].toInt() and 255) + (o[i + 2].toInt() and 255) * 256 else 0 }
    return o.copyOf(size) }

class AppTest {
    /** The texts below are the Czech ones, whatever the computer speaks. */
    init { java.util.Locale.setDefault(java.util.Locale.forLanguageTag("cs")) }
    /** Two transmissions of a radio whose clock slows by 890 ppm on the air: the first teaches, the second is right. */
    @Test fun clockShiftLearned() {
        val dir = File("build/testclock").absoluteFile.apply { deleteRecursively(); mkdirs() }
        File(dir, "settings.properties").writeText("clock.ppm=-1337\n"); File(dir, "tle-25544.txt").writeText("-")
        val radio = FakeRadio(FloatArray(0), 1, -2227.0); var opened = false; val base = DesktopPlatform()
        val p = object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = if (opened) null else { opened = true; radio } }
        val c = Center(p); wait(20, "hello") { c.info != null }
        val m = Mode.byName("Robot 36")!!; val pic = Picture(320, 240, IntArray(320 * 240) { 0xFF000000.toInt() or it * 77 })
        fun s(ppm: Double) = Encoder.stream(Encoder.encode(m, pic, Encoder.columnsFor(m, 150)), ppm)
        c.send(m, pic, 1); wait(50, "first") { c.txProgress == null }
        assertContentEquals(masked(s(0.0)), masked(radio.received.toByteArray()))
        val should = Encoder.encode(m, pic).sumOf { it.ms }; println("lasted ${radio.lasted * 1000} ms, should $should")
        assertEquals(should, radio.lasted * 1000, 8.0)         // 34 ms without steering
        val got = c.settings["clock.tx.1", ""].toDouble(); println("shift learned: $got ppm"); assertEquals(-890.0, got, 60.0)
        c.send(m, pic, 1); wait(5, "second") { radio.received.size() in 3000..60000 }
        val b = radio.received.toByteArray().copyOf(3000); assertContentEquals(masked(s(0.0), 2900), masked(b, 2900))
        assertEquals(1.3 * 48e6 * (1 + (-1337 + got) / 1e6), java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(3).toDouble(), 2000.0)
        c.stopSending(); c.close(); println(File(dir, "vysilani.log").readText())
    }
    private val shots = File(System.getenv("SSTV_SHOTS") ?: "build/shots").apply { mkdirs() }
    private fun wait(s: Int, what: String, f: () -> Boolean) { val t = System.nanoTime(); while (!f()) { assertTrue(System.nanoTime() - t < s * 1e9, "timeout: $what"); Thread.sleep(20) } }

    /** RF jams USB from the radio on line 40: the picture goes on by the clock, neither too fast nor too slow, and the port is opened again. */
    @Test fun reportsStop() = jam(21000, "testjam")
    /** The same from the keying on: not even the first report comes. */
    @Test fun reportsNeverCome() = jam(1, "testjamkey")
    private fun jam(at: Int, name: String) {
        val dir = File("build/$name").absoluteFile.apply { deleteRecursively(); mkdirs() }
        File(dir, "settings.properties").writeText("clock.ppm=-1000\nclock.tx.1=-850\n"); File(dir, "tle-25544.txt").writeText("-")
        val radio = FakeRadio(FloatArray(0), 1, -1950.0, at); var opened = 0; val base = DesktopPlatform()
        val p = object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = when (++opened) { 1 -> radio; 2 -> FakeRadio(FloatArray(0), 1); else -> null } }
        val c = Center(p); wait(20, "hello") { c.info != null }
        val m = Mode.byName("Robot 36")!!; val pic = Picture(320, 240, IntArray(320 * 240) { 0xFF000000.toInt() or it * 77 })
        c.send(m, pic, 1); wait(55, "sent") { c.txProgress == null }
        println("jammed: ${c.txNote}; least in the buffer ${radio.least} B\n" + File(dir, "vysilani.log").readText())
        assertContentEquals(masked(Encoder.stream(Encoder.encode(m, pic, Encoder.columnsFor(m, 150)))), masked(radio.received.toByteArray()))
        assertTrue(radio.whole && radio.least > 300, "ran dry"); assertEquals("Odesláno, ale rádio to nepotvrdilo", c.txNote)
        wait(10, "opened again") { opened == 2 && c.info != null }; c.close()
    }
    @Test fun session() {
        val dir = File("build/testdata").absoluteFile.apply { deleteRecursively(); mkdirs() }
        // the ISS on a high pass right now, so that Doppler has work
        val tleText = "ISS (ZARYA)\n1 25544U 98067A   26357.96178094  .00004904  00000+0  93929-4 0  9999\n2 25544  51.6328  80.8067 0006726 160.5949 199.5297 15.49970573601178\n"
        File(dir, "tle-25544.txt").writeText(tleText)
        val tle = Tle.parse(tleText)[0]; val now = System.currentTimeMillis()
        val qth = (-50..50 step 5).flatMap { la -> (-180..175 step 5).map { Observer(la.toDouble(), it.toDouble(), 0.0) } }.maxBy { Tracker(tle, it).look(now).el }
        File(dir, "settings.properties").writeText("qth=${qth.lat} ${qth.lon} 0.0\ndoppler=true\ncall=TEST\nclock.ppm=-1025\nclock.tx.vfo=-900\nclock.tx=-300\n")
        val m = Mode.byName("Robot 36")!!
        val wav = System.getenv("SSTV_WAV")?.let { File(it).inputStream().use(Wav::read) }
        val audio = wav?.let { resample(it.first, it.second, 9600).copyOfRange(0, minOf(9600 * 150, it.first.size)) }
            ?: Encoder.audio(Encoder.encode(m, Picture(320, 240, IntArray(320 * 240) { 0xFF000000.toInt() or it * 77 })), 9600)
        val radio = FakeRadio(audio, 12); var opened = false
        val base = DesktopPlatform()
        val p = object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = if (opened) null else { opened = true; radio } }
        val c = Center(p); c.setVfo(433_400_000); c.toggleDoppler()   // chosen before the radio is there
        val scene = ImageComposeScene(900, 1000, Density(1f)) { App(c) }
        var t = 0L
        fun shot(n: String) { repeat(30) { scene.render(t); t += 50_000_000 }; File(shots, "$n.png").writeBytes(scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
        fun tap(x: Float, y: Float) { scene.sendPointerEvent(PointerEventType.Press, Offset(x, y)); scene.sendPointerEvent(PointerEventType.Release, Offset(x, y)); shot("tmp") }

        wait(20, "hello") { c.info != null }; wait(5, "planned frequency") { radio.vfo == 43340000 && c.planned == 0L && c.dopplerOn }
        wait(20, "reception") { (c.rx?.periods ?: 0) > 150 }
        shot("rx")
        wait(10, "doppler") { radio.tuned != 0 }
        val want = Tracker(tle, qth).look(System.currentTimeMillis()).downlink(145.8e6)
        println("Doppler: tuned ${radio.tuned / 1e5} MHz, computed ${want / 1e6} MHz")
        assertEquals(want, radio.tuned * 10.0, 350.0)
        wait(30, "picture saved") { c.gallery.isNotEmpty() }
        println("saved ${c.gallery[0].name}; ${c.rsv} at ${c.rxDbm} dBm, on the radio ${radio.shown}")
        wait(5, "report") { c.rx?.done == true && c.rsv != null }; assertEquals("585", c.rsv); assertEquals(-97, c.rxDbm); wait(5, "radio's screen") { radio.shown.lastOrNull() == "RSV 585 Robot36" }
        shot("rx_rsv")
        c.toggleDoppler(); wait(5, "back to VFO") { radio.tuned == 0 }; c.toggleDoppler()

        c.useForTx(c.gallery[0])
        c.setVfo(144_500_000)
        wait(5, "VFO") { c.status?.txHz == 144_500_000L && !c.dopplerOn }; wait(5, "sound again after the restart") { radio.streaming }
        c.toggleDoppler(); wait(5, "tuned again") { radio.tuned != 0 }
        // the speaker set on the radio survives the connection and a new frequency; then the last change holds
        wait(5, "speaker known") { c.speaker && !c.monitor }; assertTrue(radio.sounds.isEmpty() && radio.sound == 1)
        c.toggleMonitor(); wait(5, "monitor") { radio.sound == 3 }; radio.sound = 2; wait(5, "key 3") { !c.speaker && c.monitor }
        c.toggleSpeaker(); wait(5, "speaker") { radio.sound == 3 }
        val pic = p.fit(c.draft.source, 320, 240, true)
        tap(tabX[0], 95f); c.send(m, pic, null)
        wait(5, "tx") { c.txProgress != null }
        // the line goes down the picture as it is sent
        val seen = ArrayList<Float>()
        wait(60, "tx end") { c.txProgress?.let { assertTrue(it * radio.received.size() <= radio.used + 1, "ahead of the radio") }; c.txLine?.let { if (seen.lastOrNull() != it) seen += it; if (it in .4f.. .6f) shot("sending") }; c.txProgress == null }
        println("line seen ${seen.size} times, ${seen.first()} to ${seen.last()}")
        assertEquals(seen.sorted(), seen); assertTrue(seen.first() < .15 && seen.last() > .85 && c.txLine == null)
        println("TX: ${c.txNote}, ${radio.received.size()} B")
        assertEquals("Odesláno", c.txNote); assertTrue(radio.unread in 0..150, "${radio.unread} B sent into the keying")
        println(File(dir, "vysilani.log").readText())
        assertContentEquals(masked(Encoder.stream(Encoder.encode(m, pic, Encoder.columnsFor(m, 150)))), masked(radio.received.toByteArray()))
        c.draft.changeHis("OK1ABC"); c.draft.template(Over.REPORT); fun texts() = c.draft.items.filterIsInstance<Label>().joinToString { it.text }
        assertTrue("RSV 595" in texts()); c.draft.report(c.rsv!!); assertTrue("R R  RSV 585" in texts(), texts()); c.draft.rsv = "595"; c.reply(); assertTrue("RSV 585 " in texts(), texts())
        assertTrue(c.log.list.isEmpty())
        val t1 = System.currentTimeMillis()
        assertTrue(c.log.save(org.sstvcenter.core.Qso(1, t1 - 86400_000, t1 - 86000_000, "DL1XYZ", 144_500_000, "595", "585", "Jürgen", "JO62", "PD120", "TEST", "JN79", qrz = true, eqsl = true)))
        assertTrue(c.log.save(org.sstvcenter.core.Qso(2, t1 - 3600_000, t1 - 3000_000, "OK1ABC", 433_400_000, "595", "", "Jiří", "", "Robot 36", "TEST", "JN79")))
        assertEquals(m, c.draft.mode)
        c.draft.hide(org.sstvcenter.core.Melody.KOROBEINIKI)
        c.draft.change(c.draft.items + Pen(listOf(Offset(.1f, .6f), Offset(.2f, .5f), Offset(.3f, .65f)), androidx.compose.ui.graphics.Color.Red, .012f))
        shot("tabs")
        for ((i, n) in listOf("tx", "passes", "gallery", "log", "setup").withIndex()) { tap(tabX[i], 95f); shot(n); if (n == "passes") { tap(200f, 903f); shot("pass_next") } }
        tap(tabX[0], 95f); repeat(8) { scene.sendPointerEvent(PointerEventType.Scroll, Offset(60f, 700f), scrollDelta = Offset(0f, 10f)); scene.render(t) }; shot("tx_bottom")
        repeat(8) { scene.sendPointerEvent(PointerEventType.Scroll, Offset(60f, 700f), scrollDelta = Offset(0f, -20f)); scene.render(t) }; shot("tx_top")
        tap(450f, 165f); shot("tune_tx"); tap(700f, 10f); tap(50f, 95f); shot("rx_done"); tap(450f, 165f); shot("tune")
        assertEquals("cs", c.language); c.changeLanguage("en"); tap(tabX[0], 95f); shot("en_tx"); assertEquals("en", c.settings["lang", ""]); assertEquals("Eraser", Tool.ERASE.label); assertEquals("144.500 MHz", mhz(144_500_000))
        for ((x, n) in listOf(45f to "en_first", 235f to "en_second", 325f to "en_third", 410f to "en_fourth", 500f to "en_fifth")) { tap(x, 95f); shot(n) }
        c.changeLanguage("cs"); assertEquals("Guma", Tool.ERASE.label)
        scene.close(); c.close()
    }
    /** Off the band plan nothing is sent without consent, and a new frequency takes the consent back; the region changes only when confirmed. */
    @Test fun bandPlan() {
        val dir = File("build/testplan").absoluteFile.apply { deleteRecursively(); mkdirs() }
        File(dir, "settings.properties").writeText("clock.ppm=-1025\nqth=50.02 14.04 250.0\n"); File(dir, "tle-25544.txt").writeText("-")
        val radio = FakeRadio(FloatArray(0), 1); var opened = false; val base = DesktopPlatform()
        val c = Center(object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = if (opened) null else { opened = true; radio } })
        wait(20, "hello") { c.info != null }; assertEquals(Region.ONE, c.region); assertEquals(null, c.power); c.choosePower(6)
        val scene = ImageComposeScene(900, 1700, Density(1f)) { App(c) }; var t = 0L
        fun shot(n: String) { repeat(30) { scene.render(t); t += 50_000_000 }; File(shots, "$n.png").writeBytes(scene.render(t).encodeToData(EncodedImageFormat.PNG)!!.bytes) }
        fun tap(x: Float, y: Float) { scene.sendPointerEvent(PointerEventType.Press, Offset(x, y)); scene.sendPointerEvent(PointerEventType.Release, Offset(x, y)); shot("tmp") }
        fun vfo(hz: Long) { c.setVfo(hz); wait(5, "VFO") { c.status?.txHz == hz } }
        vfo(144_300_000); tap(143f, 95f); shot("plan_tx")
        tap(227f, 1498f); shot("plan_ask")
        tap(662f, 988f); Thread.sleep(200); assertEquals(null, c.txProgress, "sent without consent")
        tap(218f, 916f); vfo(144_310_000); shot("tmp"); tap(662f, 988f); Thread.sleep(200); assertEquals(null, c.txProgress, "consent to another frequency")
        tap(218f, 916f); tap(662f, 988f); wait(5, "sent with consent") { c.txProgress != null }; c.stopSending(); wait(20, "stopped") { c.txProgress == null }
        tap(500f, 95f); shot("plan_setup"); tap(450f, 587f); tap(450f, 700f); shot("plan_region")
        tap(573f, 938f); assertEquals(Region.ONE, c.region)
        tap(450f, 587f); tap(450f, 700f); tap(658f, 938f); assertEquals(Region.TWO, c.region); assertEquals("2", c.settings["region", ""])
        // the power stays: sent with it, after a change of the tab, and in the next run
        assertTrue("power M " in File(dir, "vysilani.log").readText()); tap(143f, 95f); shot("plan_power"); assertEquals(6, c.power)
        val again = Center(object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = null }); assertEquals(6, again.power); again.choosePower(null); assertEquals("", again.settings["tx.power", "x"]); again.close()
        scene.close(); c.close()
    }
    @Test fun undoAndRedo() {
        val dir = File("build/undo").absoluteFile.apply { deleteRecursively(); mkdirs() }; File(dir, "tle-25544.txt").writeText("-")
        val base = DesktopPlatform()
        val c = Center(object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = null }); val d = c.draft
        val states = arrayListOf(d.items)
        for (o in Over.entries) { d.template(o); states += d.items }
        for (s in states.dropLast(1).reversed()) { assertTrue(d.canUndo); d.undo(); assertEquals(s, d.items) }
        assertTrue(!d.canUndo && d.canRedo); d.undo()
        for (s in states.drop(1)) { assertTrue(d.canRedo); d.redo(); assertEquals(s, d.items) }
        assertTrue(!d.canRedo); d.redo(); assertEquals(states.last(), d.items)
        // something new after a step back: nothing left to redo
        d.undo(); d.hide(org.sstvcenter.core.Melody.JOY); assertTrue(!d.canRedo); d.undo(); assertEquals(states[states.size - 2], d.items)
        c.close()
    }

    /** 73 to a station puts it into the log; ADIF comes out, QRZ and eQSL get each contact once. */
    @Test fun logbook() {
        val dir = File("build/testlog").absoluteFile.apply { deleteRecursively(); mkdirs() }
        File(dir, "settings.properties").writeText("call=OK1TEST\nqth=50.02 14.04 250.0\n"); File(dir, "tle-25544.txt").writeText("-")
        val radio = FakeRadio(FloatArray(0), 1); var opened = false; val base = DesktopPlatform(); val shared = ArrayList<File>()
        val p = object : Platform by base { override val dir = dir; override val privateDir = dir; override fun share(f: File) { shared += f }; override fun openRadio(): SerialLink? = if (opened) null else { opened = true; radio } }
        var c = Center(p); wait(20, "radio") { c.status != null }
        val m = Mode.byName("Robot 36")!!; val pic = Picture(320, 240, IntArray(320 * 240) { 0xFF000000.toInt() or it * 77 }); val d = c.draft
        fun send() { c.send(m, pic, null); wait(50, "sent") { c.txProgress == null } }
        d.changeHis("DL1ABC"); val t0 = System.currentTimeMillis()
        for (o in listOf(Over.CQ, Over.ANSWER, Over.REPORT)) { d.template(o); send() }; assertTrue(c.log.list.isEmpty())
        d.hisName = "Jiří Š."; d.hisGrid = "JO70"; d.template(Over.BYE); send()
        val q = c.log.list.single(); println(c.txNote); println(q)
        assertEquals("Odesláno. Spojení s DL1ABC je v deníku.", c.txNote)
        assertTrue(q.on in t0..t0 + 5000 && q.off > q.on && q.hz == 145_500_000L && q.whole); assertEquals(listOf("DL1ABC", "595", "", "Jiří Š.", "JO70", "OK1TEST"), listOf(q.call, q.sent, q.rcvd, q.name, q.grid, q.myCall))
        d.hisRsv = "585"; send(); assertEquals("585", c.log.list.single().rcvd)         // the same contact, completed
        d.changeHis("OK2XYZ"); assertEquals("", d.hisName); d.template(Over.BYE); send(); assertEquals(2, c.log.list.size)
        c.log.save(org.sstvcenter.core.Qso(5, t0 - 9000_000, t0 - 8000_000, "SP1AAA", 144_500_000, "595", "595", myCall = "OK1TEST"))
        val before = c.log.list; c.close(); opened = true; c = Center(p)
        assertEquals(before.map { it.copy(on = it.on / 1000, off = it.off / 1000) }, c.log.list.map { it.copy(on = it.on / 1000, off = it.off / 1000) })
        val l = c.log; l.hand(false); val adif = shared.single().readText(); println(adif)
        assertTrue("<NAME:7>Jiri S. " in adif && "APP_" !in adif && adif.all { it.code < 128 } && org.sstvcenter.core.Adif.parse(adif).size == 3)

        // the services
        val asked = java.util.Collections.synchronizedList(ArrayList<String>()); var qrz: (String) -> Pair<Int, String> = { 200 to "RESULT=OK&LOGID=1&COUNT=1" }; var eqsl = "Result: 1 out of 1 records added<BR>"
        val web = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/") { x -> val b = x.requestBody.readBytes().decodeToString(); asked += "${x.requestURI} ${x.requestHeaders.getFirst("User-Agent")} $b"
            val (code, t) = if (x.requestURI.path == "/qrz") qrz(java.net.URLDecoder.decode(b, "UTF-8")) else 200 to "<HTML><BODY>Information: Received 166 bytes<BR>\n$eqsl</BODY></HTML>"
            x.sendResponseHeaders(code, t.length.toLong()); x.responseBody.use { it.write(t.toByteArray()) } }
        web.start(); l.qrzUrl = "http://127.0.0.1:${web.address.port}/qrz"; l.eqslUrl = "http://127.0.0.1:${web.address.port}/eqsl"
        fun up(s: Service): String { l.upload(s); wait(20, "upload") { !l.busy }; println(l.note); return l.note }
        l.upload(Service.QRZ); assertTrue(!l.busy && asked.isEmpty())                       // no key yet
        l.changeQrz("AB&CD-1"); qrz = { 401 to "STATUS=AUTH&RESULT=AUTH&REASON=invalid api key\n&EXTENDED=" }
        assertTrue("klíč" in up(Service.QRZ) && asked.size == 1 && l.waiting(Service.QRZ).size == 3); asked.clear()
        qrz = { b -> assertTrue(b.startsWith("KEY=AB&CD-1&ACTION=INSERT&ADIF=<CALL:")); 200 to if ("SP1AAA" in b) "RESULT=FAIL&REASON=Unable to add QSO to database: duplicate&EXTENDED=" else if ("OK2XYZ" in b) "RESULT=FAIL&REASON=wrong date" else "RESULT=OK&LOGID=1&COUNT=1" }
        assertEquals("QRZ: odesláno 2 z 3. OK2XYZ: QRZ: wrong date", up(Service.QRZ)); assertEquals(3, asked.size); assertTrue(asked.all { " SSTVCenter/$APP_VERSION " in it }); asked.clear()
        qrz = { 200 to "RESULT=OK&LOGID=1&COUNT=1" }; up(Service.QRZ); assertEquals(1, asked.size); assertTrue("OK2XYZ" in asked[0]); asked.clear()
        l.changeEqsl("OK1TEST", "heslo"); eqsl = "Error: No match on eQSL_User/eQSL_Pswd for date 20010503 12:25 "; assertTrue("nezná" in up(Service.EQSL) && asked.size == 1); asked.clear()
        eqsl = "Result: 1 out of 1 records added<BR>"; assertEquals("eQSL: odesláno 3 z 3", up(Service.EQSL)); assertTrue(asked.size == 3 && asked.all { "name=\"EQSL_PSWD\"\r\n\r\nheslo\r\n" in it && "MY_GRIDSQUARE" !in it && "?" !in it.substringBefore(" ") })
        web.stop(0); c.close(); val again = Center(p); assertTrue(again.log.list.size == 3 && again.log.list.all { it.qrz && it.eqsl })
        assertTrue("heslo" !in File(dir, "settings.properties").readText()); again.log.delete(again.log.list[0]); assertEquals(2, again.log.list.size); again.close()
    }

    /** Two apps that only hear each other: a contact both ways, then one interrupted. */
    @Test fun contactBySound() {
        val air = Air(); val apps = (0..1).map { n ->
            val dir = File("build/sound$n").absoluteFile.apply { deleteRecursively(); mkdirs() }
            File(dir, "settings.properties").writeText("call=OK${n + 1}TEST\nop=${if (n == 0) "Jiří" else ""}\nqth=50.02 14.04 250.0\n"); File(dir, "tle-25544.txt").writeText("-")
            val base = DesktopPlatform()
            Center(object : Platform by base { override val dir = dir; override fun openRadio(): SerialLink? = null; override fun openSound(input: String, output: String) = air.Port(n) })
        }
        apps.forEach { it.useSound(true) }; wait(5, "sound") { apps.all { it.ready } }
        val scene = ImageComposeScene(10, 10, Density(1f)) { val t = androidx.compose.ui.text.rememberTextMeasurer(); renderer = Renderer(t) }; scene.render()
        for ((from, over) in listOf(0 to Over.CQ, 1 to Over.ANSWER, 0 to Over.BYE)) {
            val a = apps[from]; val b = apps[1 - from]; val d = a.draft
            if (over == Over.CQ) d.choose(Mode.byName("Martin M2")!!)
            d.his = b.call; if (over == Over.ANSWER) a.reply() else d.template(over)
            assertEquals(if (over == Over.CQ) listOf("OP Jiří") else listOf(), d.items.filterIsInstance<Label>().map { it.text }.filter { it.startsWith("OP") })
            if (over == Over.BYE) d.hide(org.sstvcenter.core.Melody.JINGLE)
            val sent = renderer!!.let { it.picture(it.render(a.platform.bitmap(a.platform.fit(d.source, d.mode.width, d.mode.height, true)), d.items, d.mode), d.items) }
            Thread.sleep(600)                                    // nobody answers sooner; b is deaf for 400 ms after its own over, whatever the pace of the test
            val before = b.gallery.size
            a.send(d.mode, sent, null)
            try { wait(60, "$over") { b.gallery.size > before && b.rx?.done == true && a.txProgress == null } }
            catch (e: AssertionError) { for (x in apps) println("${x.call}: rx ${x.rx?.mode} ${x.rx?.periods} done ${x.rx?.done}, gallery ${x.gallery.size}, tx ${x.txProgress} ${x.txNote}, level ${x.level}, ${x.link}"); throw e }
            val got = b.rx!!; var e = 0.0
            for (i in sent.argb.indices) for (k in intArrayOf(0, 8, 16)) { val x = (sent.argb[i] shr k and 255) - (got.picture.argb[i] shr k and 255); e += x * x }
            val q = 10 * kotlin.math.log10(255.0 * 255 / (e / sent.argb.size / 3)); println("$over ${a.call} > ${b.call}: ${got.mode}, PSNR ${"%.1f".format(q)} dB")
            assertEquals(d.mode, got.mode); assertTrue(got.complete && q > 14)
            base(got.picture, "sound_$over"); assertEquals("Odesláno", a.txNote)
        }
        // nobody received his own transmission
        assertEquals(listOf(1, 2), apps.map { it.gallery.size })
        apps[0].send(Mode.ALL[0], Picture(320, 240), null); wait(5, "start") { (apps[0].txProgress ?: 0.0) > .02 }; apps[0].stopSending(); wait(5, "stop") { apps[0].txProgress == null }
        assertEquals("Zastaveno", apps[0].txNote)
        apps.forEach { it.close() }; scene.close()
    }
    private var renderer: Renderer? = null
    private fun base(p: Picture, n: String) = DesktopPlatform().savePng(p, File(shots, "$n.png"))

    /** A room: noise, an echo and less treble; about 15 times faster than sound. */
    class Air {
        private val q = List(2) { LinkedBlockingQueue<FloatArray>() }
        private val sending = java.util.concurrent.atomic.AtomicIntegerArray(2)       // to whom: a busy computer makes no gap in the sound
        inner class Port(private val me: Int) : SoundPort {
            private val rnd = java.util.Random(me.toLong()); @Volatile private var open = true; private val echo = FloatArray(700); private var e = 0; private var lp = 0f
            override fun read(buf: FloatArray): Int {
                if (!open) throw IOException("closed")
                val x = q[me].poll(if (sending[me] == 1) 1000 else 3, TimeUnit.MILLISECONDS) ?: FloatArray(2400)
                for (i in x.indices) { val v = x[i] + .25f * echo[e]; echo[e] = x[i]; e = (e + 1) % echo.size; lp += .5f * (v - lp); buf[i] = lp * .2f + (rnd.nextGaussian() * .02).toFloat() }
                return x.size
            }
            override fun play(x: FloatArray, going: (Int) -> Boolean) {
                var n = 0; sending[1 - me] = 1
                try { while (n < x.size) { val b = FloatArray(2400); x.copyInto(b, 0, n, minOf(x.size, n + 2400)); q[1 - me] += b; n += 2400; while (q[1 - me].size > 20) Thread.sleep(1); if (!going(minOf(n, x.size))) return } } finally { sending[1 - me] = 0 }
            }
            override fun close() { open = false }
        }
    }

    @Test fun recordingsOfEveryKind() {
        for (n in listOf("ogg", "opus", "mp3")) {
            val (x, rate) = AudioFiles.read(javaClass.getResourceAsStream("/robot36.$n")!!.readBytes())
            val r = decodeRecording(x, rate); println("$n: $rate Hz, ${x.size / rate} s, ${r.map { "${it.mode} ${it.periods}" }}")
            assertEquals(1, r.size, n); assertEquals("Robot 36", r[0].mode.name); assertTrue(r[0].complete)
        }
    }
    private val tabX = floatArrayOf(145f, 235f, 325f, 410f, 500f)
}
