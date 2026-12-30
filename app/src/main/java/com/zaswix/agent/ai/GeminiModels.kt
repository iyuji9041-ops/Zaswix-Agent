package com.zaswix.agent.ai

import android.os.SystemClock
import com.zaswix.agent.ProviderConfig
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Picks a Gemini model by itself, so adding a Gemini key is enough. The model "auto" (the default for new Gemini models)
 * is resolved from the models the key can use, and a fixed model that Google has retired (HTTP 404) is replaced the
 * same way. A model ID typed in by hand is used as it is while it works.
 */
object GeminiModels {
    const val AUTO = "auto"

    fun isAuto(model: String) = model.isBlank() || model.equals(AUTO, ignoreCase = true)

    fun isGemini(config: ProviderConfig) = config.preset.id == "gemini"

    /** Models that can't hold a conversation with tools, or are meant for something else. */
    private val NOT_FOR_CHAT = listOf(
        "tts", "image", "embedding", "embed", "live", "audio", "native", "vision", "aqa", "computer-use", "robotics",
        "learnlm", "gemma", "imagen", "veo", "exp-", "-exp", "thinking", "deep-research",
        "nano-banana", "transcribe", "lyria", "medgemma", "shieldgemma", "omni", "customtools", "realtime", "rerank",
        "moderation",
    )

    /** Free-tier-friendly Gemini chat models in priority order (avoids heavy/limit:0 preview models). */
    val CHAT_PREFERRED_ORDER: List<String> = listOf(
        "gemini-4-hydrogen",
        "gemini-3.8-flash",
        "gemini-3.5-flash-lite",
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash",
    )

