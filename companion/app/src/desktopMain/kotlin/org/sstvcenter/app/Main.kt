package org.sstvcenter.app

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.fazecast.jSerialComm.SerialPort
import org.sstvcenter.core.Observer
import org.sstvcenter.core.Picture
import org.sstvcenter.core.SerialLink
import org.sstvcenter.core.tr
import java.awt.Color
import java.awt.Desktop
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.imageio.ImageIO
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine
import javax.sound.sampled.TargetDataLine

private val held = ArrayList<java.nio.channels.FileLock>()

/** The PC: jSerialComm for the port, javax.sound for the sound test, AWT for file dialogs and pictures. */
class DesktopPlatform : Platform {
    /** A second window at the same time gets a folder of its own, so that the two do not share settings and pictures. */
    private val home: Pair<File, Int> = run {
        val base = System.getenv("SSTV_CENTER_DIR") ?: "${System.getProperty("user.home")}/SSTV Center"
        generateSequence(1) { it + 1 }.map { File(if (it == 1) base else "$base $it") to it }.first { (d, _) -> d.mkdirs(); claim(d) }
    }
    override val dir get() = home.first
    val instance get() = home.second
    private fun claim(d: File): Boolean { val c = java.io.RandomAccessFile(File(d, ".lock"), "rw").channel; val l = runCatching { c.tryLock() }.getOrNull(); if (l == null) c.close() else held += l; return l != null }

    private val sound = AudioFormat(48000f, 16, 1, true, false)
    private fun mixers(line: Class<*>) = AudioSystem.getMixerInfo().filter { runCatching { AudioSystem.getMixer(it).isLineSupported(DataLine.Info(line, sound)) }.getOrDefault(false) }
    override fun soundInputs() = mixers(TargetDataLine::class.java).map { it.name }
    override fun soundOutputs() = mixers(SourceDataLine::class.java).map { it.name }
    override fun openSound(input: String, output: String): SoundPort {
        val i = DataLine.Info(TargetDataLine::class.java, sound); val o = DataLine.Info(SourceDataLine::class.java, sound)
        fun mixer(n: String, c: Class<*>) = if (n.isEmpty()) null else AudioSystem.getMixer(mixers(c).find { it.name == n } ?: throw IOException(tr("there is no device %s", n)))
        val mic = (mixer(input, TargetDataLine::class.java)?.getLine(i) ?: AudioSystem.getLine(i)) as TargetDataLine
        mic.open(sound, 48000); mic.start()
        val out = mixer(output, SourceDataLine::class.java)
        return object : SoundPort {
            private val b = ByteArray(9600)
            override fun read(buf: FloatArray): Int {
                val n = mic.read(b, 0, minOf(b.size, 2 * buf.size)) / 2
                if (n <= 0 && !mic.isOpen) throw IOException(tr("the microphone was disconnected"))
                for (k in 0 until n) buf[k] = ((b[2 * k].toInt() and 255) or (b[2 * k + 1].toInt() shl 8)) / 32768f
                return n
            }
            override fun play(x: FloatArray, going: (Int) -> Boolean) {
                val l = (out?.getLine(o) ?: AudioSystem.getLine(o)) as SourceDataLine
                l.open(sound, 19200)                             // 200 ms
                try {
                    l.start(); var n = 0; val p = ByteArray(4800)
                    while (n < x.size) {
                        val m = minOf(2400, x.size - n)
                        for (k in 0 until m) { val v = (x[n + k] * 32767).toInt(); p[2 * k] = v.toByte(); p[2 * k + 1] = (v shr 8).toByte() }
                        l.write(p, 0, 2 * m); n += m
                        if (!going(n)) { l.flush(); return }
                    }
                    l.drain()
                } finally { l.close() }
            }
            override fun close() { mic.stop(); mic.close() }
        }
    }
    override val shareLabel get() = tr("Show in folder")
    override val locate = null

