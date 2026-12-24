/*
 * The radio over USB: the port (SerialLink), the frames (Wire) and a session with the app on the radio (Radio).
 * The other end is radio/sstvlink/sstvlink_app.c, the agreement between them docs/PROTOCOL.md: change all three together.
 */
package org.sstvcenter.core

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.locks.LockSupport

/** The radio's USB-C serial port. */
interface SerialLink : Closeable {
    /** Waits up to ~50 ms; the bytes read, 0 when none came. Throws when the port is gone. */
    fun read(buf: ByteArray): Int
    /** Returns once the bytes were handed to the USB device. */
    fun write(buf: ByteArray, len: Int)
}

/** What the app on the radio tells of itself (HELLO). [writeUs]: what a tone change costs it, [fifo]: its transmit buffer in bytes. */
data class RadioInfo(val version: String, val rxHz: Long, val txHz: Long, val txState: Int, val writeUs: Int, val fifo: Int, val call: String)
/** What it tells four times a second (STATUS). [state]: 0 idle, 1 sending audio, 2 transmitting; [txState]: 0 may transmit, else a [Radio.TxResult] code; [lost]: audio dropouts. */
data class RadioStatus(val state: Int, val rssi: Int, val rxHz: Long, val txHz: Long, val txState: Int, val lost: Int,
    /** Bits: 1 speaker on reception, 2 on transmission. -1: a radio before 0.5, which does not tell. */
    val sound: Int = -1)

/** The wire format of docs/PROTOCOL.md. */
object Wire {
    const val HELLO = 0x01; const val AUDIO = 0x02; const val STATUS = 0x03; const val CREDIT = 0x04; const val TXDONE = 0x05
    const val PING = 0x81; const val TUNE = 0x82; const val STREAM = 0x83; const val TXBEGIN = 0x84; const val TXDATA = 0x85
    const val ABORT = 0x86; const val INFO = 0x87; const val SPEAKER = 0x88; const val VFO = 0x89
    const val PAY_MAX = 58
    /** Set in the version of a radio whose protocol this app does not speak. */
    const val PROTO = 1

    private val table = IntArray(256) { var c = it; repeat(8) { c = if (c and 0x80 != 0) (c shl 1 xor 7) and 255 else c shl 1 }; c }
    /** CRC-8, polynomial 07, as crc8() in the radio's app. */
    fun crc(b: ByteArray, from: Int, to: Int): Int { var c = 0; for (i in from until to) c = table[c xor (b[i].toInt() and 255)]; return c }

    fun frame(type: Int, vararg p: Int) = frame(type, ByteArray(p.size) { p[it].toByte() })
    /** A5 5A, type, length, payload, CRC. */
    fun frame(type: Int, p: ByteArray): ByteArray {
        require(p.size <= PAY_MAX)
        val f = ByteArray(p.size + 5)
        f[0] = 0xA5.toByte(); f[1] = 0x5A; f[2] = type.toByte(); f[3] = p.size.toByte()
        p.copyInto(f, 4)
        f[f.size - 1] = crc(f, 2, f.size - 1).toByte()
        return f
    }

    /** Frames out of a stream of bytes. Garbage is skipped until the next A5 5A, a frame with a wrong CRC is dropped. */
    class Parser(private val onFrame: (type: Int, p: ByteArray, len: Int) -> Unit) {
        private val b = ByteArray(PAY_MAX + 5); private var n = 0
        fun feed(x: ByteArray, len: Int) { for (i in 0 until len) feed(x[i]) }
        private fun feed(v: Byte) {
            b[n++] = v
            when {
                n == 1 -> if (v != 0xA5.toByte()) n = 0
                n == 2 -> if (v != 0x5A.toByte()) { n = 0; if (v == 0xA5.toByte()) n = 1 }
                n == 4 -> if ((v.toInt() and 255) > PAY_MAX) n = 0
                n > 4 && n == (b[3].toInt() and 255) + 5 -> {
                    val end = n - 1; n = 0
                    if (crc(b, 2, end) == (b[end].toInt() and 255)) onFrame(b[2].toInt() and 255, b.copyOfRange(4, end), end - 4)
                }
            }
        }
    }
}

