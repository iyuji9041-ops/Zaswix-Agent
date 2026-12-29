package com.zaswix.agent.agent

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AntigravitySessionTest {
    @Test fun cleansMarkdownCodeAndUrlsForSpeech() {
        val raw = "Check **weather**:\n```bash\ncurl foo\n```\nSee https://example.com/a and `temp`!"
        val cleaned = AntigravitySession.cleanSpokenText(raw)
        assertFalse(cleaned.contains("```"))
        assertFalse(cleaned.contains("https://"))
        assertFalse(cleaned.contains("**"))
        assertTrue(cleaned.contains("weather"))
    }

    @Test fun parsesToolCallJsonAndFencedJson() {
        val allowed = setOf("tap", "open_app", "finish")
        val fenced = "```json\n{\"tool\":\"open_app\",\"arguments\":{\"name\":\"YouTube\"}}\n```"
        val turn = AntigravitySession.parseToolOrReply(fenced, allowed)
        assertEquals(1, turn.toolCalls.size)
        assertEquals("open_app", turn.toolCalls[0].name)
        assertEquals("YouTube", turn.toolCalls[0].arguments.getString("name"))
    }

    @Test fun rejectsUnknownToolAndFallsBackToPlainText() {
        val allowed = setOf("tap", "finish")
        val unknown = """{"tool":"run_shell","arguments":{"cmd":"rm -rf /"}}"""
        val turn = AntigravitySession.parseToolOrReply(unknown, allowed)
        assertTrue(turn.toolCalls.isEmpty())
        assertTrue(turn.text.isNotBlank())

        val prose = "I opened YouTube for you."
        val proseTurn = AntigravitySession.parseToolOrReply(prose, allowed)
        assertTrue(proseTurn.toolCalls.isEmpty())
        assertEquals("I opened YouTube for you.", proseTurn.text)
    }

    @Test fun extractsReplyJsonObject() {
        val allowed = setOf("tap")
        val replyJson = """{"reply":"Done, music is playing."}"""
        val turn = AntigravitySession.parseToolOrReply(replyJson, allowed)
        assertTrue(turn.toolCalls.isEmpty())
        assertEquals("Done, music is playing.", turn.text)
    }

    @Test fun streamsDeltasAndReusesConversationId() {
        val seenConvIds = mutableListOf<String?>()
        val seenEfforts = mutableListOf<String>()
        val fake = object : AgyRunner {
            override fun chat(
                requestId: String,
                prompt: String,
                conversationId: String?,
                model: String,
                effort: String,
                isCancelled: () -> Boolean,
                onDelta: (String) -> Unit,
            ): AgyChatResult {
                seenConvIds += conversationId
                seenEfforts += effort
                onDelta("Aaj ")
                onDelta("**dhoop** hai.")
                return AgyChatResult("conv-42", "Aaj **dhoop** hai.", "SUCCESS")
            }

            override fun cancel(requestId: String) {}
        }
        val preset = com.zaswix.agent.PROVIDERS.first { it.id == "antigravity" }
        val session = AntigravitySession(
            com.zaswix.agent.ProviderConfig(preset, preset.defaultBaseUrl, "", "auto", "high"),
            "Be helpful.",
            emptyList(),
            fake,
        )
        val deltas = mutableListOf<String>()
        val first = session.send("Mausam?", emptyList()) { deltas += it }
        assertEquals("Aaj dhoop hai.", first.text)
        assertEquals(listOf("Aaj ", "dhoop hai."), deltas)

        session.send("Aur kal?", emptyList())
        assertEquals(listOf(null, "conv-42"), seenConvIds)
        assertEquals(listOf("high", "high"), seenEfforts)
    }
}
