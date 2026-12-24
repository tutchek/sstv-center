/*
 * Everything that is done differently on a PC and on Android. DesktopPlatform is in desktopMain/Main.kt, AndroidPlatform in androidMain/MainActivity.kt.
 * Tests put their own in its place.
 */
package org.sstvcenter.app

import androidx.compose.ui.graphics.ImageBitmap
import org.sstvcenter.core.Observer
import org.sstvcenter.core.Picture
import org.sstvcenter.core.SerialLink
import java.io.File
import java.io.InputStream

/** Mono sound at 48 kHz. */
interface SoundPort : java.io.Closeable {
    /** Blocks for a while; the samples read. Throws when closed. */
    fun read(buf: FloatArray): Int
    /** Plays [x], blocking; [going] is asked every few tens of ms with the samples played, false stops. */
    fun play(x: FloatArray, going: (Int) -> Boolean)
}

/** What differs between the PC and Android. */
interface Platform {
    /** Pictures, recordings, the settings and the orbital elements. */
    val dir: File
    /** For what other apps must not read. */
    val privateDir: File get() = dir
    /** The radio's port opened, or null when no radio is there (or its permission was not given yet). */
    fun openRadio(): SerialLink?
    /** Microphones and speakers to choose from; empty: only the default ones. */
    fun soundInputs(): List<String> = emptyList()
    fun soundOutputs(): List<String> = emptyList()
    /** The microphone and speaker for a test without radios, null while the permission is missing. Empty names: the defaults. */
    fun openSound(input: String, output: String): SoundPort?
    /** Lets the user pick a picture / a recording; the callback comes on any thread. */
    fun pick(images: Boolean, done: (InputStream) -> Unit)
    fun decodeImage(s: InputStream): Picture?
    /** A recording as mono samples and their rate. */
    fun decodeAudio(s: InputStream): Pair<FloatArray, Int>
    /** [src] over the whole [w] x [h] ([fill]: cropped, else with borders). */
    fun fit(src: Picture?, w: Int, h: Int, fill: Boolean): Picture
    fun bitmap(p: Picture): ImageBitmap
    fun savePng(p: Picture, f: File)
    /** Shares the file (Android) or shows it in its folder (PC). */
    fun share(f: File)
    /** Lets the user choose where to put a copy. */
    fun saveAs(f: File)
    val shareLabel: String
    /** The device's own position; null: not available. */
    val locate: (((Observer?) -> Unit) -> Unit)?
}
