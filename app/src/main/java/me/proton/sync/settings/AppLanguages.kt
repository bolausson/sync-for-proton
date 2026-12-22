package me.proton.sync.settings

/**
 * The Language row's languages (SyncSettingsActivity.setupLanguageSelector): each one's tag and its name in its own
 * language, in the order the row's picker lists them, alphabetically by name. The row shows the name of the language
 * chosen in the app, in that language.
 *
 * The row's value hyphenates and is held to 140dp (2.2.10, B-032, Widget.SyncForProton.Label). Dutch "Nederlands" and
 * Slovak "Slovenčina" are wider than that at Android's font size 2.0, and Android 12 has no hyphenation rules for either
 * language, so they carry soft hyphens ([SoftHyphens]) at their syllables; a word of a language Android has rules for
 * breaks by them. The picker's list does not hyphenate, where they do nothing. The order is that of the names as they
 * read, without the soft hyphens: a soft hyphen sorts after the letters a to z, so "Slo|ven|či|na" would have gone after
 * "Slovenščina". The word-breaks verb lays each language's name out in the row's value (WordBreakDebug).
 */
internal object AppLanguages {
    val BY_NAME: List<Pair<String, String>> = listOf(
        "bg" to "\u0411\u044a\u043b\u0433\u0430\u0440\u0441\u043a\u0438",  // Bulgarian
        "cs" to "\u010Ce\u0161tina",       // Czech
        "da" to "Dansk",                    // Danish
        "de" to "Deutsch",                  // German
        "et" to "Eesti",                    // Estonian
        "en" to "English",                  // English
        "es" to "Espa\u00f1ol",             // Spanish
        "fr" to "Fran\u00e7ais",            // French
        "ga" to "Gaeilge",                  // Irish
        "hr" to "Hrvatski",                 // Croatian
        "it" to "Italiano",                 // Italian
        "lv" to "Latvie\u0161u",            // Latvian
        "lt" to "Lietuvi\u0173",            // Lithuanian
        "hu" to "Magyar",                   // Hungarian
        "mt" to "Malti",                    // Maltese
        "nl" to "Ne\u00ADder\u00ADlands",   // Dutch
        "nb" to "Norsk bokm\u00e5l",        // Norwegian Bokmål
        "pl" to "Polski",                   // Polish
        "pt" to "Portugu\u00eas",           // Portuguese
        "ro" to "Rom\u00e2n\u0103",         // Romanian
        "sk" to "Slo\u00ADven\u00AD\u010di\u00ADna",  // Slovak
        "sl" to "Sloven\u0161\u010dina",    // Slovenian
        "fi" to "Suomi",                    // Finnish
        "sv" to "Svenska",                  // Swedish
        "el" to "\u0395\u03bb\u03bb\u03b7\u03bd\u03b9\u03ba\u03ac"  // Greek
    ).sortedBy { SoftHyphens.strip(it.second).lowercase() }

    /** The name of the language [tag] in itself, as the row shows it; null for a language the row does not offer. */
    fun name(tag: String): String? = BY_NAME.firstOrNull { it.first == tag }?.second
}