    private fun preferredChatRank(id: String): Int =
        CHAT_PREFERRED_ORDER.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it }

    private fun chatComparator(): Comparator<String> =
        compareBy<String> { preferredChatRank(it) }
            .thenBy { if ("preview" in it || "latest" in it) 1 else 0 }
            .thenByDescending { version(it) }
            .thenBy { tier(it) }
            .thenBy { it.length }

    /**
     * All chat-capable Gemini models among [ids], ranked free-tier-first ([CHAT_PREFERRED_ORDER]), then stable
     * before preview, newest version, and Flash before Pro before Flash-Lite.
     */
    fun rankChat(ids: List<String>): List<String> = ids
        .map { it.removePrefix("models/").trim() }
        .filter { id -> id.startsWith("gemini-") && NOT_FOR_CHAT.none { it in id } }
        .distinct()
        .sortedWith(chatComparator())

    /**
     * The best general model among [ids] ("gemini-2.5-flash" or "models/gemini-2.5-flash"): prefers free-tier-capable
     * models in [CHAT_PREFERRED_ORDER], then stable before preview, newest version, and Flash before Pro. Null if none fit.
     */
    fun pick(ids: List<String>): String? = rankChat(ids).firstOrNull()

    private fun version(id: String): Double =
        Regex("""^gemini-(\d+(?:\.\d+)?)""").find(id)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0

    private fun tier(id: String): Int = when {
        "flash-lite" in id -> 2
        "flash" in id -> 0
        "pro" in id -> 1
        else -> 3
    }

    /** Resolved models per key, so the list is fetched once every few hours, not on every request. */
    private val cache = ConcurrentHashMap<String, Pair<String, Long>>()
    private const val CACHE_MS = 6 * 60 * 60_000L

    private fun keyId(apiKey: String) = ProviderModels.keyId(apiKey)

    private fun fastClient(http: OkHttpClient): OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** Pins a chat model that just succeeded for [config]'s key so future turns reuse it instead of rotating. */
    fun rememberWorking(config: ProviderConfig, model: String) {
        val clean = model.removePrefix("models/").trim()
        if (clean.isNotEmpty() && !isAuto(clean)) {
            cache[keyId(config.apiKey)] = clean to SystemClock.elapsedRealtime()
        }
    }

    /** Pins a speech model that just succeeded for [apiKey]. */
    fun rememberWorkingSpeech(apiKey: String, model: String) {
        val clean = model.removePrefix("models/").trim()
        if (clean.isNotEmpty() && !isAuto(clean)) {
            cache["tts:" + keyId(apiKey)] = clean to SystemClock.elapsedRealtime()
        }
    }

    /** The speech model already picked for [apiKey], if it was picked recently. */
    fun cachedSpeech(apiKey: String): String? =
        cache["tts:" + keyId(apiKey)]?.takeIf { SystemClock.elapsedRealtime() - it.second < CACHE_MS }?.first

    /** Forgets the speech model picked for [apiKey] (it stopped working). */
    fun forgetSpeech(apiKey: String) { cache.remove("tts:" + keyId(apiKey)) }

    /** Forgets the model picked for [config]'s key (it stopped working), so the next [resolve] asks Google again. */
    fun forget(config: ProviderConfig) { cache.remove(keyId(config.apiKey)) }

    /** The model to use for [config]: the best one the key can use that hasn't hit its limit. Throws when there is none. */
    fun resolve(http: OkHttpClient, config: ProviderConfig, exclude: Set<String> = emptySet()): String {
        val cacheKey = keyId(config.apiKey)
        cache[cacheKey]?.let { (model, at) ->
            if (SystemClock.elapsedRealtime() - at < CACHE_MS &&
                model !in exclude && !isUnavailable(config, model) && !isLimited(config, model)
            ) return model
        }
        val available = chatModels(http, config).filterNot { it in exclude || isUnavailable(config, it) }
        val model = pick(available.filterNot { isLimited(config, it) }) ?: pick(available)
            ?: throw IOException("None of the Gemini models for this key can chat.")
        cache[cacheKey] = model to SystemClock.elapsedRealtime()
        return model
    }

    /** Ranked list of chat-capable Gemini models available for [config]'s API key (for the model picker UI). */
    fun listChatModels(http: OkHttpClient, config: ProviderConfig): List<String> =
        rankChat(chatModels(http, config))

    /** The models [config]'s key can generate content with, fetched once every few hours. */
    private fun chatModels(http: OkHttpClient, config: ProviderConfig): List<String> {
        val key = keyId(config.apiKey)
        lists[key]?.let { (ids, at) -> if (SystemClock.elapsedRealtime() - at < CACHE_MS) return ids }
        // The OpenAI-compatible address ends in /openai; the model list with each model's abilities is next to it.
        val ids = listModels(fastClient(http), config.baseUrl.trimEnd('/').removeSuffix("/openai"), config.apiKey)
            .map { it.removePrefix("models/") }
        if (ids.isNotEmpty()) lists[key] = ids to SystemClock.elapsedRealtime()
        return ids
    }
    private val lists = ConcurrentHashMap<String, Pair<List<String>, Long>>()

    // ---- Rate limits ----
    //
    // The free tier allows a few requests a minute and a few hundred a day, counted per model. A phone task makes one
    // request per step, so a busy day can use a model up. Another Gemini model has its own allowance, so Jarvis moves to
    // it instead of stopping.

    /** What a "429 Too Many Requests" said: whether the daily allowance is gone, how long to wait, and whether quota is 0. */
    data class Limit(val perDay: Boolean, val retryAfterMs: Long?, val zeroQuota: Boolean = false)

    fun parseLimit(body: String, retryAfterHeader: String?): Limit {
        val zeroQuota = Regex("""\blimit\s*[:=]\s*0\b""", RegexOption.IGNORE_CASE).containsMatchIn(body)
        val perDay = zeroQuota || Regex("""per\s*day|PerDay|\b(TPD|RPD)\b""", RegexOption.IGNORE_CASE).containsMatchIn(body)
        val delayMs = Regex(""""retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"""").find(body)?.groupValues?.get(1)?.toDoubleOrNull()?.let { (it * 1000).toLong() }
            ?: parseTryAgainMs(body)
            ?: retryAfterHeader?.trim()?.toDoubleOrNull()?.let { (it * 1000).toLong() }
        return Limit(perDay, delayMs, zeroQuota)
    }

    private fun parseTryAgainMs(body: String): Long? {
        val m = Regex("""try again in\s+(?:(\d+)h)?(?:(\d+)m)?(?:(\d+(?:\.\d+)?)s)?""", RegexOption.IGNORE_CASE).find(body) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val sec = m.groupValues[3].toDoubleOrNull() ?: 0.0
        val totalMs = ((h * 3600 + min * 60 + sec) * 1000).toLong()
        return totalMs.takeIf { it > 0L }
    }

    private const val UNAVAILABLE_MS = 24 * 60 * 60_000L
    private val limited = ConcurrentHashMap<String, Long>()
    private val unavailable = ConcurrentHashMap<String, Long>()
    private fun modelKey(apiKey: String, model: String) = "${keyId(apiKey)}|${model.removePrefix("models/")}"

    fun markLimited(config: ProviderConfig, model: String, forMs: Long) {
        limited[modelKey(config.apiKey, model)] = SystemClock.elapsedRealtime() + forMs
    }

    fun isLimited(config: ProviderConfig, model: String): Boolean =
        (limited[modelKey(config.apiKey, model)] ?: 0L) > SystemClock.elapsedRealtime()

    /** Remembers that [model] returned 404 / retired / zero-quota for [config]'s key so future picks skip it. */
    fun markUnavailable(config: ProviderConfig, model: String) = markUnavailable(config.apiKey, model)

    /** Remembers that [model] returned 404 / retired / zero-quota for [apiKey] and drops cached chat/speech picks. */
    fun markUnavailable(apiKey: String, model: String) {
        unavailable[modelKey(apiKey, model)] = SystemClock.elapsedRealtime() + UNAVAILABLE_MS
        cache.remove(keyId(apiKey))
        forgetSpeech(apiKey)
    }

    fun isUnavailable(config: ProviderConfig, model: String): Boolean = isUnavailable(config.apiKey, model)

    fun isUnavailable(apiKey: String, model: String): Boolean =
        (unavailable[modelKey(apiKey, model)] ?: 0L) > SystemClock.elapsedRealtime()

    /** Another chat model for this key that is available and hasn't hit its limit, or null. */
    fun alternative(http: OkHttpClient, config: ProviderConfig, current: String, exclude: Set<String> = emptySet()): String? {
        val skip = exclude + current.removePrefix("models/")
        return pick(chatModels(http, config).filter {
            it !in skip && !isUnavailable(config, it) && !isLimited(config, it)
        })
    }

    /** Milliseconds until the daily allowance comes back (midnight Pacific time). */
    fun untilDailyReset(nowMs: Long = System.currentTimeMillis()): Long {
        val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("America/Los_Angeles"))
        c.timeInMillis = nowMs
        c.add(java.util.Calendar.DAY_OF_YEAR, 1)
        c.set(java.util.Calendar.HOUR_OF_DAY, 0); c.set(java.util.Calendar.MINUTE, 0)
        c.set(java.util.Calendar.SECOND, 0); c.set(java.util.Calendar.MILLISECOND, 0)
        return (c.timeInMillis - nowMs).coerceAtLeast(60_000L)
    }

    /** What Jarvis says when every model is out of requests or has no free-tier quota. */
    fun limitMessage(limit: Limit): String = when {
        limit.zeroQuota -> "This Gemini key has no free-tier quota on the available models (limit: 0). " +
            "Enable billing for the key or add another provider (like Groq or OpenAI) in Jarvis."
        limit.perDay -> "Your Gemini key has used up today's free requests on every model it can use. They come back at " +
            "midnight Pacific time. A paid Gemini key, or a second model in Jarvis, avoids this."
        else -> "Gemini is getting too many requests from your key right now. Give it a minute and try again."
    }

    /** Curated Gemini voices: universal Studio voices first (work on both REST TTS and Live API). */
    val PREBUILT_VOICES: List<String> = listOf(
        "Charon", "Kore", "Puck", "Aoede", "Fenrir", "Orus",
        "Leda", "Zephyr", "Enceladus", "Umbriel", "Sulafat", "Fola",
    )

    /** Ordered production defaults for Gemini Live `BidiGenerateContent` WebSocket (matches DeepX order). */
    private val LIVE_PREFERRED_ORDER = listOf(
        "gemini-3.8-live",
        "gemini-3.8-live-extended-thinking",
        "gemini-live-1",
        "gemini-4-live",
        "gemini-3.1-flash-live-preview",
        "gemini-2.5-flash-native-audio-preview-12-2025",
    )

    /** Pick the best conversational `BidiGenerateContent` Live model among [ids]. */
    fun pickLive(ids: List<String>): String? {
        val clean = ids
            .map { it.removePrefix("models/").trim() }
            .filter { id ->
                id.startsWith("gemini-") &&
                    "translate" !in id &&
                    "transcribe" !in id &&
                    "duplex" !in id &&
                    "live" in id
            }
            .distinct()
        for (preferred in LIVE_PREFERRED_ORDER) {
            if (preferred in clean) return preferred
        }
        return clean.sortedWith(
            compareBy<String> { if ("preview" in it) 1 else 0 }
                .thenByDescending { version(it) }
                .thenBy { it.length },
        ).firstOrNull()
    }

    /** Pins a Gemini Live model that successfully completed `setupComplete` for [apiKey]. */
    fun rememberWorkingLive(apiKey: String, model: String) {
        val clean = model.removePrefix("models/").trim()
        if (clean.isNotEmpty()) {
            cache["live:" + keyId(apiKey)] = clean to SystemClock.elapsedRealtime()
        }
    }

    /** Resolved Live model candidate list: pinned working model -> key's supported bidi models -> fallback order. */
    fun liveCandidates(http: OkHttpClient?, base: String, apiKey: String): List<String> {
        val out = LinkedHashSet<String>()
        val kId = keyId(apiKey)
        cache["live:$kId"]?.takeIf { SystemClock.elapsedRealtime() - it.second < CACHE_MS }?.first?.let { pinned ->
            if (!isUnavailable(apiKey, pinned) && !isLimited(apiKey, pinned)) out += pinned
        }
        val discovered: List<String> = if (http != null && apiKey.isNotBlank()) {
            val cachedList = lists["live:$kId"]?.takeIf { SystemClock.elapsedRealtime() - it.second < CACHE_MS }?.first
            cachedList ?: runCatching {
                val quick = http.newBuilder()
                    .followRedirects(false)
                    .connectTimeout(4, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build()
                val found = listModelsByMethod(quick, base.trimEnd('/').removeSuffix("/openai"), apiKey, "bidiGenerateContent")
                    .map { it.removePrefix("models/").trim() }
                    .filter { "live" in it && "translate" !in it && "transcribe" !in it && "duplex" !in it }
                    .distinct()
                if (found.isNotEmpty()) lists["live:$kId"] = found to SystemClock.elapsedRealtime()
                found
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        if (discovered.isNotEmpty()) {
            // Prioritize models this key actually supports, ordered by LIVE_PREFERRED_ORDER.
            LIVE_PREFERRED_ORDER.forEach { if (it in discovered && !isUnavailable(apiKey, it) && !isLimited(apiKey, it)) out += it }
            discovered.forEach { if (!isUnavailable(apiKey, it) && !isLimited(apiKey, it)) out += it }
        }
        // Only fall back to hardcoded defaults if discovery failed or returned nothing.
        if (out.isEmpty()) {
            LIVE_PREFERRED_ORDER.forEach { if (!isUnavailable(apiKey, it) && !isLimited(apiKey, it)) out += it }
        }
        if (out.isEmpty()) out.addAll(LIVE_PREFERRED_ORDER)
        return out.toList()
    }

    fun isLimited(apiKey: String, model: String): Boolean =
        (limited[modelKey(apiKey, model)] ?: 0L) > SystemClock.elapsedRealtime()

    fun markLimited(apiKey: String, model: String, forMs: Long = 60_000L) {
        limited[modelKey(apiKey, model)] = SystemClock.elapsedRealtime() + forMs
    }

    /** Free-tier-friendly Gemini TTS models in priority order (matches fast low-quota-cost order). */
    val TTS_PREFERRED_ORDER: List<String> = listOf(
        "gemini-3.8-flash-lite-tts",
        "gemini-3.8-flash-tts",
        "gemini-3.1-flash-tts-preview",
        "gemini-2.5-flash-preview-tts",
    )

    private fun preferredTtsRank(id: String): Int =
        TTS_PREFERRED_ORDER.indexOf(id).let { if (it < 0) Int.MAX_VALUE else it }

    /**
     * The best speech model among [ids] ("gemini-2.5-flash-preview-tts"): prefers [TTS_PREFERRED_ORDER],
     * then stable before preview, newest version, and Flash (quicker to start talking) before Pro.
     */
    fun pickSpeech(ids: List<String>): String? = ids
        .map { it.removePrefix("models/").trim() }
        .filter { it.startsWith("gemini-") && "tts" in it }
        .distinct()
        .sortedWith(
            compareBy<String> { preferredTtsRank(it) }
                .thenBy { if ("preview" in it) 1 else 0 }
                .thenByDescending { version(it) }
                .thenBy { tier(it) },
        )
        .firstOrNull()

    /** The speech model for a Gemini voice whose model is "auto". [base] is the API address (…/v1beta). */
    fun resolveSpeech(http: OkHttpClient, base: String, apiKey: String, exclude: Set<String> = emptySet()): String {
        val cacheKey = "tts:" + keyId(apiKey)
        cache[cacheKey]?.let { (model, at) ->
            if (SystemClock.elapsedRealtime() - at < CACHE_MS &&
                model !in exclude && !isUnavailable(apiKey, model) && !isLimited(apiKey, model)
            ) return model
        }
        val all = listModels(fastClient(http), base.trimEnd('/'), apiKey)
            .map { it.removePrefix("models/") }
            .filterNot { it in exclude || isUnavailable(apiKey, it) }
        val model = pickSpeech(all.filterNot { isLimited(apiKey, it) })
            ?: pickSpeech(all)
            ?: throw IOException("This Gemini key has no speech model.")
        cache[cacheKey] = model to SystemClock.elapsedRealtime()
        return model
    }

    /** Another Gemini TTS model for [apiKey] that is not excluded, unavailable, or rate-limited. */
    fun alternativeSpeech(http: OkHttpClient, base: String, apiKey: String, current: String, exclude: Set<String> = emptySet()): String? {
        val skip = exclude + current.removePrefix("models/")
        return runCatching {
            val all = listModels(fastClient(http), base.trimEnd('/'), apiKey).map { it.removePrefix("models/") }
            pickSpeech(all.filter { it !in skip && !isUnavailable(apiKey, it) && !isLimited(apiKey, it) })
        }.getOrNull()
    }

    /** Fetches prebuilt voice names from `GET /v1beta/voices?type=prebuilt`, falling back to [PREBUILT_VOICES]. */
    fun fetchVoices(http: OkHttpClient, base: String, apiKey: String): List<String> {
        if (apiKey.isBlank()) return PREBUILT_VOICES
        return runCatching {
            val cleanBase = base.trimEnd('/').removeSuffix("/openai")
            val request = Request.Builder()
                .url("$cleanBase/voices?type=prebuilt")
                .header("x-goog-api-key", apiKey)
                .get()
                .build()
            fastClient(http).newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching PREBUILT_VOICES
                val arr = JSONObject(resp.body?.string().orEmpty()).optJSONArray("voices") ?: return@runCatching PREBUILT_VOICES
                val names = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    o.optString("name").ifBlank { o.optString("displayName") }.substringAfterLast('/').trim().takeIf { it.isNotEmpty() }
                }.distinct()
                if (names.isEmpty()) PREBUILT_VOICES else (PREBUILT_VOICES + names).distinct().take(40)
            }
        }.getOrDefault(PREBUILT_VOICES)
    }

    /** Pre-warms model discovery right after a user pastes their Gemini key so first chat/voice is instant. */
    fun warmCatalog(http: OkHttpClient, apiKey: String, base: String = "https://generativelanguage.googleapis.com/v1beta") {
        val clean = apiKey.trim()
        if (clean.isEmpty()) return
        runCatching {
            val ids = listModels(fastClient(http), base.trimEnd('/').removeSuffix("/openai"), clean).map { it.removePrefix("models/") }
            if (ids.isNotEmpty()) lists[keyId(clean)] = ids to SystemClock.elapsedRealtime()
            pick(ids)?.let { cache[keyId(clean)] = it to SystemClock.elapsedRealtime() }
            pickSpeech(ids)?.let { cache["tts:" + keyId(clean)] = it to SystemClock.elapsedRealtime() }
        }
    }

    /** The names of the models [apiKey] can use to generate content, from the API at [base] (…/v1beta). */
    private fun listModels(http: OkHttpClient, base: String, apiKey: String): List<String> =
        listModelsByMethod(http, base, apiKey, "generateContent")

    private fun listModelsByMethod(http: OkHttpClient, base: String, apiKey: String, method: String): List<String> {
        val request = Request.Builder().url("$base/models?pageSize=1000").header("x-goog-api-key", apiKey).get().build()
        return http.newCall(request).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Couldn't list Gemini models (HTTP ${resp.code}): ${text.take(300)}")
            val models = JSONObject(text).optJSONArray("models") ?: throw IOException("Gemini returned no models.")
            (0 until models.length()).map { models.getJSONObject(it) }.filter { m ->
                val methods = m.optJSONArray("supportedGenerationMethods")
                methods == null || (0 until methods.length()).any { methods.optString(it) == method }
            }.map { it.optString("name") }
        }
    }
}