/** A session with the SSTV Link app on the radio. Callbacks come on the reading thread. */
class Radio(private val link: SerialLink, private val listener: Listener) : Closeable {
    interface Listener {
        fun onInfo(i: RadioInfo) {}
        fun onStatus(s: RadioStatus) {}
        /** 9600 Hz; samples lost on the way are filled with silence, so time holds. */
        fun onAudio(x: FloatArray) {}
        /** null: closed by this side. */
        fun onClosed(e: Throwable?) {}
    }
    /** How a transmission ended. From 0 up: codes of the radio (docs/PROTOCOL.md); below 0: found out on this side. */
    enum class TxResult(val code: Int, private val english: String) {
        OK(0, "Sent"), LOCKED(1, "The radio is locked against transmitting on this frequency, or its VFO is not in FM"),
        BATTERY(2, "Battery low"), VOLTAGE(3, "Voltage too high"),
        GUARD(10, "145.800 MHz is the downlink of the ISS, no transmitting there"), KEY(11, "Stopped on the radio"),
        HOST(12, "Stopped"), SILENT(13, "The app fell silent"), UNDERRUN(14, "USB did not deliver the data in time"),
        STREAM(15, "Data transfer error"), TOO_LONG(16, "Longest transmission time exceeded"), LOST(-1, "The USB connection to the radio broke off"), DEAF(-2, "The radio stopped answering"), UNSURE(-3, "Sent, but the radio did not confirm it");
        val text get() = tr(english)
        companion object { fun of(c: Int) = entries.find { it.code == c } ?: STREAM }
    }

    @Volatile private var open = true
    @Volatile var info: RadioInfo? = null; private set
    private val sendLock = Any()
    private var nextIdx = -1
    /** Measured while audio comes. */
    val clock = RadioClock()

    // transmitter
    private val txLock = Object()
    private var used = -1                 // fifo bytes played, mod 65536; -1 before the first credit
    private var txClock: TxClock? = null
    private var blind = false             // the radio's reports stopped: by the clock
    private var keyed = false             // the radio has played the first tone
    @Volatile var latePixels = 0; private set
    /** The clock error measured during the last transmission; null when it was too short. */
    val txPpm get() = txClock?.ppm
    /** How the last transmission went, for the log. */
    @Volatile var trace = ""; private set
    @Volatile private var fault: Throwable? = null
    private var result: TxResult? = null

    private val parser = Wire.Parser(::frame)
    private val reader = Thread({ readLoop() }, "radio-read").apply { isDaemon = true }
    private val beat = Thread({ beatLoop() }, "radio-beat").apply { isDaemon = true }

    fun start() { reader.start(); beat.start() }

    private fun readLoop() {
        val b = ByteArray(4096)
        var err: Throwable? = null
        try { while (open) { val n = link.read(b); if (n > 0) parser.feed(b, n) } } catch (e: Throwable) { if (open) err = e }
        shut(err)
    }
    /** The radio stops when it hears nothing from us: something goes out every 400 ms. Until it has introduced itself we ask for that. */
    private fun beatLoop() {
        try { while (open) { send(Wire.frame(Wire.PING, if (info == null) 1 else 0)); Thread.sleep(400) } }
        catch (e: Throwable) { if (open) shut(e) }
    }
    /** The end of the session, from whichever thread noticed it first. [e] null: we wanted it. */
    private fun shut(e: Throwable?) {
        synchronized(txLock) {
            if (!open) return
            open = false; fault = e
            if (result == null) result = TxResult.LOST
            txLock.notifyAll()
        }
        runCatching { link.close() }
        listener.onClosed(e)
    }
    override fun close() {
        runCatching { send(Wire.frame(Wire.ABORT)); send(Wire.frame(Wire.STREAM, 0)) }
        shut(null)
    }

    private fun send(f: ByteArray) = synchronized(sendLock) { if (!open) throw IOException("closed"); link.write(f, f.size) }