    override fun openRadio(): SerialLink? {
        val p = SerialPort.getCommPorts().find { it.vendorID == 0x36B7 } ?: return null
        p.setComPortParameters(115200, 8, SerialPort.ONE_STOP_BIT, SerialPort.NO_PARITY)
        p.setComPortTimeouts(SerialPort.TIMEOUT_READ_SEMI_BLOCKING, 50, 0)
        if (!p.openPort()) throw IOException(p.systemPortName)
        p.setDTR()
        return object : SerialLink {
            override fun read(buf: ByteArray): Int { val n = p.readBytes(buf, buf.size); if (n < 0) throw IOException("port closed"); return n }
            override fun write(buf: ByteArray, len: Int) { if (p.writeBytes(buf, len) != len) throw IOException("write failed") }
            override fun close() { p.closePort() }
        }
    }
    override fun pick(images: Boolean, done: (InputStream) -> Unit) = EventQueue.invokeLater {
        val d = FileDialog(null as Frame?, if (images) tr("Choose a picture") else tr("Choose a sound recording"), FileDialog.LOAD)
        d.file = if (images) "*.png;*.jpg;*.jpeg;*.bmp;*.gif" else "*.wav;*.ogg;*.oga;*.opus;*.mp3"
        d.isVisible = true
        val f = d.files.firstOrNull() ?: return@invokeLater
        Thread { done(f.inputStream()) }.start()
    }
    override fun decodeImage(s: InputStream): Picture? {
        val i = ImageIO.read(s) ?: return null
        val c = BufferedImage(i.width, i.height, BufferedImage.TYPE_INT_RGB).also { it.createGraphics().apply { drawImage(i, 0, 0, null); dispose() } }
        return Picture(c.width, c.height, c.getRGB(0, 0, c.width, c.height, null, 0, c.width))
    }
    private fun image(p: Picture) = BufferedImage(p.width, p.height, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, p.width, p.height, p.argb, 0, p.width) }

    override fun fit(src: Picture?, w: Int, h: Int, fill: Boolean): Picture {
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB); val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        if (src == null) { g.color = Color(0x1F4A3C); g.fillRect(0, 0, w, h) }
        else {
            val k = if (fill) maxOf(w / src.width.toDouble(), h / src.height.toDouble()) else minOf(w / src.width.toDouble(), h / src.height.toDouble())
            // halve first: a large photo scaled in one step would alias
            var i = image(src)
            while (i.width / 2 >= src.width * k && i.width > 2) i = BufferedImage(i.width / 2, i.height / 2, BufferedImage.TYPE_INT_RGB).also { b ->
                b.createGraphics().apply { setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR); drawImage(i, 0, 0, b.width, b.height, null); dispose() } }
            val sw = (src.width * k).toInt(); val sh = (src.height * k).toInt()
            g.drawImage(i, (w - sw) / 2, (h - sh) / 2, sw, sh, null)
        }
        g.dispose()
        return Picture(w, h, out.getRGB(0, 0, w, h, null, 0, w))
    }
    override fun decodeAudio(s: InputStream) = AudioFiles.read(s.readBytes())
    override fun bitmap(p: Picture): ImageBitmap = image(p).toComposeImageBitmap()
    override fun savePng(p: Picture, f: File) { if (!ImageIO.write(image(p), "png", f)) throw IOException("PNG") }
    override fun saveAs(f: File) = EventQueue.invokeLater {
        val d = FileDialog(null as Frame?, tr("Save the log"), FileDialog.SAVE); d.file = f.name; d.isVisible = true
        d.files.firstOrNull()?.let { f.copyTo(it, true) }       // the dialog has asked about an existing one
    }
    override fun share(f: File) { runCatching { ProcessBuilder("explorer.exe", "/select,${f.absolutePath}").start() }.onFailure { Desktop.getDesktop().open(f.parentFile) } }
}

fun main() {
    val p = DesktopPlatform(); val c = Center(p)
    application {
        Window({ c.close(); exitApplication() }, rememberWindowState(size = DpSize(900.dp, 900.dp)), title = if (p.instance == 1) "SSTV Center" else "SSTV Center ${p.instance}") { App(c) }
    }
}
