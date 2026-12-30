package com.zaswix.agent.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiModelsTest {

    @Test
    fun picksFreeTierPreferredBeforeHeavyUnknownModels() {
        val ids = listOf(
            "models/gemini-4-helium", "models/gemini-3.7-flash", "models/gemini-3.6-flash",
            "models/gemini-2.5-flash", "models/gemini-2.5-pro", "models/gemini-2.5-flash-lite",
            "models/gemini-2.0-flash", "models/gemini-2.5-flash-preview-tts",
        )
        assertEquals("gemini-2.5-flash", GeminiModels.pick(ids))
        val withHydrogen = ids + "models/gemini-4-hydrogen"
        assertEquals("gemini-4-hydrogen", GeminiModels.pick(withHydrogen))
        val ranked = GeminiModels.rankChat(withHydrogen)
        assertEquals(listOf("gemini-4-hydrogen", "gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-2.0-flash"), ranked.take(4))
    }

    @Test
    fun aPreviewIsUsedWhenNothingStableIsLeft() {
        assertEquals("gemini-3-flash-preview", GeminiModels.pick(listOf("gemini-3-flash-preview", "gemini-3-pro-preview", "gemini-2.5-flash-preview-tts")))
    }

    @Test
    fun newerVersionsWinWhenNeitherIsInPreferredList() {
        assertEquals("gemini-3.1-flash", GeminiModels.pick(listOf("gemini-2.9-flash", "gemini-3.1-flash", "gemini-3.1-pro")))
    }

    @Test
    fun nothingUsableGivesNull() {
        assertNull(GeminiModels.pick(listOf("models/text-embedding-004", "models/gemini-2.5-flash-preview-tts", "models/imagen-4.0")))
    }

    @Test
    fun emptyOrAutoMeansPickForMe() {
        assertTrue(GeminiModels.isAuto(""))
        assertTrue(GeminiModels.isAuto("Auto"))
    }
}
