package com.zaswix.agent.persona

import java.util.Locale

/**
 * The language Jarvis listens for and answers in.
 * In Hindi mode ("hi"), Jarvis replies naturally in Hindi (Devanagari), Hinglish (Latin), or English to match
 * the user, and Android's built-in TTS reads Hindi/Hinglish via `hi-IN`.
 */
object ReplyLanguage {
    private val DEVANAGARI = Regex("[\\u0900-\\u097F]")

    /** One line for the model, given with every request. [speechLanguage] is "en" or "hi" (see Settings). */
    fun instruction(speechLanguage: String): String =
        if (speechLanguage == "hi") {
            "The user speaks Hindi, Hinglish, or English. Reply naturally in the same language the user used. " +
                "For Hindi or Hinglish, prefer Roman Hinglish (Latin letters) so the voice stays consistent, " +
                "unless the user explicitly asks for Devanagari."
        } else {
            "Always answer in English, unless the user speaks or writes in Hindi or Hinglish or asks for Hindi/Hinglish, " +
                "in which case reply naturally in Roman Hinglish."
        }

    fun hasDevanagari(text: String): Boolean = DEVANAGARI.containsMatchIn(text)

    /** Best Android TTS voice tag for [text] and [speechLanguage]. */
    fun speakerTag(text: String, speechLanguage: String, phone: Locale = Locale.getDefault()): String =
        if (speechLanguage == "hi" || hasDevanagari(text)) "hi-IN" else englishTag(phone)

    /**
     * The language Google's recognizer listens for. English is asked for by name: left unset, the recognizer uses the
     * phone's language, so a phone set to Hindi heard English commands as Hindi.
     */
    fun recognizerTag(speechLanguage: String, phone: Locale = Locale.getDefault()): String = when {
        speechLanguage == "hi" -> "hi-IN"
        else -> englishTag(phone)
    }

    /** English for the phone's region where that is a common variant (India, UK...), otherwise US English. */
    fun englishTag(phone: Locale = Locale.getDefault()): String = when {
        phone.language == "en" && phone.country.isNotEmpty() -> "en-${phone.country}"
        phone.country == "IN" -> "en-IN"
        else -> "en-US"
    }
}
