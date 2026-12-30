package com.zaswix.agent.ai

import android.os.SystemClock
import com.zaswix.agent.ApiKind
import com.zaswix.agent.ProviderConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Picks a working chat model automatically from any provider's `/models` endpoint (OpenAI, Groq, OpenRouter,
 * Anthropic, LM Studio, Ollama, Custom), and remembers retired/404/zero-quota or rate-limited models so switching
 * never gets stuck repeating a broken model.
 */
object ProviderModels {
    const val AUTO = "auto"

    fun isAuto(model: String) = model.isBlank() || model.equals(AUTO, ignoreCase = true)

    /** Returns a short non-reversible SHA-256 hex ID so raw API keys are never stored in cache keys. */
    fun keyId(apiKey: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(apiKey.toByteArray(Charsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private const val CACHE_MS = 6 * 60 * 60_000L
    private const val UNAVAILABLE_MS = 24 * 60 * 60_000L

    private val cache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val lists = ConcurrentHashMap<String, Pair<List<String>, Long>>()
    private val limited = ConcurrentHashMap<String, Long>()
    private val unavailable = ConcurrentHashMap<String, Long>()

    private fun fastClient(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .followRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun scopeKey(providerId: String, baseUrl: String, apiKey: String) =
        "$providerId|${baseUrl.trimEnd('/')}|${keyId(apiKey)}"

    private fun modelKey(providerId: String, baseUrl: String, apiKey: String, model: String) =
        "${scopeKey(providerId, baseUrl, apiKey)}|${model.removePrefix("models/")}"

    private val GENERIC_NOT_FOR_CHAT = listOf(
        "embed", "embedding", "whisper", "tts", "audio", "speech", "transcribe", "transcription",
        "realtime", "dall-e", "dalle", "imagen", "sora", "flux", "veo", "image", "moderation",
        "guard", "safeguard", "rerank", "babbage", "davinci", "curie", "ada-002", "playai",
        "orpheus", "lyria", "compound-", "robotics", "computer-use", "search-preview",
        "bge-", "e5-", "nomic-embed", "mxbai-embed",
    )

    private val MODEL_ERROR_PATTERNS = Regex(
        """model[_\s-]*not[_\s-]*found|does not exist|has been decommissioned|no longer supported|""" +
            """no longer available|not supported for generatecontent|unknown model|invalid model|""" +
            """model is deprecated|retired|access to model""",
        RegexOption.IGNORE_CASE,
    )

    /** True when an HTTP response indicates the model ID itself is missing, retired, or unsupported. */
    fun isModelError(code: Int, body: String): Boolean = when (code) {
        404 -> true
        400, 403, 410, 422 -> MODEL_ERROR_PATTERNS.containsMatchIn(body)
        else -> false
    }

    /** Picks the best chat/tool-capable model among [ids] for [providerId]. Null if none fit. */
    fun pick(providerId: String, ids: List<String>, exclude: Set<String> = emptySet()): String? {
        val cleaned = ids
            .map { it.removePrefix("models/").trim() }
            .filter { it.isNotEmpty() && it !in exclude && isChatCandidate(providerId, it) }
            .distinct()
        if (cleaned.isEmpty()) return null
        return when (providerId) {
            "gemini" -> GeminiModels.pick(cleaned)
            "groq" -> cleaned.sortedWith(
                compareBy<String> { groqRank(it) }
                    .thenByDescending { versionScore(it) }
                    .thenBy { it.length },
            ).firstOrNull()
            "openai" -> cleaned.sortedWith(
                compareBy<String> { openAiRank(it) }
                    .thenByDescending { versionScore(it) }
                    .thenBy { if ("preview" in it.lowercase() || Regex("""-\d{4}-\d{2}-\d{2}$""").containsMatchIn(it)) 1 else 0 }
                    .thenBy { it.length },
            ).firstOrNull()
            "anthropic" -> cleaned.sortedWith(
                compareBy<String> { anthropicRank(it) }
                    .thenByDescending { versionScore(it) }
                    .thenByDescending { dateScore(it) }
                    .thenBy { it.length },
            ).firstOrNull()
            "openrouter" -> cleaned.sortedWith(
                compareBy<String> { openRouterRank(it) }
                    .thenByDescending { versionScore(it) }
                    .thenBy { it.length },
            ).firstOrNull()
            "deepseek" -> cleaned.sortedWith(
                compareBy<String> {
                    val low = it.lowercase()
                    when {
                        "chat" in low -> 0
                        "v4" in low -> 1
                        "reasoner" in low -> 2
                        else -> 3
                    }
                }.thenByDescending { versionScore(it) }.thenBy { it.length },
            ).firstOrNull()
            else -> cleaned.firstOrNull()
        }
    }

    private fun isChatCandidate(providerId: String, rawId: String): Boolean {
        val id = rawId.lowercase()
        if (GENERIC_NOT_FOR_CHAT.any { it in id }) return false
        return when (providerId) {
            "openai" -> (id.startsWith("gpt-") || id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4") || id.startsWith("chatgpt-")) &&
                "-codex" !in id && "instruct" !in id
            "anthropic" -> id.startsWith("claude-")
            "groq" -> "distil-whisper" !in id && "allam" !in id
            "deepseek" -> id.startsWith("deepseek-")
            "openrouter" -> !id.endsWith(":vision") && "sdxl" !in id && "midjourney" !in id
            else -> true
        }
    }

    private fun groqRank(rawId: String): Int {
        val id = rawId.lowercase()
        return when {
            "llama-3.3-70b" in id -> 0
            "llama-4-scout" in id || "llama-4-maverick" in id -> 1
            "qwen" in id -> 2
            "gpt-oss" in id -> 3
            "llama-3.1-8b" in id -> 4
            "deepseek" in id -> 5
            "mixtral" in id -> 6
            "llama" in id -> 7
            else -> 8
        }
    }

    private fun openAiRank(rawId: String): Int {
        val id = rawId.lowercase()
        return when {
            id.startsWith("gpt-5") && "nano" !in id -> 0
            id.startsWith("gpt-4.1") && "nano" !in id -> 1
            id.startsWith("gpt-4o") && "mini" !in id -> 2
            id.startsWith("gpt-4.1-mini") || id.startsWith("gpt-4o-mini") -> 3
            id.startsWith("gpt-5") -> 4
            id.startsWith("gpt-4") -> 5
            id.startsWith("o4") || id.startsWith("o3") -> 6
            else -> 7
        }
    }

    private fun anthropicRank(rawId: String): Int {
        val id = rawId.lowercase()
        return when {
            "sonnet" in id -> 0
            "opus" in id -> 1
            "haiku" in id -> 2
            else -> 3
        }
    }

    private fun openRouterRank(rawId: String): Int {
        val id = rawId.lowercase()
        return when {
            "gemini-2.5-flash" in id -> 0
            "claude-sonnet" in id -> 1
            "gpt-4.1" in id || "gpt-4o" in id -> 2
            "llama-3.3-70b" in id -> 3
            id.endsWith(":free") -> 4
            else -> 5
        }
    }

    private fun versionScore(id: String): Double =
        Regex("""(\d+(?:\.\d+)?)""").find(id.lowercase())?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

    private fun dateScore(id: String): Long =
        Regex("""(\d{8})""").find(id)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

    fun forget(config: ProviderConfig) {
        if (GeminiModels.isGemini(config)) GeminiModels.forget(config)
        else cache.remove(scopeKey(config.preset.id, config.baseUrl, config.apiKey))
    }

    fun markLimited(config: ProviderConfig, model: String, forMs: Long) {
        if (GeminiModels.isGemini(config)) {
            GeminiModels.markLimited(config, model, forMs)
            return
        }
        limited[modelKey(config.preset.id, config.baseUrl, config.apiKey, model)] = SystemClock.elapsedRealtime() + forMs
    }

    fun isLimited(config: ProviderConfig, model: String): Boolean {
        if (GeminiModels.isGemini(config)) return GeminiModels.isLimited(config, model)
        return (limited[modelKey(config.preset.id, config.baseUrl, config.apiKey, model)] ?: 0L) > SystemClock.elapsedRealtime()
    }

    fun markUnavailable(config: ProviderConfig, model: String) {
        if (GeminiModels.isGemini(config)) {
            GeminiModels.markUnavailable(config, model)
            return
        }
        unavailable[modelKey(config.preset.id, config.baseUrl, config.apiKey, model)] = SystemClock.elapsedRealtime() + UNAVAILABLE_MS
        cache.remove(scopeKey(config.preset.id, config.baseUrl, config.apiKey))
    }

    fun isUnavailable(config: ProviderConfig, model: String): Boolean {
        if (GeminiModels.isGemini(config)) return GeminiModels.isUnavailable(config, model)
        return (unavailable[modelKey(config.preset.id, config.baseUrl, config.apiKey, model)] ?: 0L) > SystemClock.elapsedRealtime()
    }

    fun resolve(http: OkHttpClient, config: ProviderConfig, exclude: Set<String> = emptySet()): String {
        if (GeminiModels.isGemini(config)) return GeminiModels.resolve(http, config, exclude)
        val sk = scopeKey(config.preset.id, config.baseUrl, config.apiKey)
        cache[sk]?.let { (model, at) ->
            if (SystemClock.elapsedRealtime() - at < CACHE_MS &&
                model !in exclude && !isUnavailable(config, model) && !isLimited(config, model)
            ) return model
        }
        val all = fetchModels(http, config)
        val available = all.filterNot { it in exclude || isUnavailable(config, it) }
        val model = pick(config.preset.id, available.filterNot { isLimited(config, it) })
            ?: pick(config.preset.id, available)
            ?: throw IOException("No compatible chat models found for ${config.preset.label}.")
        cache[sk] = model to SystemClock.elapsedRealtime()
        return model
    }

    fun alternative(http: OkHttpClient, config: ProviderConfig, current: String, exclude: Set<String> = emptySet()): String? {
        if (GeminiModels.isGemini(config)) return GeminiModels.alternative(http, config, current, exclude)
        val skip = exclude + current.removePrefix("models/")
        return pick(
            config.preset.id,
            fetchModels(http, config).filter { it !in skip && !isUnavailable(config, it) && !isLimited(config, it) },
        )
    }

    /** Pins a model that just responded successfully so future requests keep using it. */
    fun rememberWorking(config: ProviderConfig, model: String) {
        if (GeminiModels.isGemini(config)) {
            GeminiModels.rememberWorking(config, model)
            return
        }
        val clean = model.removePrefix("models/").trim()
        if (clean.isNotEmpty() && !isAuto(clean)) {
            cache[scopeKey(config.preset.id, config.baseUrl, config.apiKey)] = clean to SystemClock.elapsedRealtime()
        }
    }

    /** Fetches selectable chat model IDs for [config], ranked with recommended models first. */
    fun listChoices(http: OkHttpClient, config: ProviderConfig): List<String> {
        if (GeminiModels.isGemini(config)) return GeminiModels.listChatModels(http, config)
        val raw = fetchModels(http, config).distinct()
        val best = pick(config.preset.id, raw)
        val rest = raw.filterNot { it == best }.sorted()
        return if (best != null) listOf(best) + rest else rest
    }

    private fun fetchModels(http: OkHttpClient, config: ProviderConfig): List<String> {
        val sk = scopeKey(config.preset.id, config.baseUrl, config.apiKey)
        lists[sk]?.let { (ids, at) -> if (SystemClock.elapsedRealtime() - at < CACHE_MS) return ids }
        val client = fastClient(http)
        val ids = when (config.preset.kind) {
            ApiKind.ANTIGRAVITY -> return emptyList()
            ApiKind.ANTHROPIC -> listAnthropicModels(client, config.baseUrl, config.apiKey)
            ApiKind.OPENAI_COMPATIBLE -> listOpenAiCompatibleModels(client, config.baseUrl, config.apiKey, config.preset.label)
        }
        if (ids.isEmpty()) throw IOException("${config.preset.label} returned no models.")
        lists[sk] = ids to SystemClock.elapsedRealtime()
        return ids
    }

    internal fun listOpenAiCompatibleModels(http: OkHttpClient, baseUrl: String, apiKey: String, label: String): List<String> {
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/models")
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .get()
            .build()
        return http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Couldn't list $label models (HTTP ${resp.code}): ${text.take(300)}")
            val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
            }
        }
    }

    internal fun listAnthropicModels(http: OkHttpClient, baseUrl: String, apiKey: String): List<String> {
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + "/v1/models?limit=100")
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .get()
            .build()
        return http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Couldn't list Claude models (HTTP ${resp.code}): ${text.take(300)}")
            val arr = JSONObject(text).optJSONArray("data") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
            }
        }
    }
}
