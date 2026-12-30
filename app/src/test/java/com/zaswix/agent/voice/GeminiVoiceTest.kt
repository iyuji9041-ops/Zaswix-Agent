package com.zaswix.agent.voice

import com.zaswix.agent.CLOUD_VOICES
import com.zaswix.agent.ai.GeminiModels
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GeminiVoiceTest {

    @Test
    fun geminiIsOfferedAsAVoice() {
        val gemini = CLOUD_VOICES.first { it.id == "gemini" }
        assertEquals("auto", gemini.defaultModel)
        assertTrue(gemini.defaultBaseUrl.startsWith("https://generativelanguage.googleapis.com/"))
    }

    @Test
    fun audioIsReadFromTheResponse() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val part = JSONObject().put("inlineData", JSONObject()
            .put("mimeType", "audio/L16;codec=pcm;rate=24000")
            .put("data", android.util.Base64.encodeToString(pcm, android.util.Base64.NO_WRAP)))
        val body = JSONObject().put("candidates", JSONArray().put(JSONObject().put("content", JSONObject().put("parts", JSONArray().put(part)))))
        val (audio, rate) = CloudVoice.geminiAudio(body.toString())
        assertArrayEquals(pcm, audio)
        assertEquals(24000, rate)
        assertEquals(0, CloudVoice.geminiAudio("{\"error\":{}}").first.size)
    }

    @Test
    fun preferredFreeTierSpeechModelsWin() {
        val ids = listOf(
            "models/gemini-2.5-flash",
            "models/gemini-2.5-flash-preview-tts",
            "models/gemini-2.5-pro-preview-tts",
            "models/gemini-3.8-flash-tts",
            "models/gemini-3.8-flash-lite-tts",
        )
        assertEquals("gemini-3.8-flash-lite-tts", GeminiModels.pickSpeech(ids))
        assertEquals("gemini-3.8-flash-tts", GeminiModels.pickSpeech(ids.dropLast(1)))
        assertEquals("gemini-2.5-flash-preview-tts", GeminiModels.pickSpeech(ids.dropLast(2)))
        assertEquals("gemini-3-flash-tts", GeminiModels.pickSpeech(listOf("models/gemini-2.5-pro-preview-tts", "models/gemini-3-flash-tts")))
    }

    @Test
    fun wavHeaderIsStrippedBeforeRawPcmPlayback() {
        val header = ByteArray(44)
        "RIFF".toByteArray().copyInto(header, 0)
        "WAVE".toByteArray().copyInto(header, 8)
        "fmt ".toByteArray().copyInto(header, 12)
        header[16] = 16 // fmt chunk size
        // 24000 Hz little-endian at offset 24
        header[24] = (24000 and 0xFF).toByte()
        header[25] = ((24000 shr 8) and 0xFF).toByte()
        "data".toByteArray().copyInto(header, 36)
        header[40] = 6 // data chunk size
        val pcm = byteArrayOf(10, 20, 30, 40, 50, 60)
        val (stripped, rate) = CloudVoice.stripWavHeader(header + pcm)
        assertArrayEquals(pcm, stripped)
        assertEquals(24000, rate)
        // Raw PCM passes through unchanged
        val (raw, rawRate) = CloudVoice.stripWavHeader(pcm)
        assertArrayEquals(pcm, raw)
        assertEquals(null, rawRate)
    }
}
