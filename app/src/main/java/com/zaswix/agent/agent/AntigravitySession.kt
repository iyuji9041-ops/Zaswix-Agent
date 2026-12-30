package com.zaswix.agent.agent

import com.zaswix.agent.ProviderConfig
import org.json.JSONObject
import java.util.UUID

/**
 * Adapts the embedded `agy` CLI (`agy -p --output-format stream-json`) to [ChatSession].
 * - Chat mode (`tools.isEmpty()`): streams live spoken deltas (markdown/URLs cleaned) and supports web search.
 * - Phone-control mode (`tools.isNotEmpty()`): uses a strict single-JSON-object tool protocol so [PhoneAgent] and
 *   [SensitiveActions] work unchanged.
 */
class AntigravitySession(
    private val config: ProviderConfig,
    private val system: String,
    private val tools: List<ToolSpec>,
    private val runner: AgyRunner,
) : ChatSession {

    @Volatile private var conversationId: String? = null
    @Volatile private var activeRequestId: String? = null
    @Volatile private var cancelled = false
    @Volatile private var statusListener: ((String) -> Unit)? = null
    private var seededHistory: List<Pair<String, String>> = emptyList()
    private var sentSystem = false

    override val activeModel: String
        get() = config.model.ifBlank { "antigravity" }

    override fun onStatus(listener: (String) -> Unit) {
        statusListener = listener
    }

    override fun cancel() {
        cancelled = true
        activeRequestId?.let { runner.cancel(it) }
    }

    override fun seedHistory(exchanges: List<Pair<String, String>>) {
        seededHistory = exchanges
    }

    override fun send(userText: String?, toolOutputs: List<ToolOutput>): AssistantTurn =
        send(userText, toolOutputs) {}

    override fun send(userText: String?, toolOutputs: List<ToolOutput>, onText: (String) -> Unit): AssistantTurn {
        cancelled = false
        val reqId = UUID.randomUUID().toString()
        activeRequestId = reqId
        statusListener?.invoke("Thinking with Antigravity…")
        val prompt = buildPrompt(userText, toolOutputs)
        var streamedAny = false

        val result = try {
            runner.chat(
                requestId = reqId,
                prompt = prompt,
                conversationId = conversationId,
                model = config.model.ifBlank { "auto" },
                effort = config.effort.ifBlank { "low" },
                isCancelled = { cancelled },
                onDelta = { delta ->
                    if (tools.isEmpty()) {
                        val cleaned = delta.replace(MARKDOWN, "")
                        if (cleaned.isNotEmpty()) {
                            streamedAny = true
                            onText(cleaned)
                        }
                    }
                },
            )
        } finally {
            if (activeRequestId == reqId) activeRequestId = null
        }

        if (result.conversationId.isNotBlank()) conversationId = result.conversationId
        if (cancelled) return AssistantTurn("", emptyList(), stopNote = "Cancelled")

        if (tools.isEmpty()) {
            val cleaned = cleanSpokenText(result.text)
            if (cleaned.isNotBlank() && !streamedAny) onText(cleaned)
            return AssistantTurn(cleaned, emptyList())
        }
        return parseToolOrReply(result.text, tools.mapTo(HashSet()) { it.name })
    }

    private fun buildPrompt(userText: String?, toolOutputs: List<ToolOutput>): String = buildString {
        if (!sentSystem) {
            sentSystem = true
            append(system.trim()).append("\n")
            if (tools.isEmpty()) {
                append("\nVoice reply rules: answer in 1-3 short conversational sentences, no markdown, no code blocks, no raw URLs. You may use search_web for live facts like weather or news.\n")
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
                append("- [").append(if (out.isError) "ERROR" else "OK").append("] ").append(out.text)
                val jpeg = out.imageJpeg
                if (jpeg != null && jpeg.isNotEmpty()) {
                    val savedPath = EmbeddedAgyRuntime.current()?.saveScreenshot(jpeg)
                    if (savedPath != null) {
                        append(" (Screenshot saved at ").append(savedPath)
                            .append(" — use view_file on it to inspect the screen visually.)")
                    }
                }
                append("\n")
            }
        }
        if (!userText.isNullOrBlank()) {
            append(userText.trim())
        }
    }

    companion object {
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
