package com.zaswix.agent.agent

import com.zaswix.agent.ai.Endpoints
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Lightweight HTTP/NDJSON client for the loopback Termux `agy-bridge.py` server
 * (`http://127.0.0.1:1235`). Uses official `agy` CLI streaming JSON with no CSRF hacks.
 */
class AntigravityClient(
    baseUrl: String,
    private val http: OkHttpClient = defaultHttp,
) {
    private val origin: String = Endpoints.origin(baseUrl)?.trimEnd('/')
        ?: throw IllegalArgumentException("Invalid Antigravity bridge URL: $baseUrl")

    data class AuthState(
        val hasValidAuth: Boolean,
        val uiMessage: String = "",
    )

    data class ChatResult(
        val conversationId: String,
        val text: String,
        val status: String,
    )

    fun isHubUp(): Boolean {
        val req = Request.Builder().url("$origin/health").get().build()
        return runCatching {
            healthHttp.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val body = resp.body?.string().orEmpty()
                JSONObject(body).optString("engine") == "agy-bridge"
            }
        }.getOrDefault(false)
    }

    fun authStatus(): AuthState {
        val req = Request.Builder().url("$origin/auth/status").get().build()
        return http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (resp.code == 404) {
                throw IOException("Old Antigravity server detected. Tap Setup & Start to update the Termux bridge.")
            }
            if (!resp.isSuccessful) {
                throw IOException("Antigravity auth check failed (HTTP ${resp.code}): ${body.take(200)}")
            }
            val json = JSONObject(body)
            AuthState(
                hasValidAuth = json.optBoolean("hasValidAuth", false),
                uiMessage = json.optString("uiMessage"),
            )
        }
    }

    fun logout() {
        val req = Request.Builder()
            .url("$origin/auth/logout")
            .post("{}".toRequestBody(JSON_TYPE))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val body = resp.body?.string().orEmpty()
                throw IOException("Antigravity logout failed (HTTP ${resp.code}): ${body.take(200)}")
            }
        }
    }

    fun cancel(requestId: String) {
        runCatching {
            val payload = JSONObject().put("requestId", requestId)
            val req = Request.Builder()
                .url("$origin/cancel")
                .post(payload.toString().toRequestBody(JSON_TYPE))
                .build()
            healthHttp.newCall(req).execute().close()
        }
    }

    /**
     * Streams a turn via `POST /chat` (NDJSON from `agy -p --output-format stream-json`).
     * Invokes [onDelta] for each `step_update.text_delta` chunk as it arrives.
     */
    fun chat(
        requestId: String,
        prompt: String,
        conversationId: String?,
        model: String,
        isCancelled: () -> Boolean,
        onDelta: (String) -> Unit,
    ): ChatResult {
        val payload = JSONObject()
            .put("requestId", requestId)
            .put("prompt", prompt)
            .put("model", model)
            .apply { if (!conversationId.isNullOrBlank()) put("conversationId", conversationId) }

        val req = Request.Builder()
            .url("$origin/chat")
            .post(payload.toString().toRequestBody(JSON_TYPE))
            .build()

        chatHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val body = resp.body?.string().orEmpty()
                throw IOException("Antigravity chat failed (HTTP ${resp.code}): ${body.take(240)}")
            }
            val source = resp.body?.charStream()?.buffered()
                ?: throw IOException("Antigravity returned an empty response.")
            var convId = conversationId.orEmpty()
            val accumulated = StringBuilder()
            var finalText: String? = null
            var finalStatus = "SUCCESS"

            source.forEachLine { raw ->
                if (isCancelled()) return@forEachLine
                val line = raw.trim()
                if (!line.startsWith("{")) return@forEachLine
                val ev = runCatching { JSONObject(line) }.getOrNull() ?: return@forEachLine
                when (ev.optString("event")) {
                    "init" -> ev.optString("conversation_id").takeIf { it.isNotBlank() }?.let { convId = it }
                    "step_update" -> {
                        val su = ev.optJSONObject("step_update") ?: return@forEachLine
                        su.optString("conversation_id").takeIf { it.isNotBlank() }?.let { convId = it }
                        if (su.optString("step_type") == "agent_response") {
                            val delta = su.optString("text_delta")
                            if (delta.isNotEmpty()) {
                                accumulated.append(delta)
                                onDelta(delta)
                            }
                        }
                    }
                    "result" -> {
                        val r = ev.optJSONObject("result") ?: return@forEachLine
                        r.optString("conversation_id").takeIf { it.isNotBlank() }?.let { convId = it }
                        finalStatus = r.optString("status", "SUCCESS")
                        val response = r.optString("response")
                        if (response.isNotEmpty()) finalText = response
                    }
                    "error" -> throw IOException(ev.optString("error").ifBlank { "Antigravity bridge error." })
                }
            }

            if (isCancelled()) return ChatResult(convId, "", "CANCELLED")
            val text = (finalText ?: accumulated.toString()).trim()
            if (finalStatus.equals("ERROR", ignoreCase = true) || finalStatus.equals("FAILED", ignoreCase = true)) {
                throw IOException(text.ifBlank { "Antigravity returned status $finalStatus." })
            }
            return ChatResult(convId, text, finalStatus)
        }
    }

    companion object {
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        private val healthHttp: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .build()

        internal val defaultHttp: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        private val chatHttp: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }
}
