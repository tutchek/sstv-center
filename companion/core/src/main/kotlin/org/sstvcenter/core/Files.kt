package org.sstvcenter.core

/** Decodes a whole recording. */
fun decodeRecording(x: FloatArray, rate: Int, setup: Decoder.() -> Unit = {}): List<Reception> {
    val out = ArrayList<Reception>()
    val d = Decoder(object : Decoder.Listener { override fun onEnd(r: Reception) { out += r } })
    d.setup()
    d.push(resample(x, rate, d.rate)); d.push(FloatArray(d.rate / 2)); d.stop()
    return out
}
