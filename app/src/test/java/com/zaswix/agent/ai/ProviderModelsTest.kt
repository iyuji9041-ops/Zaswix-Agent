package com.zaswix.agent.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderModelsTest {

    @Test
    fun picksBestChatModelForGroqAndSkipsNonChat() {
        val ids = listOf(
            "whisper-large-v3",
            "whisper-large-v3-turbo",
            "playai-tts",
            "meta-llama/llama-prompt-guard-2-22m",
            "meta-llama/llama-guard-4-12b",
            "llama-3.1-8b-instant",
            "llama-3.3-70b-versatile",
        )
        assertEquals("llama-3.3-70b-versatile", ProviderModels.pick("groq", ids))
    }

    @Test
    fun picksBestChatModelForOpenAiAndSkipsAudioImageEmbed() {
        val ids = listOf(
            "text-embedding-3-large",
            "whisper-1",
            "tts-1-hd",
            "dall-e-3",
            "gpt-4o-realtime-preview",
            "gpt-4o-audio-preview",
            "gpt-4o-transcribe",
            "omni-moderation-latest",
            "gpt-4o-mini",
            "gpt-4.1",
        )
        assertEquals("gpt-4.1", ProviderModels.pick("openai", ids))
    }

    @Test
    fun picksBestChatModelForAnthropic() {
        val ids = listOf(
            "claude-3-haiku-20240307",
            "claude-sonnet-4-20250514",
            "claude-opus-4-20250514",
        )
        assertEquals("claude-sonnet-4-20250514", ProviderModels.pick("anthropic", ids))
    }

    @Test
    fun picksChatModelForOpenRouterSkippingMediaAndEmbeddings() {
        val ids = listOf(
            "openai/text-embedding-3-small",
            "black-forest-labs/flux-pro",
            "google/gemini-2.5-flash",
            "openai/whisper-large-v3",
        )
        assertEquals("google/gemini-2.5-flash", ProviderModels.pick("openrouter", ids))
    }

    @Test
    fun picksFirstNonExcludedModelForLocalAndCustom() {
        val ids = listOf("nomic-embed-text", "qwen2.5-7b-instruct", "llama3")
        assertEquals("qwen2.5-7b-instruct", ProviderModels.pick("custom", ids))
        assertNull(ProviderModels.pick("custom", listOf("nomic-embed-text", "bge-large-en")))
    }

    @Test
    fun detectsZeroQuotaAndGroqLimits() {
        val zeroQuotaBody = """{"error":{"code":429,"message":"You exceeded your current quota. Quota exceeded for metric: generate_content_free_tier_requests, limit: 0, model: gemini-2.5-pro","status":"RESOURCE_EXHAUSTED","details":[{"@type":"type.googleapis.com/google.rpc.QuotaFailure","violations":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]}}"""
        val z = GeminiModels.parseLimit(zeroQuotaBody, null)
        assertTrue(z.zeroQuota)
        assertTrue(z.perDay)
        val msg = GeminiModels.limitMessage(z)
        assertFalse("must not claim user used up requests on limit: 0 -> $msg", msg.contains("used up today's"))

        val groqTpd = """{"error":{"message":"Rate limit reached for model `llama-3.3-70b-versatile` on tokens per day (TPD): Limit 100000, Used 99900. Please try again in 2m30s.","type":"tokens"}}"""
        val g = GeminiModels.parseLimit(groqTpd, null)
        assertTrue(g.perDay)
        assertEquals(150_000L, g.retryAfterMs)

        val groqSec = """{"error":{"message":"Rate limit reached. Please try again in 4.5s."}}"""
        val s = GeminiModels.parseLimit(groqSec, null)
        assertFalse(s.perDay)
        assertEquals(4_500L, s.retryAfterMs)
    }

    @Test
    fun detectsModelNotFoundIn400Errors() {
        assertTrue(ProviderModels.isModelError(404, """{"error":{"message":"model not found"}}"""))
        assertTrue(ProviderModels.isModelError(400, """{"error":{"message":"The model `llama-3-8b-8192` has been decommissioned and is no longer supported."}}"""))
        assertTrue(ProviderModels.isModelError(400, """{"error":{"message":"model_not_found"}}"""))
        assertFalse(ProviderModels.isModelError(400, """{"error":{"message":"Invalid JSON syntax in messages"}}"""))
        assertFalse(ProviderModels.isModelError(401, """{"error":{"message":"Invalid API key"}}"""))
    }
}
