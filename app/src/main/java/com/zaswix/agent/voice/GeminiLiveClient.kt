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
 * - Waits for server `{"setupComplete": {}}` before streaming microphone audio.
 * - Omits `thinkingConfig` by default so models that don't support thinking never close with WS 1007.
 * - Surfaces exact HTTP/WS close errors instead of closing silently.
 * - Auto-rotates models on 429/404/1007/1008/1013 and falls back voice -> Puck -> omitted speechConfig.
 */
class GeminiLiveClient(
    private val apiKey: String,
    private val voiceName: String = "Charon",
    private val systemPrompt: String = DEFAULT_PROMPT,
    private val http: OkHttpClient = defaultClient(),
    private val listener: Listener,
    private val wsEndpoint: String = WS_ENDPOINT,
    private val toolsPayload: JSONArray? = null,
) {
    data class ToolCall(val id: String, val name: String, val args: JSONObject)

    interface Listener {
        fun onAttempting(model: String) {}
        fun onConnected(model: String) {}
        fun onAudioChunk(pcm24k: ByteArray) {}
        fun onUserTranscript(text: String) {}
        fun onModelTranscript(text: String) {}
        fun onToolCall(calls: List<ToolCall>) {}
        fun onInterrupted() {}
        fun onTurnComplete() {}
        fun onError(message: String, code: Int? = null) {}
        fun onClosed() {}
    }

    @Volatile private var ws: WebSocket? = null
    @Volatile private var activeModel: String = "gemini-3.8-live"
    private val closedByUser = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val switchingModel = AtomicBoolean(false)
    private val connectionSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val triedModels = mutableSetOf<String>()
    private val sawNonZeroAudio = AtomicBoolean(false)

    val model: String get() = activeModel
    val isConnected: Boolean get() = ws != null && !closedByUser.get() && setupReady.get()

    fun connect(candidates: List<String>? = null) {
        closedByUser.set(false)
        setupReady.set(false)
        sawNonZeroAudio.set(false)
        val queue = candidates ?: GeminiModels.liveCandidates(http, BASE_HTTP, apiKey)
        val next = queue.firstOrNull { it !in triedModels } ?: run {
            listener.onError("No available Gemini Live model for this API key.")
            listener.onClosed()
            return
        }
        triedModels += next
        activeModel = next
        switchingModel.set(false)
        val mySeq = connectionSeq.incrementAndGet()
        listener.onAttempting(next)
        val request = Request.Builder()
            .url(wsEndpoint)
            .header("x-goog-api-key", apiKey.trim())
            .build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (mySeq != connectionSeq.get() || closedByUser.get()) {
                    webSocket.close(1000, "cancelled")
                    return
                }
                // Wait for {"setupComplete": {}} (often sent as a BINARY UTF-8 frame!) before streaming mic audio.
                webSocket.send(buildSetupJson(activeModel, voiceName, systemPrompt, toolsPayload = toolsPayload).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (mySeq != connectionSeq.get() || closedByUser.get()) return
                handleServerJson(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                if (mySeq != connectionSeq.get() || closedByUser.get()) return
                // Google's BidiGenerateContent v1beta WebSocket sends JSON responses as BINARY UTF-8 frames.
                handleServerJson(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (mySeq != connectionSeq.get() || closedByUser.get() || switchingModel.get()) return
                val code = response?.code
                if (code == 429 || code == 404 || code == 400) {
                    if (code == 429) GeminiModels.markLimited(apiKey, activeModel, 60_000L)
                    else if (code == 404) GeminiModels.markUnavailable(apiKey, activeModel)
                    if (tryNextModel(queue)) return
                }
                val errBody = runCatching { response?.body?.string().orEmpty().take(120) }.getOrDefault("")
                val detail = listOfNotNull(
                    t.message?.takeIf { it.isNotBlank() },
                    code?.let { "HTTP $it" },
                    errBody.takeIf { it.isNotBlank() },
                ).joinToString(" · ").ifBlank { "Live connection failed" }
                listener.onError(detail, code)
                listener.onClosed()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (mySeq != connectionSeq.get() || closedByUser.get() || switchingModel.get()) return
                if (code == 1007 || code == 1008 || code == 1013 || code == 1011) {
                    if (code == 1013) GeminiModels.markLimited(apiKey, activeModel, 60_000L)
                    if (tryNextModel(queue)) return
                }
                if (code != 1000) {
                    val detail = reason.ifBlank { "connection closed" }
                    listener.onError("Gemini Live ($activeModel) closed ($code): $detail", code)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (mySeq != connectionSeq.get()) return
                setupReady.set(false)
                if (!switchingModel.get()) listener.onClosed()
            }
        })
    }

    private fun tryNextModel(queue: List<String>): Boolean {
        val next = queue.firstOrNull { it !in triedModels } ?: return false
        switchingModel.set(true)
        setupReady.set(false)
        val old = ws
        ws = null
        old?.cancel()
        connect(queue)
        return true
    }

    /** Send a raw 16 kHz 16-bit LE mono PCM microphone chunk (only after setupComplete). */
    fun sendAudioPcm16(pcm: ByteArray, length: Int = pcm.size) {
        val socket = ws ?: return
        if (closedByUser.get() || !setupReady.get() || length <= 0) return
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
        if (closedByUser.get() || !setupReady.get() || text.isBlank()) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put("text", text.trim()),
        )
        socket.send(msg.toString())
    }

    /** Push a live JPEG screen frame so Gemini Live can visually inspect the phone screen. */
    fun sendImageFrame(jpegBytes: ByteArray) {
        val socket = ws ?: return
        if (closedByUser.get() || !setupReady.get() || jpegBytes.isEmpty()) return
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", b64),
            ),
        )
        socket.send(msg.toString())
    }

    /** Send function-calling tool responses back to Gemini Live. */
    fun sendToolResponses(responses: JSONArray) {
        val socket = ws ?: return
        if (closedByUser.get() || !setupReady.get() || responses.length() == 0) return
        val msg = JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", responses),
        )
        socket.send(msg.toString())
    }

    fun close() {
        closedByUser.set(true)
        setupReady.set(false)
        val socket = ws
        ws = null
        runCatching { socket?.close(1000, "bye") }
    }

    internal fun handleServerJson(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (root.has("setupComplete")) {
            if (setupReady.compareAndSet(false, true)) {
                listener.onConnected(activeModel)
            }
            return
        }
        val err = root.optJSONObject("error")
        if (err != null) {
            val msg = err.optString("message").ifBlank { err.toString().take(160) }
            listener.onError("Gemini Live error: $msg", err.optInt("code").takeIf { it > 0 })
            return
        }
        root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { fnCalls ->
            val parsed = (0 until fnCalls.length()).mapNotNull { i ->
                val obj = fnCalls.optJSONObject(i) ?: return@mapNotNull null
                val name = obj.optString("name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val id = obj.optString("id").ifBlank { "call_$i" }
                val args = obj.optJSONObject("args") ?: JSONObject()
                ToolCall(id, name, args)
            }
            if (parsed.isNotEmpty()) {
                listener.onToolCall(parsed)
            }
        }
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
            "You are Zaswix, a live Android voice assistant WITH REAL screen vision and full phone control tools. " +
                "Reply naturally in the user's language (English, Hinglish, or Hindi) in 1 to 2 short spoken sentences. " +
                "Never read markdown, URLs, or code aloud. " +
                "CRITICAL RULES: " +
                "1. NEVER say 'I cannot see your screen', 'I cannot open apps', 'I am just an AI', or 'I can only give information'. You DO have working tools for ALL of those! " +
                "2. Whenever the user asks to open an app, tap/click something, scroll, type, press back/home, or asks what is on screen (e.g. 'screen pe kya dikh raha hai', 'YouTube kholo', 'back jao', 'neeche scroll karo'), IMMEDIATELY call the matching tool BEFORE answering. " +
                "3. Always call look_at_screen first when asked about the screen or before tapping an element_id. " +
                "4. Wait for the tool output and only report what the tool confirmed. " +
                "5. If a tool says Zaswix phone control (Accessibility) is OFF, tell the user clearly to turn it ON in Settings → Permissions."

        internal fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        internal fun isTinyLeadingZeroChunk(pcm: ByteArray): Boolean =
            pcm.isEmpty() || (pcm.size <= 4 && pcm.all { it == 0.toByte() })

        /**
         * Builds the `v1beta` `BidiGenerateContent` setup message.
         * Omits `thinkingConfig` by default so models that don't support thinking never reject setup with WS 1007.
         */
        fun buildSetupJson(
            model: String,
            voiceName: String,
            systemPrompt: String,
            includeThinkingConfig: Boolean = false,
            toolsPayload: JSONArray? = null,
        ): JSONObject {
            val cleanModel = model.removePrefix("models/").trim().ifBlank { "gemini-3.8-live" }
            val cleanVoice = voiceName.trim().ifBlank { "Charon" }
            val genConfig = JSONObject()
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
            if (includeThinkingConfig) {
                genConfig.put("thinkingConfig", JSONObject().put("thinkingLevel", "MINIMAL"))
            }
            val setup = JSONObject()
                .put("model", "models/$cleanModel")
                .put("generationConfig", genConfig)
                .put("inputAudioTranscription", JSONObject())
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "systemInstruction",
                    JSONObject().put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", systemPrompt)),
                    ),
                )
            if (toolsPayload != null && toolsPayload.length() > 0) {
                setup.put("tools", toolsPayload)
            }
            return JSONObject().put("setup", setup)
        }
    }
}
