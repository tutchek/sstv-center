/*
 * Android: the USB port (UsbSerial), AndroidPlatform, sharing of files (FileShare) and the activity.
 */
package org.sstvcenter.app

import android.Manifest
import android.app.PendingIntent
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.sstvcenter.core.Observer
import org.sstvcenter.core.Picture
import org.sstvcenter.core.SerialLink
import org.sstvcenter.core.tr
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.TimeoutException

/** The radio as a CDC-ACM device. Several reads wait in the kernel, so no audio packet is missed. */
class UsbSerial(usb: UsbManager, dev: UsbDevice) : SerialLink {
    private val c = usb.openDevice(dev) ?: throw IOException("USB")
    private val ifs = (0 until dev.interfaceCount).map { dev.getInterface(it) }
    private val control = ifs.first { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
    private val data = ifs.first { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA }
    private val eps = (0 until data.endpointCount).map { data.getEndpoint(it) }
    private val input = eps.first { it.direction == UsbConstants.USB_DIR_IN }
    private val output = eps.first { it.direction == UsbConstants.USB_DIR_OUT }
    private val requests: List<UsbRequest>
    @Volatile private var open = true

    init {
        if (!c.claimInterface(control, true) || !c.claimInterface(data, true)) { c.close(); throw IOException("USB") }
        c.controlTransfer(0x21, 0x20, 0, control.id, byteArrayOf(0, 0xC2.toByte(), 1, 0, 0, 0, 8), 7, 500)     // 115200 8N1
        c.controlTransfer(0x21, 0x22, 3, control.id, null, 0, 500)                                              // DTR + RTS
        requests = List(16) { UsbRequest().apply { initialize(c, input); clientData = ByteBuffer.allocate(256); queue(clientData as ByteBuffer) } }
    }
    override fun read(buf: ByteArray): Int {
        val r = try { c.requestWait(50) } catch (e: TimeoutException) { return 0 } ?: throw IOException("USB read")
        if (!open) throw IOException("closed")
        val b = r.clientData as ByteBuffer
        val n = b.position(); b.flip(); b.get(buf, 0, n); b.clear()
        if (!r.queue(b)) throw IOException("USB read, gone")
        return n
    }
    override fun write(buf: ByteArray, len: Int) { val t = System.nanoTime(); val n = c.bulkTransfer(output, buf, len, 500); if (n != len) throw IOException("USB write $n of $len after ${(System.nanoTime() - t) / 1_000_000} ms") }
    override fun close() {
        if (!open) return
        open = false
        runCatching { c.controlTransfer(0x21, 0x22, 0, control.id, null, 0, 200) }
        requests.forEach { runCatching { it.cancel() } }
        c.releaseInterface(data); c.releaseInterface(control); c.close()
    }
}

/** Android's side of Platform. Dialogs and permissions need an activity, which comes and goes; [activity] is the present one or null. */
class AndroidPlatform(private val app: Context) : Platform {
    @Volatile var activity: MainActivity? = null
    override val dir: File = app.getExternalFilesDir(null) ?: app.filesDir
    override val privateDir: File get() = app.filesDir
    override val shareLabel get() = tr("Share")
    private var asked: String? = null

