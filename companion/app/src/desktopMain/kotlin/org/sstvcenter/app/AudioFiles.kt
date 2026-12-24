/*
 * Reading recordings on the PC. Android has its own decoders (AndroidPlatform.decodeAudio).
 */
package org.sstvcenter.app

import com.jcraft.jogg.Packet
import com.jcraft.jogg.Page
import com.jcraft.jogg.StreamState
import com.jcraft.jogg.SyncState
import com.jcraft.jorbis.Block
import com.jcraft.jorbis.Comment
import com.jcraft.jorbis.DspState
import com.jcraft.jorbis.Info
import io.github.jaredmdobson.concentus.OpusDecoder
import javazoom.jl.decoder.Bitstream
import javazoom.jl.decoder.Decoder
import javazoom.jl.decoder.SampleBuffer
import org.sstvcenter.core.Wav
import org.sstvcenter.core.tr

/** WAV, OGG (Vorbis and Opus) and MP3 to mono samples; the kind is told by the content, not the name. */
object AudioFiles {
    private class Out { var a = FloatArray(1 shl 20); var n = 0; fun add(v: Float) { if (n == a.size) a = a.copyOf(2 * n); a[n++] = v }; fun get() = a.copyOf(n) }

    fun read(b: ByteArray): Pair<FloatArray, Int> {
        fun tag(s: String, at: Int = 0) = b.size > at + s.length && s.indices.all { b[at + it] == s[it].code.toByte() }
        return when {
            tag("RIFF") -> Wav.read(b.inputStream())
            tag("OggS") -> ogg(b)
            tag("ID3") || (b.size > 2 && b[0] == 0xFF.toByte() && b[1].toInt() and 0xE0 == 0xE0) -> mp3(b)
            else -> error(tr("only WAV, OGG, Opus and MP3 can be read"))
        }
    }

    private fun ogg(b: ByteArray): Pair<FloatArray, Int> {
        val sync = SyncState().apply { init() }; sync.wrote(sync.buffer(b.size).let { b.copyInto(sync.data, it); b.size })
        val page = Page(); val packet = Packet(); val stream = StreamState(); var serial: Int? = null; var count = 0
        val out = Out(); var rate = 0
        var opus: OpusDecoder? = null; var opusCh = 1; val pcm = ShortArray(5760 * 2)
        val info = Info().apply { init() }; val comment = Comment().apply { init() }; val dsp = DspState(); val block = Block(dsp)
        while (true) {
            val got = sync.pageout(page)
            if (got == 0) break
            if (got < 0) continue
            if (serial == null) { serial = page.serialno(); stream.init(page.serialno()) }
            if (page.serialno() != serial) continue
            stream.pagein(page)
            while (stream.packetout(packet) == 1) {
                val i = count++
                fun isOpus() = packet.bytes >= 19 && String(packet.packet_base, packet.packet, 8, Charsets.ISO_8859_1) == "OpusHead"
                if (i == 0 && isOpus()) { opusCh = packet.packet_base[packet.packet + 9].toInt(); require(opusCh in 1..2) { tr("Opus with %d channels", opusCh) }; opus = OpusDecoder(48000, opusCh); rate = 48000; continue }
                val o = opus
                if (o != null) {
                    if (i == 1) continue                                  // tags
                    val n = o.decode(packet.packet_base, packet.packet, packet.bytes, pcm, 0, 5760, false)
                    for (k in 0 until n) { var v = 0f; for (c in 0 until opusCh) v += pcm[k * opusCh + c]; out.add(v / (32768f * opusCh)) }
                    continue
                }
                if (i < 3) {
                    require(info.synthesis_headerin(comment, packet) >= 0) { tr("this OGG holds neither Vorbis nor Opus") }
                    if (i == 2) { dsp.synthesis_init(info); block.init(dsp); rate = info.rate }
                    continue
                }
                if (block.synthesis(packet) == 0) dsp.synthesis_blockin(block)
                val p = arrayOfNulls<Array<FloatArray>>(1); val at = IntArray(info.channels)
                while (true) {
                    val n = dsp.synthesis_pcmout(p, at)
                    if (n <= 0) break
                    for (k in 0 until n) { var v = 0f; for (c in 0 until info.channels) v += p[0]!![c][at[c] + k]; out.add(v / info.channels) }
                    dsp.synthesis_read(n)
                }
            }
        }
        require(out.n > 0) { tr("there is no sound in it") }
        return Pair(out.get(), rate)
    }

    private fun mp3(b: ByteArray): Pair<FloatArray, Int> {
        val s = Bitstream(b.inputStream()); val d = Decoder(); val out = Out(); var rate = 0
        while (true) {
            val h = s.readFrame() ?: break
            val f = d.decodeFrame(h, s) as SampleBuffer; val ch = f.channelCount; rate = f.sampleFrequency
            for (k in 0 until f.bufferLength / ch) { var v = 0f; for (c in 0 until ch) v += f.buffer[k * ch + c]; out.add(v / (32768f * ch)) }
            s.closeFrame()
        }
        require(out.n > 0) { tr("there is no sound in it") }
        return Pair(out.get(), rate)
    }
}