    fun stream(on: Boolean) { clock.reset(); send(Wire.frame(Wire.STREAM, if (on) 1 else 0)) }
    /** Bits as in [RadioStatus.sound]; the radio keeps them. */
    fun speaker(bits: Int) = send(Wire.frame(Wire.SPEAKER, bits))
    /** [bandwidth]: 0 wide, 1 narrow, 2 narrower. */
    fun tune(hz: Long, bandwidth: Int = 0) { val f = ((hz + 5) / 10).toInt(); send(Wire.frame(Wire.TUNE, f, f shr 8, f shr 16, f ushr 24, bandwidth)) }
    /** Sets the VFO itself (simplex FM); the app on the radio starts again. */
    fun vfo(hz: Long) { clock.reset(); val f = (hz / 10).toInt(); send(Wire.frame(Wire.VFO, f, f shr 8, f shr 16, f ushr 24)) }
    /** A percentage and up to 17 ASCII characters on the radio's screen. */
    fun show(percent: Int, text: String) =
        send(Wire.frame(Wire.INFO, byteArrayOf(percent.coerceIn(0, 100).toByte()) + text.take(17).toByteArray(Charsets.US_ASCII)))
    fun refresh() = send(Wire.frame(Wire.PING, 1))
    fun abort() = send(Wire.frame(Wire.ABORT))

    /** Sends [stream] (Encoder.stream, rewritten on the way) on the radio's TX frequency; returns when it is over. [power] 0..7, null: the VFO's. [ppm]: the radio's clock error expected. */
    fun transmit(stream: ByteArray, seconds: Int, power: Int?, ppm: Double = 0.0, progress: (Double) -> Unit): TxResult {
        val fifo = (info ?: return TxResult.LOST).fifo
        synchronized(txLock) { used = -1; txClock = TxClock(stream, ppm); keyed = false; blind = false; result = null; latePixels = 0 }
        clock.reset()
        val t0 = System.nanoTime(); var out = 0
        fun ended(r: TxResult): TxResult {
            trace = synchronized(txLock) { "$r after ${(System.nanoTime() - t0) / 1_000_000} ms, sent $out of ${stream.size} B, played $used, keyed $keyed, late $latePixels${if (blind) ", reports stopped" else ""}, clock on air ${txClock?.ppm?.let { "%.0f ppm".format(java.util.Locale.ROOT, it) }}, last lines ${"%+.1f ms".format(java.util.Locale.ROOT, txClock?.behindMs ?: 0.0)}" } + (fault?.let { ", $it" } ?: "")
            return r
        }
        try {
            send(Wire.frame(Wire.TXBEGIN, power ?: 255, seconds, seconds shr 8))
            var sent = 0; var seq = 0; var next = System.nanoTime(); var shown = -1; var full = 0L
            // what was played, not what still waits in the radio
            fun report(sent: Int) {
                val done = synchronized(txLock) { if (used < 0) 0 else sent - ((sent - used) and 0xFFFF) }.toDouble() / stream.size
                if ((done * 1000).toInt() > shown) { shown = (done * 1000).toInt(); progress(done) }
            }
            // Step 1: feed the radio's buffer. "room" waits until something fits in, or decides that the radio has fallen silent.
            while (sent < stream.size) {
                val room = synchronized(txLock) {
                    val until = System.nanoTime() + 3_000_000_000L
                    while (result == null && free(sent, fifo) <= 0) {
                        if (sent >= KEY_AT && !keyed) {
                            // Strong RF can swallow even the first report. The radio plays by then: reckon from the keying.
                            val at = System.nanoTime(); if (full == 0L) full = at
                            if (used == 0 && at - full > FIRST_NS) { used = OP; txClock?.add(OP, full + KEYING_NS); keyed = true; blind = true }
                        }
                        if (keyed) txClock?.overdue(System.nanoTime())?.let { if (it >= sent) result = TxResult.DEAF else { used = it.toInt() and 0xFFFF; blind = true } }   // ran dry
                        if (free(sent, fifo) > 0) break
                        if (System.nanoTime() > until) { result = TxResult.DEAF; break }
                        txLock.wait(if (blind) 5 else 50)
                    }
                    result?.let { r -> if (r == TxResult.DEAF) runCatching { abort() }; return ended(r) }
                    free(sent, fifo)
                }
                val n = minOf(Wire.PAY_MAX - 1, room, stream.size - sent)
                val p = ByteArray(n + 1); p[0] = seq++.toByte()
                synchronized(txLock) { txClock?.fix(sent + n) }
                stream.copyInto(p, 1, sent, sent + n)
                // the radio's USB ring holds 256 bytes: one packet at a time
                while (System.nanoTime() < next) LockSupport.parkNanos(200_000)
                send(Wire.frame(Wire.TXDATA, p))
                next = System.nanoTime() + 2_000_000
                sent += n; out = sent
                report(sent)
            }
            // Step 2: all is sent; wait until the radio has played it and says TXDONE.
            var over = 0L
            val until = System.nanoTime() + 20_000_000_000L          // what the fifo still holds
            while (System.nanoTime() < until) {
                synchronized(txLock) {
                    if (result == null) txLock.wait(200); result?.let { return ended(it) }
                    txClock?.overdue(System.nanoTime())?.let {
                        used = it.toInt() and 0xFFFF; blind = true
                        if (it >= stream.size) { if (over == 0L) over = System.nanoTime(); if (System.nanoTime() - over > 1_500_000_000L) return ended(TxResult.UNSURE) }
                    }
                }
                report(sent)
            }
            runCatching { abort() }
            return ended(TxResult.DEAF)
        } catch (e: IOException) { if (fault == null) fault = e; return ended(TxResult.LOST) }
    }
    /** The radio keys up at [KEY_AT] bytes, which takes it 80 ms without reading USB (its ring holds 256 bytes): wait for the first tone played. */
    private fun free(sent: Int, fifo: Int) = if (used < 0 || (sent >= KEY_AT && !keyed)) 0 else fifo - ((sent - used) and 0xFFFF)

