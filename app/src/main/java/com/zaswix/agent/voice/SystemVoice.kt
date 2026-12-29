package com.zaswix.agent.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Android's built-in text-to-speech. Completion callbacks run on the main thread. */
class SystemVoice(context: Context) : VoiceEngine {
    private val main = Handler(Looper.getMainLooper())
    private val pending = ConcurrentHashMap<String, () -> Unit>()
    private var initDone = false
    private var ready = false
    private var generation = 0
    var playbackFailed = false
        private set
    private val queued = mutableListOf<Pair<String, () -> Unit>>()

    /** Exact Android TTS voice name to lock, or "" to use the engine's single default voice (AntiGem-style). */
    @Volatile var voiceName: String = ""
    @Volatile var pitch: Float = 1.0f
    @Volatile var speechRate: Float = 1.0f
    /** Optional fallback locale used only if voiceName is empty and the engine has no defaultVoice. */
    @Volatile var locale: Locale? = null
    private var appliedVoiceName: String? = null
    private var appliedLocale: Locale? = null
    private var appliedPitch: Float = -1f
    private var appliedRate: Float = -1f

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        main.post {
            initDone = true
            ready = status == TextToSpeech.SUCCESS
            queued.forEach { (t, cb) -> if (ready) speak(t, cb) else { playbackFailed = true; cb() } }
            queued.clear()
        }
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finish(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finish(utteranceId, failed = true)
            override fun onError(utteranceId: String?, errorCode: Int) = finish(utteranceId, failed = true)
        })
    }

    private fun finish(id: String?, failed: Boolean = false) {
        val cb = id?.let { pending.remove(it) } ?: return
        main.post { playbackFailed = failed; cb() }
    }

    private fun applyVoiceLocked() {
        val targetPitch = pitch.coerceIn(0.6f, 1.5f)
        if (targetPitch != appliedPitch) {
            appliedPitch = targetPitch
            tts.setPitch(targetPitch)
        }
        val targetRate = speechRate.coerceIn(0.6f, 2.0f)
        if (targetRate != appliedRate) {
            appliedRate = targetRate
            tts.setSpeechRate(targetRate)
        }
        val wantedName = voiceName.trim()
        val wantedLocale = locale
        if (wantedName == appliedVoiceName && wantedLocale == appliedLocale) return
        if (applySelection(tts, wantedName, wantedLocale)) {
            appliedVoiceName = wantedName
            appliedLocale = wantedLocale
        }
    }

    override fun speak(text: String, onDone: () -> Unit) {
        val ticket = generation
        main.post {
            if (generation != ticket) return@post
            playbackFailed = false
            if (!initDone) { queued += text to onDone; return@post }
            if (!ready) { playbackFailed = true; onDone(); return@post }
            runCatching { applyVoiceLocked() }
            val id = UUID.randomUUID().toString()
            pending[id] = onDone
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) == TextToSpeech.ERROR) finish(id, failed = true)
        }
    }

    /** Stops speaking. Callbacks for the interrupted speech are dropped. */
    fun stop() {
        generation++
        pending.clear()
        queued.clear()
        tts.stop()
    }

    override fun shutdown() {
        stop()
        tts.shutdown()
    }

    data class VoiceOption(
        val name: String,
        val label: String,
        val languageTag: String,
        val isOnline: Boolean = false,
    )

    companion object {
        /**
         * Matches AntiGem's voice locking behavior:
         * - Named voice -> lock that exact voice.
         * - Otherwise -> lock the engine's single defaultVoice (never switching hi-IN/en-US mid-chat).
         * - Only if defaultVoice is unavailable -> use [fallbackLocale].
         * Returns true only when a voice/language was successfully applied so failures are retried.
         */
        internal fun applySelection(engine: TextToSpeech, voiceName: String, fallbackLocale: Locale?): Boolean {
            val wanted = voiceName.trim()
            if (wanted.isNotEmpty()) {
                val match = engine.voices?.firstOrNull { it.name == wanted }
                if (match != null) {
                    val ok = engine.setVoice(match) == TextToSpeech.SUCCESS
                    if (ok) return true
                    android.util.Log.w("SystemVoice", "setVoice failed for $wanted")
                } else {
                    android.util.Log.w("SystemVoice", "requested voice not found: $wanted")
                }
            }
            val def = engine.defaultVoice
            if (def != null && engine.setVoice(def) == TextToSpeech.SUCCESS) return wanted.isEmpty()
            if (fallbackLocale != null && engine.isLanguageAvailable(fallbackLocale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = fallbackLocale
                return wanted.isEmpty()
            }
            return false
        }

        internal fun priorityFor(languageTag: String): Int = when {
            languageTag.startsWith("en-IN", ignoreCase = true) -> 0
            languageTag.startsWith("hi-IN", ignoreCase = true) -> 1
            languageTag.startsWith("en-GB", ignoreCase = true) -> 2
            languageTag.startsWith("en-US", ignoreCase = true) -> 3
            languageTag.startsWith("en", ignoreCase = true) -> 4
            languageTag.startsWith("hi", ignoreCase = true) -> 5
            else -> 6
        }

        /** Queries installed Android TTS voices once and shuts down the temporary engine immediately. */
        fun listVoices(context: Context, onLoaded: (List<VoiceOption>) -> Unit) {
            val main = Handler(Looper.getMainLooper())
            var engine: TextToSpeech? = null
            engine = TextToSpeech(context.applicationContext) { status ->
                val options = if (status == TextToSpeech.SUCCESS) {
                    runCatching {
                        engine?.voices.orEmpty()
                            .filter { !it.isNetworkConnectionRequired || it.locale.language in setOf("en", "hi") }
                            .map { v ->
                                val tag = v.locale.toLanguageTag()
                                val offlineTag = if (v.isNetworkConnectionRequired) " · online" else " · offline"
                                VoiceOption(v.name, "${v.locale.displayName} · ${v.name}$offlineTag", tag, v.isNetworkConnectionRequired)
                            }
                            .sortedWith(compareBy({ priorityFor(it.languageTag) }, { if (it.isOnline) 1 else 0 }, { it.label }))
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                runCatching { engine?.shutdown() }
                main.post { onLoaded(options) }
            }
        }
    }
}
