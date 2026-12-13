package suwayomi.tachidesk.launcher

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.text.MessageFormat
import java.util.Locale
import java.util.Properties

data class LanguageOption(
    val code: String?,
    val nativeName: String,
) {
    override fun toString(): String = nativeName
}

object I18n {
    val supportedLocales: List<String> =
        listOf(
            "en",
            "tr",
            "ar",
            "bn",
            "ca",
            "da",
            "de",
            "el",
            "es",
            "fa",
            "fil",
            "fr",
            "he",
            "hu",
            "id",
            "it",
            "ja",
            "ko",
            "nb",
            "nl",
            "pl",
            "pt",
            "pt-BR",
            "ro",
            "ru",
            "sk",
            "sr",
            "sv",
            "ta",
            "th",
            "uk",
            "vi",
            "zh-Hans",
            "zh-Hant",
        )

    private val nativeNames: Map<String, String> =
        mapOf(
            "en" to "English",
            "tr" to "Türkçe",
            "ar" to "العربية",
            "bn" to "বাংলা",
            "ca" to "Català",
            "da" to "Dansk",
            "de" to "Deutsch",
            "el" to "Ελληνικά",
            "es" to "Español",
            "fa" to "فارسی",
            "fil" to "Filipino",
            "fr" to "Français",
            "he" to "עברית",
            "hu" to "Magyar",
            "id" to "Bahasa Indonesia",
            "it" to "Italiano",
            "ja" to "日本語",
            "ko" to "한국어",
            "nb" to "Norsk bokmål",
            "nl" to "Nederlands",
            "pl" to "Polski",
            "pt" to "Português",
            "pt-BR" to "Português (Brasil)",
            "ro" to "Română",
            "ru" to "Русский",
            "sk" to "Slovenčina",
            "sr" to "Српски",
            "sv" to "Svenska",
            "ta" to "தமிழ்",
            "th" to "ไทย",
            "uk" to "Українська",
            "vi" to "Tiếng Việt",
            "zh-Hans" to "简体中文",
            "zh-Hant" to "繁體中文",
        )

    private val systemLocale: Locale = Locale.getDefault()

    private val fallbackMessages: Properties by lazy { loadProperties("en") }

    @Volatile
    var currentLocaleCode: String = resolveLocaleCode(null)
        private set

    @Volatile
    private var activeMessages: Properties = loadProperties(currentLocaleCode)

    fun init(savedLanguageCode: String?) {
        setLocale(savedLanguageCode)
    }

    fun setLocale(savedLanguageCode: String?) {
        val code = resolveLocaleCode(savedLanguageCode)
        currentLocaleCode = code
        activeMessages = loadProperties(code)
    }

    fun languageOptions(): List<LanguageOption> =
        buildList {
            add(LanguageOption(null, tr("misc.language.system")))
            for (code in supportedLocales) {
                add(LanguageOption(code, nativeNames[code] ?: code))
            }
        }

    fun resolveLocaleCode(
        preferredCode: String?,
        osLocale: Locale = systemLocale,
    ): String {
        val trimmed = preferredCode?.trim()?.takeIf { it.isNotEmpty() }
        if (trimmed != null) {
            return matchLocaleTag(trimmed) ?: "en"
        }
        return resolveOsLocale(osLocale)
    }

    private fun resolveOsLocale(locale: Locale): String {
        val rawLang =
            when (val l = locale.language.lowercase(Locale.ROOT)) {
                "iw" -> "he"
                "in" -> "id"
                "no", "nn" -> "nb"
                "tl" -> "fil"
                else -> l
            }
        val country = locale.country.uppercase(Locale.ROOT)
        val script = locale.script

        if (rawLang == "zh") {
            return if (script.equals("Hant", ignoreCase = true) || country in setOf("TW", "HK", "MO")) {
                "zh-Hant"
            } else {
                "zh-Hans"
            }
        }
        if (rawLang == "pt" && country == "BR") {
            return "pt-BR"
        }
        if (country.isNotEmpty()) {
            val tag = "$rawLang-$country"
            if (tag in supportedLocales) {
                return tag
            }
        }
        return if (rawLang in supportedLocales) rawLang else "en"
    }

    private fun matchLocaleTag(tag: String): String? {
        val normalized = tag.replace('_', '-')
        supportedLocales.firstOrNull { it.equals(normalized, ignoreCase = true) }?.let { return it }
        val lang = normalized.substringBefore('-').lowercase(Locale.ROOT)
        return when (lang) {
            "iw" -> "he"
            "in" -> "id"
            "no", "nn" -> "nb"
            "tl" -> "fil"
            "zh" -> if (normalized.contains("hant", true) || normalized.endsWith("-tw", true) || normalized.endsWith("-hk", true)) "zh-Hant" else "zh-Hans"
            else -> supportedLocales.firstOrNull { it.equals(lang, ignoreCase = true) }
        }
    }

    fun loadProperties(localeCode: String): Properties {
        val props = Properties()
        val resourcePath =
            if (localeCode == "en") {
                "/i18n/messages.properties"
            } else {
                "/i18n/messages_${localeCode.replace('-', '_')}.properties"
            }
        val stream = I18n::class.java.getResourceAsStream(resourcePath) ?: return props
        stream.use { input ->
            InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                props.load(reader)
            }
        }
        return props
    }

    fun tr(
        key: String,
        vararg args: Any,
    ): String {
        val raw = activeMessages.getProperty(key) ?: fallbackMessages.getProperty(key) ?: key
        return if (args.isEmpty()) {
            raw
        } else {
            MessageFormat(raw, Locale.forLanguageTag(currentLocaleCode)).format(args)
        }
    }
}
