package com.zaswix.agent.agent

import com.zaswix.agent.ProviderConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

/**
 * Adapts Antigravity's local `agy --hub` cascade session to Jarvis's [ChatSession] interface.
 * - Chat mode (`tools.isEmpty()`): sends concise spoken-style instructions (live web search allowed) and cleans markdown/URLs.
 * - Phone-control mode (`tools.isNotEmpty()`): uses a strict single-JSON-object tool protocol so [PhoneAgent] and
 *   [SensitiveActions] work unchanged.
 */
class AntigravitySession(
    private val config: ProviderConfig,
    private val system: String,
    private val tools: List<ToolSpec>,
    private val client: AntigravityClient = AntigravityClient(config.baseUrl),
) : ChatSession {

    @Volatile private var cascadeId: String? = null
    @Volatile private var cancelled = false
    @Volatile private var statusListener: ((String) -> Unit)? = null
    private var stepOffset = 0
    private var seededHistory: List<Pair<String, String>> = emptyList()
    private var sentSystem = false

    override val activeModel: String
        get() = config.model.ifBlank { "antigravity" }

    override fun onStatus(listener: (String) -> Unit) {
        statusListener = listener
    }

    override fun cancel() {
        cancelled = true
        cascadeId?.let { client.cancelCascade(it) }
    }

    override fun seedHistory(exchanges: List<Pair<String, String>>) {
        seededHistory = exchanges
    }

    override fun send(userText: String?, toolOutputs: List<ToolOutput>): AssistantTurn =
        send(userText, toolOutputs) {}

    override fun send(userText: String?, toolOutputs: List<ToolOutput>, onText: (String) -> Unit): AssistantTurn {
        cancelled = false
        val id = cascadeId ?: client.startCascade().also { cascadeId = it }
        val prompt = buildPrompt(userText, toolOutputs)
        client.sendMessage(id, prompt)

        val deadline = System.currentTimeMillis() + TURN_TIMEOUT_MS
        var lastEmitted = ""
        var latestReply = ""

        while (System.currentTimeMillis() < deadline) {
            if (cancelled) return AssistantTurn("", emptyList(), stopNote = "Cancelled")
            val steps = client.trajectorySteps(id, stepOffset)
            val result = inspectSteps(steps, lastEmitted, onText)
            lastEmitted = result.emitted
            if (result.text.isNotBlank()) latestReply = result.text

            if (result.error != null) throw IOException(result.error)
            if (result.done) {
                stepOffset += steps.length()
                val raw = latestReply.trim()
                if (tools.isEmpty()) {
                    val cleaned = cleanSpokenText(raw)
                    if (cleaned.isNotBlank() && lastEmitted.isEmpty()) onText(cleaned)
                    return AssistantTurn(cleaned, emptyList())
                }
                return parseToolOrReply(raw, tools.mapTo(HashSet()) { it.name })
            }
            try {
                Thread.sleep(POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return AssistantTurn("", emptyList(), stopNote = "Interrupted")
            }
        }
        throw IOException("Antigravity timed out waiting for a reply.")
    }

    private data class PollResult(
        val text: String,
        val emitted: String,
        val done: Boolean,
        val error: String?,
    )

    private fun inspectSteps(steps: JSONArray, alreadyEmitted: String, onText: (String) -> Unit): PollResult {
        var latest = ""
        var emitted = alreadyEmitted
        var done = false
        var error: String? = null
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            val status = step.optString("status")
            step.optJSONObject("errorMessage")?.optJSONObject("error")?.let { errObj ->
                val msg = errObj.optString("userErrorMessage").ifBlank { errObj.optString("shortError") }
                if (msg.isNotBlank() && status == STATUS_ERROR) error = msg
            }
            val planner = step.optJSONObject("plannerResponse") ?: continue
            val text = planner.optString("modifiedResponse").ifBlank { planner.optString("response") }
            if (text.isNotBlank()) {
                latest = text
                // Stream delta only for plain chat (never stream raw JSON tool calls to TTS).
                if (tools.isEmpty()) {
                    val clean = cleanSpokenText(text)
                    if (clean.length > emitted.length && clean.startsWith(emitted)) {
                        onText(clean.substring(emitted.length))
                        emitted = clean
                    }
                }
            }
            if (status == STATUS_DONE || status == STATUS_CANCELED || status == STATUS_INTERRUPTED) {
                done = true
            } else if (status == STATUS_RUNNING || status == STATUS_GENERATING) {
                statusListener?.invoke("Thinking with Antigravity…")
            }
        }
        return PollResult(latest, emitted, done, error)
    }

    private fun buildPrompt(userText: String?, toolOutputs: List<ToolOutput>): String = buildString {
        if (!sentSystem) {
            sentSystem = true
            append(system.trim()).append("\n")
            if (tools.isEmpty()) {
                append("\nVoice reply rules: answer in 1-3 short conversational sentences, no markdown, no code blocks, no raw URLs. You may use web search for live facts like weather or news.\n")
            } else {
                append("\nRespond ONLY with ONE JSON object and no extra text:\n")
                append("- To call a tool: {\"tool\":\"<name>\",\"arguments\":{...}}\n")
                append("- To finish without a tool: {\"reply\":\"<short spoken answer>\"}\n")
                append("Allowed tools:\n")
                tools.forEach { t ->
                    append("- ").append(t.name).append(": ").append(t.description)
                        .append(" args=").append(t.parameters.toString()).append("\n")
                }
            }
            if (seededHistory.isNotEmpty()) {
                append("\nRecent conversation:\n")
                seededHistory.forEach { (u, a) -> append("User: ").append(u).append("\nAssistant: ").append(a).append("\n") }
            }
            append("\n")
        }
        if (toolOutputs.isNotEmpty()) {
            append("Tool results:\n")
            toolOutputs.forEach { out ->
                append("- [").append(if (out.isError) "ERROR" else "OK").append("] ").append(out.text).append("\n")
            }
        }
        if (!userText.isNullOrBlank()) {
            append(userText.trim())
        }
    }

    companion object {
        private const val POLL_MS = 350L
        private const val TURN_TIMEOUT_MS = 90_000L
        private const val STATUS_DONE = "CORTEX_STEP_STATUS_DONE"
        private const val STATUS_ERROR = "CORTEX_STEP_STATUS_ERROR"
        private const val STATUS_RUNNING = "CORTEX_STEP_STATUS_RUNNING"
        private const val STATUS_GENERATING = "CORTEX_STEP_STATUS_GENERATING"
        private const val STATUS_CANCELED = "CORTEX_STEP_STATUS_CANCELED"
        private const val STATUS_INTERRUPTED = "CORTEX_STEP_STATUS_INTERRUPTED"
        private val CODE_FENCE = Regex("""```[\s\S]*?```""")
        private val JSON_FENCE = Regex("""```(?:json)?\s*([\s\S]*?)\s*```""", RegexOption.IGNORE_CASE)
        private val URL = Regex("""https?://\S+""")
        private val MARKDOWN = Regex("""[*_`#>]+""")
        private val SPACES = Regex("""\s+""")

        fun cleanSpokenText(raw: String): String = raw
            .replace(CODE_FENCE, " ")
            .replace(URL, " ")
            .replace(MARKDOWN, "")
            .replace(SPACES, " ")
            .trim()

        fun parseToolOrReply(raw: String, allowedTools: Set<String>): AssistantTurn {
            val trimmed = raw.trim()
            val candidate = JSON_FENCE.find(trimmed)?.groupValues?.getOrNull(1)?.trim() ?: trimmed
            val json = if (candidate.startsWith("{") && candidate.endsWith("}")) {
                runCatching { JSONObject(candidate) }.getOrNull()
            } else null

            if (json != null) {
                val toolName = json.optString("tool").trim()
                if (toolName.isNotEmpty() && toolName in allowedTools) {
                    val args = json.optJSONObject("arguments") ?: JSONObject()
                    return AssistantTurn("", listOf(ToolCall(UUID.randomUUID().toString(), toolName, args)))
                }
                val reply = json.optString("reply").trim()
                if (reply.isNotEmpty()) return AssistantTurn(cleanSpokenText(reply), emptyList())
                if (toolName.isNotEmpty()) {
                    return AssistantTurn("I can't run that action.", emptyList())
                }
            }
            return AssistantTurn(cleanSpokenText(trimmed), emptyList())
        }
    }
}
