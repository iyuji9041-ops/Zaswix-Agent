package com.zaswix.agent.voice

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LiveToolsDispatcherTest {

    @Test fun toolsPayloadContainsCorePhoneActionsAndScreenVision() {
        val payload = LiveToolsDispatcher.buildToolsPayload()
        assertEquals(1, payload.length())
        val decls = payload.getJSONObject(0).getJSONArray("functionDeclarations")
        val names = (0 until decls.length()).map { decls.getJSONObject(it).getString("name") }.toSet()
        assertTrue(
            names.containsAll(
                listOf("look_at_screen", "open_app", "tap_element", "tap_text", "tap_point", "type_text", "scroll", "press_key"),
            ),
        )
    }

    @Test fun normToPixelsClampsCoordinatesProperly() {
        val (x, y) = LiveToolsDispatcher.normToPixels(500.0, 250.0, 1080, 2400)
        assertEquals(540f, x, 0.5f)
        assertEquals(600f, y, 0.5f)
        val (cx, cy) = LiveToolsDispatcher.normToPixels(1500.0, -50.0, 1080, 2400)
        assertEquals(1080f, cx, 0.5f)
        assertEquals(0f, cy, 0.5f)
    }

    @Test fun returnsClearMessageWhenAccessibilityServiceIsOff() {
        val ctx = RuntimeEnvironment.getApplication()
        val dispatcher = LiveToolsDispatcher(ctx)
        val out = dispatcher.execute("open_app", org.json.JSONObject().put("name", "YouTube"))
        assertTrue("Expected Accessibility OFF guidance, got: $out", out.contains("Accessibility", ignoreCase = true))
    }

    @Test fun handlesToolCallParsingAndSetupTools() {
        var received: List<GeminiLiveClient.ToolCall> = emptyList()
        val client = GeminiLiveClient(
            apiKey = "test",
            toolsPayload = LiveToolsDispatcher.buildToolsPayload(),
            listener = object : GeminiLiveClient.Listener {
                override fun onToolCall(calls: List<GeminiLiveClient.ToolCall>) { received = calls }
            },
        )
        val setup = GeminiLiveClient.buildSetupJson(
            "gemini-3.8-live",
            "Charon",
            "hi",
            toolsPayload = LiveToolsDispatcher.buildToolsPayload(),
        ).getJSONObject("setup")
        assertTrue(setup.has("tools"))
        assertTrue(setup.getJSONArray("tools").length() == 1)

        client.handleServerJson("""{"toolCall":{"functionCalls":[{"id":"c1","name":"open_app","args":{"name":"YouTube"}}]}}""")
        assertEquals(1, received.size)
        assertEquals("c1", received[0].id)
        assertEquals("open_app", received[0].name)
        assertEquals("YouTube", received[0].args.getString("name"))
    }
}