    private companion object { const val KEY_AT = 1024; const val OP = 7; const val KEYING_NS = 130_000_000L; const val FIRST_NS = 300_000_000L }

    /** A frame from the radio, on the reading thread. */
    private fun frame(type: Int, p: ByteArray, len: Int) {
        fun u8(i: Int) = p[i].toInt() and 255
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        fun hz(i: Int) = (u16(i).toLong() or (u16(i + 2).toLong() shl 16)) * 10
        when (type) {
            Wire.HELLO -> if (len >= 28) {
                val i = RadioInfo((if (u8(0) == Wire.PROTO) "" else "!") + "${u8(1)}.${u8(2)}", hz(4), hz(8), u8(12), u16(13), u16(15),
                    String(p, 17, 11, Charsets.US_ASCII).substringBefore('\u0000'))
                info = i; listener.onInfo(i)
            }
            Wire.STATUS -> if (len >= 13) listener.onStatus(RadioStatus(u8(0), u16(1).toShort().toInt(), hz(3), hz(7), u8(11), u8(12), if (len > 13) u8(13) else -1))
            Wire.AUDIO -> if (len == 57) audio(p, u16(0), u8(2) != 0)
            Wire.CREDIT -> if (len >= 4) synchronized(txLock) { used = u16(0); if (used > 0) keyed = true; txClock?.add(used, System.nanoTime()); latePixels = u16(2); txLock.notifyAll() }
            Wire.TXDONE -> if (len >= 3) { clock.reset(); synchronized(txLock) { latePixels = u16(1); result = TxResult.of(u8(0)); txLock.notifyAll() } }
        }
    }
    /** 36 samples of 12 bits. [idx] numbers the first one, so a gap in the numbers is lost sound of known length. */
    private fun audio(p: ByteArray, idx: Int, fresh: Boolean) {
        clock.add(idx, fresh, System.nanoTime())
        val gap = if (nextIdx < 0) 0 else (idx - nextIdx) and 0xFFFF
        // a lap of the radio's ring is a gap of known length; a restarted stream is not
        if (gap in 1..19200 || (fresh && gap in 1..48000)) listener.onAudio(FloatArray(gap))
        nextIdx = (idx + 36) and 0xFFFF
        val x = FloatArray(36)
        for (i in 0 until 18) {
            val a = p[3 + 3 * i].toInt() and 255; val b = p[4 + 3 * i].toInt() and 255; val c = p[5 + 3 * i].toInt() and 255
            x[2 * i] = ((a or (b and 15 shl 8)) - 2048) / 2048f
            x[2 * i + 1] = ((b shr 4 or (c shl 4)) - 2048) / 2048f
        }
        listener.onAudio(x)
    }
}

/** Receive frequency over a pass: a step only when the shift moved enough to matter. */
class Doppler(private val nominalHz: Double, private val stepHz: Int = 100) {
    private var last = 0L
    /** The frequency to tune, or null while the present one will do. */
    fun update(l: Look?): Long? {
        val f = ((l?.takeIf { it.el > -2 }?.downlink(nominalHz) ?: nominalHz) / 10).let { Math.round(it) * 10 }
        if (last != 0L && abs(f - last) < stepHz) return null
        last = f
        return f
    }
    fun force() { last = 0 }
    private fun abs(v: Long) = if (v < 0) -v else v
}
