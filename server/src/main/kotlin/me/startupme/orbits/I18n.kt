package me.startupme.orbits

import com.google.protobuf.Struct
import com.google.protobuf.util.JsonFormat

/**
 * Translations of the text the server shows people (docs/i18n.md): web pages, push notifications, mail fragments.
 * English is the source text and the key; `i18n/<locale>.json` maps it to a translation, and anything missing stays
 * English. The same files are served at /i18n/ for the console, the consent screen and the reset page.
 */
object I18n {
    val SUPPORTED = listOf("en", "ko", "ja", "de")

    /** ORBITS_DEFAULT_LOCALE: for accounts without a language and requests without Accept-Language. */
    @Volatile var defaultLocale = "en"

    private val catalogs: Map<String, Map<String, String>> = SUPPORTED.filter { it != "en" }.associateWith { locale ->
        val json = I18n::class.java.getResource("/i18n/$locale.json")?.readText() ?: error("i18n/$locale.json is missing")
        Struct.newBuilder().also { JsonFormat.parser().merge(json, it) }.build().fieldsMap.mapValues { it.value.stringValue }
    }

    fun catalog(locale: String): Map<String, String> = catalogs[locale].orEmpty()

    /** A supported locale for a tag like "ko-KR", or null. */
    fun supported(tag: String?): String? = tag?.trim()?.lowercase()?.split('-', '_')?.firstOrNull()?.takeIf { it in SUPPORTED }

    fun localeOf(tag: String?): String = supported(tag) ?: defaultLocale

    /** The best supported language of an Accept-Language header, by q-value, or null. */
    fun fromAcceptLanguage(header: String?): String? = header.orEmpty().split(',').mapNotNull { part ->
        val pieces = part.split(';')
        val q = pieces.drop(1).firstOrNull { it.trim().startsWith("q=") }?.trim()?.removePrefix("q=")?.toDoubleOrNull() ?: 1.0
        supported(pieces[0])?.let { it to q }
    }.filter { it.second > 0 }.maxByOrNull { it.second }?.first

    /** [text] in [locale], with {name} placeholders filled from [vars]. */
    fun t(locale: String, text: String, vararg vars: Pair<String, Any>): String {
        var out = catalogs[locale]?.get(text) ?: text
        for ((k, v) in vars) out = out.replace("{$k}", v.toString())
        return out
    }
}
