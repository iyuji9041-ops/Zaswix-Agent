package com.zaswix.agent.voice

import android.util.Base64
import com.zaswix.agent.ai.GeminiModels
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class GeminiLiveClientTest {

    @Test fun setupJsonOmitsThinkingConfigByDefaultAndUsesCharon() {
        val json = GeminiLiveClient.buildSetupJson("gemini-3.8-live", "", "Hi")
        val setup = json.getJSONObject("setup")
        assertEquals("models/gemini-3.8-live", setup.getString("model"))
        val gen = setup.getJSONObject("generationConfig")
        assertEquals("AUDIO", gen.getJSONArray("responseModalities").getString(0))
        assertFalse("thinkingConfig should be omitted by default to prevent WS 1007", gen.has("thinkingConfig"))
        assertEquals(
            "Charon",
            gen.getJSONObject("speechConfig")
                .getJSONObject("voiceConfig")
                .getJSONObject("prebuiltVoiceConfig")
                .getString("voiceName"),
        )
    }

    @Test fun setupJsonIncludesUppercaseThinkingLevelWhenRequested() {
        val json = GeminiLiveClient.buildSetupJson("gemini-3.8-live", "Puck", "Hi", includeThinkingConfig = true)
        val gen = json.getJSONObject("setup").getJSONObject("generationConfig")
        assertEquals("MINIMAL", gen.getJSONObject("thinkingConfig").getString("thinkingLevel"))
    }

    @Test fun pickLivePrefersGemini38LiveOverLegacyAndSkipsTranslate() {
        val picked = GeminiModels.pickLive(
            listOf(
                "models/gemini-4-live-translate",
                "models/gemini-transcribe-live-1",
                "models/gemini-live-duplex-1",
                "models/gemini-4-live",
                "models/gemini-live-1",
                "models/gemini-3.8-live",
            ),
        )
        assertEquals("gemini-3.8-live", picked)
    }

    @Test fun setupCompleteTriggersOnConnectedAndErrorsAreSurfaced() {
        var connectedModel = ""
        var errMsg = ""
        val client = GeminiLiveClient(
            apiKey = "test-key",
            listener = object : GeminiLiveClient.Listener {
                override fun onConnected(model: String) { connectedModel = model }
                override fun onError(message: String, code: Int?) { errMsg = message }
            },
        )
        client.handleServerJson("""{"setupComplete":{}}""")
        assertEquals("gemini-3.8-live", connectedModel)

        client.handleServerJson("""{"error":{"code":429,"message":"quota exceeded"}}""")
        assertTrue(errMsg.contains("quota exceeded"))
    }

    @Test fun handlesTinyLeadingZeroChunkAndBargeInInterruption() {
        val chunks = mutableListOf<ByteArray>()
        var interrupted = false
        var modelText = ""
        val client = GeminiLiveClient(
            apiKey = "test-key",
            listener = object : GeminiLiveClient.Listener {
                override fun onAudioChunk(pcm24k: ByteArray) { chunks += pcm24k }
                override fun onInterrupted() { interrupted = true }
                override fun onModelTranscript(text: String) { modelText = text }
            },
        )
        val zeroB64 = Base64.encodeToString(byteArrayOf(0, 0), Base64.NO_WRAP)
        val realB64 = Base64.encodeToString(byteArrayOf(12, 34, 56, 78, 90, 11), Base64.NO_WRAP)
        client.handleServerJson("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"$zeroB64"}}]}}}""")
        assertTrue("Leading zero chunk should be ignored", chunks.isEmpty())

        client.handleServerJson("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"data":"$realB64"}}]},"outputTranscription":{"text":"Hello there"}}}""")
        assertEquals(1, chunks.size)
        assertEquals("Hello there", modelText)

        client.handleServerJson("""{"serverContent":{"interrupted":true}}""")
        assertTrue(interrupted)
    }
}
