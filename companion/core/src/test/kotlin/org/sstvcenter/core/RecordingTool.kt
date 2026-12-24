package org.sstvcenter.core

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/** SSTV_WAV=file.wav SSTV_OUT=dir ./gradlew :core:test --tests '*RecordingTool' */
class RecordingTool {
    @Test fun decode() {
        val f = System.getenv("SSTV_WAV") ?: return
        val (x, rate) = File(f).inputStream().use { Wav.read(it) }
        decodeRecording(x, rate).forEachIndexed { i, r ->
            println("REC $i ${r.mode} vis=${r.fromVis} periods=${r.periods}/${r.mode.periods} sync=${"%.0f".format(r.quality * 100)}% ppm=${"%.0f".format(r.clockPpm)}")
            val b = BufferedImage(r.mode.width, r.mode.height, BufferedImage.TYPE_INT_RGB)
            b.setRGB(0, 0, r.mode.width, r.mode.height, r.picture.argb, 0, r.mode.width)
            ImageIO.write(b, "png", File(System.getenv("SSTV_OUT"), "rec$i.png"))
        }
    }
}
