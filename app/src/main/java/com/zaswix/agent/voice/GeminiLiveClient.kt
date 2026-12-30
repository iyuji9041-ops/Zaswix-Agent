package com.zaswix.agent.voice

import android.util.Base64
import com.zaswix.agent.ai.GeminiModels
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pure-protocol client for Gemini Live `BidiGenerateContent` WebSocket (`v1beta`).
 * Default model: `gemini-live-1` (70+ languages incl. Hindi/Hinglish, prebuilt human voices, default `Fola`).
 * Uses UPPERCASE `thinkingLevel` ("MINIMAL") per `BidiGenerateContent` requirements.
 */
class GeminiLiveClient(
    private val apiKey: String,
    private val voiceName: String = "Fola",
    private val systemPrompt: String = DEFAULT_PROMPT,
    private val http: OkHttpClient = defaultClient(),
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected(model: String) {}
        fun onAudioChunk(pcm24k: ByteArray) {}
        fun onUserTranscript(text: String) {}
        fun onModelTranscript(text: String) {}
        fun onInterrupted() {}
        fun onTurnComplete() {}
        fun onError(message: String, code: Int? = null) {}
        fun onClosed() {}
    }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var activeModel: String = "gemini-live-1"
    private val closedByUser = AtomicBoolean(false)
    private val switchingModel = AtomicBoolean(false)
    private val triedModels = mutableSetOf<String>()
    private val sawNonZeroAudio = AtomicBoolean(false)

    val model: String get() = activeModel
    val isConnected: Boolean get() = ws != null && !closedByUser.get()

    fun connect(candidates: List<String>? = null) {
        closedByUser.set(false)
        sawNonZeroAudio.set(false)
        val queue = candidates ?: GeminiModels.liveCandidates(http, BASE_HTTP, apiKey)
        val next = queue.firstOrNull { it !in triedModels } ?: run {
            listener.onError("All Gemini Live models are currently rate-limited or unavailable.")
            return
        }
        triedModels += next
        activeModel = next
        switchingModel.set(false)
        val url = "$WS_ENDPOINT?key=${apiKey.trim()}"
        val request = Request.Builder().url(url).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closedByUser.get()) {
                    webSocket.close(1000, "cancelled")
                    return
                }
                webSocket.send(buildSetupJson(activeModel, voiceName, systemPrompt).toString())
                listener.onConnected(activeModel)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closedByUser.get()) return
                handleServerJson(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (closedByUser.get()) return
                val code = response?.code
                if (code == 429 || code == 404) {
                    if (code == 429) GeminiModels.markLimited(apiKey, activeModel, 60_000L)
                    else GeminiModels.markUnavailable(apiKey, activeModel)
                    if (tryNextModel(queue)) return
                }
                listener.onError(t.message ?: "Live connection failed${code?.let { " (HTTP $it)" } ?: ""}", code)
                listener.onClosed()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!closedByUser.get() && (code == 1007 || code == 1008 || code == 1013) && !switchingModel.get()) {
                    if (code == 1013) GeminiModels.markLimited(apiKey, activeModel, 60_000L)
                    if (tryNextModel(queue)) return
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!switchingModel.get()) listener.onClosed()
            }
        })
    }

    private fun tryNextModel(queue: List<String>): Boolean {
        val next = queue.firstOrNull { it !in triedModels } ?: return false
        switchingModel.set(true)
        ws?.cancel()
        connect(queue)
        return true
    }

    /** Send a raw 16 kHz 16-bit LE mono PCM microphone chunk. */
    fun sendAudioPcm16(pcm: ByteArray, length: Int = pcm.size) {
        val socket = ws ?: return
        if (closedByUser.get() || length <= 0) return
        val slice = if (length == pcm.size) pcm else pcm.copyOf(length)
        val b64 = Base64.encodeToString(slice, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("data", b64)
                    .put("mimeType", "audio/pcm;rate=16000"),
            ),
        )
        socket.send(msg.toString())
    }

    /** Send a text turn immediately inside the live voice session. */
    fun sendText(text: String) {
        val socket = ws ?: return
        if (closedByUser.get() || text.isBlank()) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("text", text.trim()),
        )
        socket.send(msg.toString())
    }

    fun close() {
        closedByUser.set(true)
        val socket = ws
        ws = null
        runCatching { socket?.close(1000, "bye") }
    }

    internal fun handleServerJson(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val sc = root.optJSONObject("serverContent") ?: return
        if (sc.optBoolean("interrupted", false)) {
            sawNonZeroAudio.set(false)
            listener.onInterrupted()
        }
        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            listener.onUserTranscript(it)
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            listener.onModelTranscript(it)
        }
        val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val inline = parts.optJSONObject(i)?.optJSONObject("inlineData") ?: continue
                val data = inline.optString("data")
                if (data.isBlank()) continue
                val pcm = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
                // Skip tiny leading all-zero chunks (<= 4 bytes) per Gemini Live API best practices.
                if (!sawNonZeroAudio.get() && isTinyLeadingZeroChunk(pcm)) continue
                sawNonZeroAudio.set(true)
                listener.onAudioChunk(pcm)
            }
        }
        if (sc.optBoolean("turnComplete", false)) {
            sawNonZeroAudio.set(false)
            listener.onTurnComplete()
        }
    }

    companion object {
        private const val BASE_HTTP = "https://generativelanguage.googleapis.com/v1beta"
        private const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"

        const val DEFAULT_PROMPT =
            "You are Zaswix, a fast, warm, natural Android voice assistant. " +
                "Reply naturally in the user's language (English, Hinglish, or Hindi) in 1 to 3 short spoken sentences. " +
                "Never read markdown, URLs, or code aloud."

        internal fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        internal fun isTinyLeadingZeroChunk(pcm: ByteArray): Boolean =
            pcm.isEmpty() || (pcm.size <= 4 && pcm.all { it == 0.toByte() })

        /** Builds the exact `v1beta` `BidiGenerateContent` setup message with UPPERCASE `thinkingLevel`. */
        fun buildSetupJson(model: String, voiceName: String, systemPrompt: String): JSONObject {
            val cleanModel = model.removePrefix("models/").trim().ifBlank { "gemini-live-1" }
            val cleanVoice = voiceName.trim().ifBlank { "Fola" }
            val setup = JSONObject()
                .put("model", "models/$cleanModel")
                .put(
                    "generationConfig",
                    JSONObject()
                        .put("responseModalities", JSONArray().put("AUDIO"))
                        .put(
                            "speechConfig",
                            JSONObject().put(
                                "voiceConfig",
                                JSONObject().put(
                                    "prebuiltVoiceConfig",
                                    JSONObject().put("voiceName", cleanVoice),
                                ),
                            ),
                        )
                        .put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL")),
                )
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt)),
                    ),
                )
            return JSONObject().put("setup", setup)
        }
    }
}
