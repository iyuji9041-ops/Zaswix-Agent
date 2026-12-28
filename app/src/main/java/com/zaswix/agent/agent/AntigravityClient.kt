package com.zaswix.agent.agent

import com.zaswix.agent.ai.Endpoints
import com.zaswix.agent.ai.ServerHealth
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Lightweight Connect-RPC JSON client for Google Antigravity's local `agy --hub` server
 * (`http://localhost:1235`). Uses no protobuf/Wire dependencies and no binary patching.
 */
class AntigravityClient(
    baseUrl: String,
    private val http: OkHttpClient = defaultHttp,
) {
    private val origin: String = Endpoints.origin(baseUrl)?.trimEnd('/')
        ?: throw IllegalArgumentException("Invalid Antigravity hub URL: $baseUrl")

    @Volatile private var csrfToken: String? = null

    data class AuthState(
        val hasValidAuth: Boolean,
        val uiMessage: String = "",
        val verificationUrl: String? = null,
        val displayName: String = "",
    )

    fun isHubUp(): Boolean = ServerHealth.checkHub(origin) == ServerHealth.State.OK

    fun fetchCsrfToken(forceRefresh: Boolean = false): String? {
        if (!forceRefresh) csrfToken?.takeIf { it.isNotBlank() }?.let { return it }
        val req = Request.Builder()
            .url("$origin/")
            .header("User-Agent", "Zaswix-Agent")
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty().take(128 * 1024)
                extractCsrf(resp.header(CSRF_HEADER), body)?.also { csrfToken = it }
            }
        }.getOrNull()
    }

    private fun callRpc(method: String, payload: JSONObject = JSONObject(), timeoutClient: OkHttpClient = http): JSONObject {
        val token = fetchCsrfToken(forceRefresh = false)
        val first = executeRpc(method, payload, token, timeoutClient)
        if (first.code == 401 || first.code == 403) {
            val refreshed = fetchCsrfToken(forceRefresh = true)
            if (!refreshed.isNullOrBlank() && refreshed != token) {
                return parseRpcResponse(method, executeRpc(method, payload, refreshed, timeoutClient))
            }
        }
        return parseRpcResponse(method, first)
    }

    private data class RawResponse(val code: Int, val body: String)

    private fun executeRpc(method: String, payload: JSONObject, token: String?, client: OkHttpClient): RawResponse {
        val req = Request.Builder()
            .url("$origin/exa.language_server_pb.LanguageServerService/$method")
            .apply { if (!token.isNullOrBlank()) header(CSRF_HEADER, token) }
            .post(payload.toString().toRequestBody(JSON_TYPE))
            .build()
        return client.newCall(req).execute().use { resp ->
            RawResponse(resp.code, resp.body?.string().orEmpty())
        }
    }

    private fun parseRpcResponse(method: String, resp: RawResponse): JSONObject {
        if (resp.code !in 200..299) {
            throw IOException("Antigravity $method failed (HTTP ${resp.code}): ${resp.body.take(240)}")
        }
        return if (resp.body.isBlank()) JSONObject() else JSONObject(resp.body)
    }

    fun authStatus(): AuthState {
        val json = callRpc("GetAuthStatus")
        return parseAuthResult(json.optJSONObject("authResult"))
    }

    /** Starts browser OAuth login. `agy --hub` waits until login completes or returns a verification URL. */
    fun login(): AuthState {
        val loginClient = http.newBuilder().readTimeout(120, TimeUnit.SECONDS).callTimeout(125, TimeUnit.SECONDS).build()
        val json = callRpc("Login", JSONObject().put("isGcpTos", false), loginClient)
        return parseAuthResult(json.optJSONObject("authResult"))
    }

    fun logout() {
        callRpc("AuthLogout")
        csrfToken = null
    }

    fun userDisplayName(): String {
        val user = callRpc("GetUserStatus").optJSONObject("userStatus") ?: return ""
        return user.optString("name").ifBlank { user.optString("email") }
    }

    fun startCascade(): String {
        val json = callRpc("StartCascade", JSONObject())
        return json.optString("cascadeId").ifBlank {
            throw IOException("Antigravity StartCascade returned no cascadeId.")
        }
    }

    fun sendMessage(cascadeId: String, text: String) {
        val payload = JSONObject()
            .put("cascadeId", cascadeId)
            .put("items", JSONArray().put(JSONObject().put("text", text)))
        callRpc("SendUserCascadeMessage", payload)
    }

    fun trajectorySteps(cascadeId: String, offset: Int): JSONArray {
        val payload = JSONObject()
            .put("cascadeId", cascadeId)
            .put("stepOffset", offset)
        return callRpc("GetCascadeTrajectorySteps", payload).optJSONArray("steps") ?: JSONArray()
    }

    fun cancelCascade(cascadeId: String) {
        runCatching {
            callRpc("CancelCascadeInvocation", JSONObject().put("cascadeId", cascadeId))
        }
    }

    private fun parseAuthResult(auth: JSONObject?): AuthState {
        if (auth == null) return AuthState(hasValidAuth = false)
        return AuthState(
            hasValidAuth = auth.optBoolean("hasValidAuth", false),
            uiMessage = auth.optString("uiMessage"),
            verificationUrl = extractLoginUrl(auth),
        )
    }

    companion object {
        private const val CSRF_HEADER = "x-codeium-csrf-token"
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()
        private val CSRF_JSON = Regex(""""csrf(?:_t|T)oken"\s*:\s*"([^"]+)"""")
        private val CSRF_HTML = Regex("""csrf-token["']\s+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val OAUTH_URL = Regex("""https://accounts\.google\.com/[^\s"'<>]+""")

        internal val defaultHttp: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        fun extractCsrf(headerValue: String?, body: String): String? {
            headerValue?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            CSRF_JSON.find(body)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            CSRF_HTML.find(body)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            return null
        }

        fun extractLoginUrl(authResult: JSONObject?): String? {
            if (authResult == null) return null
            val candidates = listOf(
                authResult.optJSONObject("verificationRequired")?.optString("verificationUrl"),
                authResult.optJSONObject("ineligible")?.optString("verificationUrl"),
            )
            return candidates.firstNotNullOfOrNull { raw ->
                raw?.trim()?.takeIf { it.startsWith("https://") }
            }
        }

        fun extractOAuthUrl(text: String): String? =
            OAUTH_URL.find(text)?.value?.trimEnd('.', ',', ')', ';')
    }
}
