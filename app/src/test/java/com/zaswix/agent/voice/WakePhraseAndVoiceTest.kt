package com.zaswix.agent.voice

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zaswix.agent.Settings
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WakePhraseAndVoiceTest {

    private fun loadScores(): Map<String, Float> {
        val candidates = listOf(
            File("src/main/assets/wake-pieces.txt"),
            File("app/src/main/assets/wake-pieces.txt"),
        )
        val file = candidates.first { it.isFile }
        return file.useLines { lines ->
            lines.associate { it.substringBefore(' ') to it.substringAfter(' ').toFloat() }
        }
    }

    @Test fun heyYutaProducesCleanPhoneticTokensFirst() {
        val scores = loadScores()
        val lines = WakePhrase.keywordLines(scores, "Hey Yuta")
        assertTrue(lines.isNotEmpty())
        assertTrue(lines.all { it.endsWith("@CUSTOM") })
        // First entry must not contain a bare " ▁ " token; phonetic "Hey You Ta" comes ahead of raw "Hey Yuta".
        assertFalse("Expected clean first line, got: ${lines.first()}", lines.first().contains(" ▁ "))
        assertTrue("Expected YOU TA variant in $lines", lines.any { it.contains("▁YOU ▁TA") })
        assertTrue("Expected tuned sensitivity in $lines", lines.first().contains(":2.6 #0.05"))
    }

    @Test fun shortSingleTokenPhrasesKeepStricterThreshold() {
        val scores = loadScores()
        val lines = WakePhrase.keywordLines(scores, "Hey")
        assertTrue(lines.isNotEmpty())
        assertTrue("Expected stricter threshold for short phrase: ${lines.first()}", lines.first().contains(":2.2 #0.12"))
    }

    @Test fun systemVoicePriorityPutsIndianVoicesFirst() {
        assertTrue(SystemVoice.priorityFor("en-IN") < SystemVoice.priorityFor("en-US"))
        assertTrue(SystemVoice.priorityFor("hi-IN") < SystemVoice.priorityFor("en-GB"))
        assertTrue(SystemVoice.priorityFor("en-US") < SystemVoice.priorityFor("fr-FR"))
    }

    @Test fun voiceLockAndPitchPersistAndClamp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = Settings(app)
        assertEquals("", settings.systemVoiceName)
        assertEquals(1.0f, settings.voicePitch, 0.001f)

        settings.systemVoiceName = "  en-in-x-end-network  "
        settings.voicePitch = 0.2f
        assertEquals("en-in-x-end-network", settings.systemVoiceName)
        assertEquals(0.6f, settings.voicePitch, 0.001f)

        settings.voicePitch = 3.0f
        assertEquals(1.5f, settings.voicePitch, 0.001f)
    }
}