    override fun openRadio(): SerialLink? {
        val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
        val d = usb.deviceList.values.find { it.vendorId == 0x36B7 } ?: run { asked = null; return null }
        if (!usb.hasPermission(d)) {
            if (asked != d.deviceName) {
                asked = d.deviceName
                usb.requestPermission(d, PendingIntent.getBroadcast(app, 0, Intent("org.sstvcenter.USB").setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE))
            }
            return null
        }
        return UsbSerial(usb, d)
    }
    override fun pick(images: Boolean, done: (InputStream) -> Unit) { activity?.pick(if (images) "image/*" else "*/*") { u -> Thread { app.contentResolver.openInputStream(u)?.let(done) }.start() } }
    override fun decodeImage(s: InputStream): Picture? {
        val b = s.readBytes()
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(b, 0, b.size, o)
        o.inJustDecodeBounds = false; o.inSampleSize = 1
        while (minOf(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= 800) o.inSampleSize *= 2
        val i = BitmapFactory.decodeByteArray(b, 0, b.size, o) ?: return null
        return Picture(i.width, i.height, IntArray(i.width * i.height).also { i.getPixels(it, 0, i.width, 0, 0, i.width, i.height) })
    }
    private fun image(p: Picture) = Bitmap.createBitmap(p.argb, p.width, p.height, Bitmap.Config.ARGB_8888)
    override fun fit(src: Picture?, w: Int, h: Int, fill: Boolean): Picture {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888); val g = Canvas(out)
        if (src == null) g.drawColor(0xFF1F4A3C.toInt())
        else {
            g.drawColor(0xFF000000.toInt())
            val k = if (fill) maxOf(w / src.width.toFloat(), h / src.height.toFloat()) else minOf(w / src.width.toFloat(), h / src.height.toFloat())
            val sw = src.width * k; val sh = src.height * k
            g.drawBitmap(image(src), Rect(0, 0, src.width, src.height), RectF((w - sw) / 2, (h - sh) / 2, (w + sw) / 2, (h + sh) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return Picture(w, h, IntArray(w * h).also { out.getPixels(it, 0, w, 0, 0, w, h) })
    }
    @android.annotation.SuppressLint("MissingPermission")
    override fun openSound(input: String, output: String): SoundPort? {
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { activity?.askMicrophone(); return null }
        // no noise suppression or gain control: they take SSTV for noise
        val raw = (app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val mic = AudioRecord(if (raw) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION, 48000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 96000)
        if (mic.state != AudioRecord.STATE_INITIALIZED) { mic.release(); throw IOException(tr("the microphone is in use")) }
        mic.startRecording()
        return object : SoundPort {
            private val b = ShortArray(4800); private val lock = Any(); @Volatile private var open = true
            override fun read(buf: FloatArray): Int = synchronized(lock) {
                if (!open) throw IOException("closed")
                val n = mic.read(b, 0, minOf(b.size, buf.size))
                if (n < 0) throw IOException(tr("microphone (%d)", n))
                for (k in 0 until n) buf[k] = b[k] / 32768f
                n
            }
            override fun play(x: FloatArray, going: (Int) -> Boolean) {
                val t = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(38400).build()
                try {
                    t.play(); var n = 0; val p = ShortArray(2400)
                    while (n < x.size) {
                        val m = minOf(p.size, x.size - n)
                        for (k in 0 until m) p[k] = (x[n + k] * 32767).toInt().toShort()
                        if (t.write(p, 0, m) < 0) throw IOException(tr("the speaker does not play"))
                        n += m
                        if (!going(n)) { t.pause(); t.flush(); return }
                    }
                    t.stop(); Thread.sleep(450)                  // the buffer plays out
                } finally { t.release() }
            }
            override fun close() { open = false; synchronized(lock) { mic.stop(); mic.release() } }
        }
    }
    /** Whatever the phone's own decoders play: OGG, MP3, M4A, FLAC, WAV... */
    override fun decodeAudio(s: InputStream): Pair<FloatArray, Int> {
        val tmp = File.createTempFile("zaznam", null, app.cacheDir)
        val x = MediaExtractor()
        try {
            tmp.outputStream().use { s.copyTo(it) }
            x.setDataSource(tmp.path)
            val t = (0 until x.trackCount).find { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } ?: throw IOException(tr("there is no sound in it"))
            x.selectTrack(t)
            var fmt = x.getTrackFormat(t)
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            var out = FloatArray(1 shl 20); var n = 0; var fed = false
            try {
                c.configure(fmt, null, null, 0); c.start(); val i = MediaCodec.BufferInfo()
                while (true) {
                    if (!fed) c.dequeueInputBuffer(5000).let { b -> if (b >= 0) {
                        val l = x.readSampleData(c.getInputBuffer(b)!!, 0)
                        if (l < 0) { c.queueInputBuffer(b, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true } else { c.queueInputBuffer(b, 0, l, x.sampleTime, 0); x.advance() }
                    } }
                    val o = c.dequeueOutputBuffer(i, 5000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) fmt = c.outputFormat
                    if (o < 0) continue
                    val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    val p = c.getOutputBuffer(o)!!.apply { position(i.offset); limit(i.offset + i.size) }.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                    while (p.remaining() >= ch) { var v = 0f; repeat(ch) { v += p.get() }; if (n == out.size) out = out.copyOf(2 * n); out[n++] = v / (32768f * ch) }
                    c.releaseOutputBuffer(o, false)
                    if (i.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            } finally { c.release() }
            return Pair(out.copyOf(n), fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE))
        } finally { x.release(); tmp.delete() }
    }
    override fun bitmap(p: Picture): ImageBitmap = image(p).asImageBitmap()
    override fun savePng(p: Picture, f: File) { f.outputStream().use { image(p).compress(Bitmap.CompressFormat.PNG, 100, it) } }
    override fun saveAs(f: File) { activity?.save(f.name) { u -> Thread { runCatching { app.contentResolver.openOutputStream(u, "wt")!!.use { o -> f.inputStream().use { it.copyTo(o) } } }.onFailure { e -> activity?.say(tr("Saving failed: %s", e.message)) } }.start() } }
    override fun share(f: File) {
        val u = Uri.Builder().scheme("content").authority("org.sstvcenter.app.files").appendPath(f.parentFile!!.name).appendPath(f.name).build()
        val i = Intent(Intent.ACTION_SEND).setType(mime(f.name)).putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = android.content.ClipData.newRawUri(null, u)
        activity?.runOnUiThread { activity?.startActivity(Intent.createChooser(i, null)) }
    }
    override val locate: (((Observer?) -> Unit) -> Unit) = { f -> activity?.locate(f) }
}

private fun mime(name: String) = when (name.substringAfterLast('.')) { "png" -> "image/png"; "log" -> "text/plain"; "adi" -> "application/octet-stream"; else -> "audio/wav" }

/** Hands shared pictures, recordings and the log of transmissions to other apps. */
class FileShare : ContentProvider() {
    private fun file(u: Uri): File {
        val s = u.pathSegments; val dir = context!!.getExternalFilesDir(null) ?: context!!.filesDir
        if (s.size == 2 && s[1] == "vysilani.log") return File(dir, s[1])
        require(s.size == 2 && s[0] in setOf("obrazky", "zaznamy", "denik") && !s[1].contains("..") && !s[1].contains('/'))
        return File(File(dir, s[0]), s[1])
    }
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri) = mime(uri.path!!)
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) =
        android.database.MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply { val f = file(uri); addRow(arrayOf(f.name, f.length())) }
    override fun insert(uri: Uri, v: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}

/** The only activity. Center outlives it, so a turned or closed screen does not stop a transmission. */
class MainActivity : ComponentActivity() {
    companion object { private var center: Center? = null }      // outlives the activity: a picture takes minutes
    private var picked: ((Uri) -> Unit)? = null
    private var located: ((Observer?) -> Unit)? = null
    private val picker = registerForActivityResult(ActivityResultContracts.GetContent()) { u -> u?.let { picked?.invoke(it) } }
    private var saved: ((Uri) -> Unit)? = null
    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { u -> u?.let { saved?.invoke(it) } }
    fun save(name: String, f: (Uri) -> Unit) { saved = f; saver.launch(name) }
    fun say(s: String) = runOnUiThread { android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show() }
    private val asker = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) locate(located ?: {}) }

    private val micAsker = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var micAsked = false
    fun askMicrophone() = runOnUiThread { if (!micAsked) { micAsked = true; micAsker.launch(Manifest.permission.RECORD_AUDIO) } }
    fun pick(type: String, f: (Uri) -> Unit) { picked = f; picker.launch(type) }
    fun locate(f: (Observer?) -> Unit) {
        located = f
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) { asker.launch(Manifest.permission.ACCESS_COARSE_LOCATION); return }
        val m = getSystemService(LOCATION_SERVICE) as LocationManager
        fun give(l: android.location.Location?) = f(l?.let { Observer(it.latitude, it.longitude, it.altitude) })
        val last = m.getProviders(true).mapNotNull { m.getLastKnownLocation(it) }.maxByOrNull { it.time }
        if (last != null) give(last)
        else if (android.os.Build.VERSION.SDK_INT >= 30 && m.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) m.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, mainExecutor) { give(it) }
    }
    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        enableEdgeToEdge(androidx.activity.SystemBarStyle.dark(0), androidx.activity.SystemBarStyle.dark(0))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val c = center ?: Center(AndroidPlatform(applicationContext)).also { center = it }
        (c.platform as AndroidPlatform).activity = this
        setContent { App(c) }
    }
    override fun onDestroy() { (center?.platform as? AndroidPlatform)?.let { if (it.activity === this) it.activity = null }; super.onDestroy() }
}
