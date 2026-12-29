package com.zaswix.agent.agent

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AntigravityClientTest {
    private val server = MockWebServer()
    private lateinit var baseUrl: String
    @Volatile private var lastPath: String? = null
    @Volatile private var lastBody: String? = null

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                lastPath = path
                lastBody = request.body.readUtf8()

                return when (path) {
                    "/health" -> jsonResponse("""{"ok":true,"engine":"agy-bridge","agyFound":true}""")
                    "/auth/status" -> jsonResponse("""{"hasValidAuth":true,"uiMessage":"Signed in with Google"}""")
                    "/auth/logout" -> jsonResponse("""{"ok":true}""")
                    "/cancel" -> jsonResponse("""{"cancelled":true}""")
                    "/chat" -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("Content-Type", "application/x-ndjson")
                        .setBody(
                            listOf(
                                "ERROR: logging before google.Init: noise",
                                """{"event":"init","conversation_id":"conv-123"}""",
                                """{"event":"step_update","step_update":{"conversation_id":"conv-123","step_index":1,"state":"ACTIVE","step_type":"agent_response","text_delta":"Aaj "}}""",
                                """{"event":"step_update","step_update":{"conversation_id":"conv-123","step_index":1,"state":"DONE","step_type":"agent_response","text_delta":"dhoop hai."}}""",
                                """{"event":"result","result":{"conversation_id":"conv-123","status":"SUCCESS","response":"Aaj dhoop hai.\n"}}""",
                            ).joinToString("\n") + "\n",
                        )
                    else -> MockResponse().setResponseCode(404).setBody("{}")
                }
            }
        }
        server.start()
        baseUrl = server.url("/").toString().trimEnd('/')
    }

    private fun jsonResponse(body: String) = MockResponse()
        .setResponseCode(200)
        .addHeader("Content-Type", "application/json")
        .setBody(body)

    @After fun tearDown() {
        server.shutdown()
    }

    @Test fun checksHealthAuthStreamingChatCancelAndLogout() {
        val client = AntigravityClient(baseUrl)
        assertTrue(client.isHubUp())

        val auth = client.authStatus()
        assertTrue(auth.hasValidAuth)

        val deltas = mutableListOf<String>()
        val res = client.chat("req-1", "Mausam batao", null, "auto", { false }) { deltas += it }
        assertEquals("conv-123", res.conversationId)
        assertEquals("Aaj dhoop hai.", res.text)
        assertEquals("SUCCESS", res.status)
        assertEquals(listOf("Aaj ", "dhoop hai."), deltas)
        assertTrue(lastBody!!.contains("\"prompt\":\"Mausam batao\""))

        client.cancel("req-1")
        assertEquals("/cancel", lastPath)
        assertTrue(lastBody!!.contains("\"requestId\":\"req-1\""))

        client.logout()
        assertEquals("/auth/logout", lastPath)
    }

    @Test fun rejectsNonBridgeHealthResponse() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(200).setBody("<html>Antigravity</html>")
        }
        val client = AntigravityClient(baseUrl)
        assertFalse(client.isHubUp())
    }
}
