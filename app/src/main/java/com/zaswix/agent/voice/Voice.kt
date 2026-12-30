package com.zaswix.agent.voice

import android.content.Context
import com.zaswix.agent.CLOUD_VOICES
import com.zaswix.agent.CloudVoiceConfig
import com.zaswix.agent.Settings
import com.zaswix.agent.ai.AiMode
import com.zaswix.agent.ai.Endpoints
import com.zaswix.agent.persona.ReplyLanguage

interface VoiceEngine {
    /** Speak [text], replacing anything currently being said. [onDone] runs on the main thread. */
    fun speak(text: String, onDone: () -> Unit)
    fun shutdown()
}

/**
 * The voice Jarvis talks with: a cloud voice or Kokoro when one is selected and available,
 * otherwise Android's built-in voice. If a cloud voice fails (no internet, bad key), that sentence
 * is spoken locally instead, so Jarvis never goes silent. Settings are read on every call.
 */
class Speaker(context: Context, private val offlineOnly: Boolean = false) {
    private val app = context.applicationContext
    private val settings = Settings(app)
    private val system by lazy { SystemVoice(app) }
    private val cloud by lazy { CloudVoice() }
    private var usedSystem = false
    private var speakingWithSystem = false
    private var speakingWithKokoro = false
    val playbackFailed get() = (speakingWithSystem && system.playbackFailed) || (speakingWithKokoro && Kokoro.lastError != null)
    val canSpeakOffline get() = kokoroReady
    private var usedCloud = false
    private var configurationError: String? = null
    /** Whether the current speech can report its loudness (everything except Android's voice). */
    @Volatile private var measurable = false

    val usingKokoro get() = settings.voiceEngine == "kokoro" && kokoroReady

    private val kokoroReady get() = Kokoro.isInstalled(app) && !Kokoro.failed

    /** The cloud voice's settings, or null if no cloud voice applies. Auto-uses Gemini when a Gemini key exists and always-on is enabled. */
    private fun cloudConfig(): CloudVoiceConfig? {
        val explicit = CLOUD_VOICES.firstOrNull { it.id == settings.voiceEngine }?.let { preset ->
            settings.cloudVoice(preset.id).takeIf { !preset.needsKey || it.apiKey.isNotBlank() }
        }
        if (explicit != null) return explicit
        if (settings.geminiVoiceAlwaysOn && (settings.voiceEngine == "system" || settings.voiceEngine == "kokoro")) {
            val key = settings.geminiApiKey()
            if (key.isNotBlank()) {
                val g = settings.cloudVoice("gemini")
                return g.copy(apiKey = key, voice = g.voice.ifBlank { settings.geminiLiveVoice })
            }
        }
        return null
    }

    /** The last problem with the chosen voice, for Settings. */
    val lastError: String?
        get() = configurationError ?: if (cloudConfig() != null || settings.voiceEngine in CLOUD_VOICES.map { it.id }) cloud.lastError else Kokoro.lastError

    fun speak(text: String, onDone: () -> Unit = {}) {
        val config = cloudConfig()
        configurationError = null
        speakingWithSystem = false
        speakingWithKokoro = false
        if (offlineOnly) {
            if (kokoroReady) {
                speakingWithKokoro = true
                Kokoro.speak(app, text, settings.kokoroSpeaker, settings.voiceSpeed, onDone)
            }
            else android.os.Handler(android.os.Looper.getMainLooper()).post(onDone)
        } else if (settings.aiMode == AiMode.OFFLINE) {
            // No cloud voice offline, but never silence either: Kokoro, or Android's own voice when Kokoro can't speak.
            speakLocally(text, onDone)
        } else if (config != null && Endpoints.secure(config.baseUrl)) {
            usedCloud = true
            measurable = true
            val strictGemini = config.id == "gemini" && settings.geminiVoiceAlwaysOn
            cloud.speak(config, text, settings.voiceSpeed, onDone) { err ->
                if (strictGemini) {
                    // DeepX-style strict API voice lock: never silently drop to robotic SystemVoice.
                    configurationError = err
                    android.util.Log.w("Speaker", "Gemini TTS failed (strict lock): $err")
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        android.widget.Toast.makeText(app, err.take(120), android.widget.Toast.LENGTH_SHORT).show()
                        onDone()
                    }
                } else {
                    speakLocally(text, onDone)
                }
            }
        } else {
            if (config != null) configurationError = "Update the voice server address to use HTTPS."
            speakLocally(text, onDone)
        }
    }

    private fun speakLocally(text: String, onDone: () -> Unit) {
        if (offlineOnly) { speak(text, onDone); return }
        // Kokoro v0_19 is English-only; use it for English and Roman Hinglish even in Hindi mode, falling back only for Devanagari.
        val useKokoro = kokoroReady && settings.voiceEngine != "system" && !ReplyLanguage.hasDevanagari(text)
        if (useKokoro) {
            measurable = true
            speakingWithKokoro = true
            // If Kokoro fails on this sentence (it could not load, or ran out of memory), Android's voice says it instead.
            Kokoro.speak(app, text, settings.kokoroSpeaker, settings.voiceSpeed, onDone) { speakWithSystem(text, onDone) }
        } else {
            speakWithSystem(text, onDone)
        }
    }

    private fun speakWithSystem(text: String, onDone: () -> Unit) {
        usedSystem = true
        speakingWithKokoro = false
        speakingWithSystem = true
        measurable = false
        // AntiGem-style: stay on one locked voice (or phone's defaultVoice) so it never jumps to a robotic hi-IN voice mid-chat.
        system.voiceName = settings.systemVoiceName
        system.pitch = settings.voicePitch
        system.speechRate = settings.voiceSpeed
        system.locale = null
        system.speak(text, onDone)
    }

    /**
     * Says that [text] will be spoken straight after the current speech, so the voice can make it
     * meanwhile. Only Kokoro uses this; the other voices start quickly enough without it.
     */
    fun prepare(text: String) {
        if (cloudConfig() == null && kokoroReady && settings.voiceEngine != "system" && !ReplyLanguage.hasDevanagari(text)) {
            Kokoro.prepare(app, text, settings.kokoroSpeaker, settings.voiceSpeed)
        }
    }

    /** Load the voice now so the next reply starts without delay. */
    fun warmUp() { if (usingKokoro) Kokoro.warmUp(app) }

    fun stop() {
        Kokoro.stop() // stops the shared speaker output, whichever voice is using it
        if (usedCloud) cloud.stop()
        if (usedSystem) system.stop()
    }

    /** Loudness of the speech playing now (0..1), or null if this voice can't tell. */
    fun level(): Float? = if (measurable) AudioOut.level() else null

    fun shutdown() {
        stop()
        if (usedSystem) system.shutdown()
    }
}
