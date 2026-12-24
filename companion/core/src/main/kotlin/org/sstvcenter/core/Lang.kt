/*
 * The languages of the app. The English text stands in the code and is the key: tr("Stopped"), tr("Tuning to %s", f).
 * To add a language: a file lang-xx.txt next to lang-cs.txt and its name in Lang.names. LangTest tells what is missing.
 */
package org.sstvcenter.core

import java.util.Locale

object Lang {
    /** Code to the language's own name; every one but English has its lang-xx.txt. */
    val names = linkedMapOf("en" to "English", "cs" to "Čeština")
    @Volatile var current = "en"; private set
    @Volatile private var table = emptyMap<String, String>()
    /** For numbers and the names of days. */
    val locale: Locale get() = if (current == "en") Locale.UK else Locale.forLanguageTag(current)

    /** The system's language when there is a translation, else English. */
    fun system() = Locale.getDefault().language.takeIf { it in names } ?: "en"
    fun use(code: String) { val c = code.takeIf { it in names } ?: "en"; table = load(c); current = c }
    fun load(code: String): Map<String, String> = if (code == "en") emptyMap() else
        Lang::class.java.getResourceAsStream("/org/sstvcenter/core/lang-$code.txt")!!.bufferedReader().readLines()
            .filter { !it.startsWith("#") && " => " in it }.associate { it.substringBefore(" => ") to it.substringAfter(" => ") }
    internal fun text(english: String) = table[english] ?: english
}

/** [english] in the language of the app; with [a] it is a format as of String.format. */
fun tr(english: String, vararg a: Any?): String = Lang.text(english).let { if (a.isEmpty()) it else String.format(Lang.locale, it, *a) }
