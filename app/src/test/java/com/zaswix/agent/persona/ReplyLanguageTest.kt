package com.zaswix.agent.persona

import com.zaswix.agent.service.JarvisService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReplyLanguageTest {

    @Test
    fun englishIsAskedForByNameWhateverThePhoneLanguage() {
        assertEquals("en-IN", ReplyLanguage.recognizerTag("en", Locale("hi", "IN")))
        assertEquals("en-GB", ReplyLanguage.recognizerTag("en", Locale.UK))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("de", "DE")))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("en")))
    }

    @Test
    fun hindiModeListensInHindi() {
        assertEquals("hi-IN", ReplyLanguage.recognizerTag("hi", Locale.US))
    }

    @Test
    fun chatPromptAllowsHindiAndHinglish() {
        val en = JarvisService.chatPrompt("en")
        val hi = JarvisService.chatPrompt("hi")
        assertTrue(en.contains("Always answer in English"))
        assertTrue(hi.contains("Hindi, Hinglish, or English"))
        assertFalse(hi.contains("English only"))
    }

    @Test
    fun detectsDevanagariAndSelectsBestSpeakerLocale() {
        assertTrue(ReplyLanguage.hasDevanagari("आज मौसम अच्छा है"))
        assertFalse(ReplyLanguage.hasDevanagari("Aaj mausam achha hai"))
        assertEquals("hi-IN", ReplyLanguage.speakerTag("आज मौसम अच्छा है", "en", Locale.US))
        assertEquals("hi-IN", ReplyLanguage.speakerTag("Aaj mausam achha hai", "hi", Locale.US))
        assertEquals("en-US", ReplyLanguage.speakerTag("Weather is sunny", "en", Locale.US))
    }
}
