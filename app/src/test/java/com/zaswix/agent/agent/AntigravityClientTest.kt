package com.zaswix.agent.agent

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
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
    @Volatile private var lastCsrf: String? = null
    @Volatile private var lastPath: String? = null
    @Volatile private var lastBody: String? = null

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                lastPath = path
                lastCsrf = request.getHeader("x-codeium-csrf-token")
                lastBody = request.body.readUtf8()

                return when (path) {
                    "/" -> MockResponse()
                        .setResponseCode(200)
                        .addHeader("x-codeium-csrf-token", "test-csrf-123")
                        .setBody("<html>ok</html>")
                    "/exa.language_server_pb.LanguageServerService/GetAuthStatus" ->
                        jsonResponse("""{"authResult":{"hasValidAuth":true,"uiMessage":"Signed in"}}""")
                    "/exa.language_server_pb.LanguageServerService/Login" ->
                        jsonResponse("""{"authResult":{"hasValidAuth":false,"verificationRequired":{"verificationUrl":"https://accounts.google.com/o/oauth2/auth?x=1"}}}""")
                    "/exa.language_server_pb.LanguageServerService/GetUserStatus" ->
                        jsonResponse("""{"userStatus":{"name":"Santosh","email":"s@example.com"}}""")
                    "/exa.language_server_pb.LanguageServerService/AuthLogout" ->
                        jsonResponse("{}")
                    "/exa.language_server_pb.LanguageServerService/StartCascade" ->
                        jsonResponse("""{"cascadeId":"cas-42"}""")
                    "/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage" ->
                        jsonResponse("{}")
                    "/exa.language_server_pb.LanguageServerService/GetCascadeTrajectorySteps" ->
                        jsonResponse("""{"steps":[{"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"response":"Aaj dhoop rahegi."}}]}""")
                    "/exa.language_server_pb.LanguageServerService/CancelCascadeInvocation" ->
                        jsonResponse("{}")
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

    @Test fun extractsCsrfFromHeaderJsonAndHtml() {
        assertEquals("hdr", AntigravityClient.extractCsrf("hdr", ""))
        assertEquals("jsn", AntigravityClient.extractCsrf(null, """{"csrfToken":"jsn"}"""))
        assertEquals("htm", AntigravityClient.extractCsrf(null, """<meta name="csrf-token" content="htm">"""))
        assertNull(AntigravityClient.extractCsrf(null, "nothing here"))
    }

    @Test fun extractsOAuthAndVerificationUrlsSafely() {
        val auth = JSONObject("""{"verificationRequired":{"verificationUrl":"https://accounts.google.com/o/oauth2/auth?client=1"}}""")
        assertEquals("https://accounts.google.com/o/oauth2/auth?client=1", AntigravityClient.extractLoginUrl(auth))

        val ineligible = JSONObject("""{"ineligible":{"verificationUrl":"https://accounts.google.com/verify"}}""")
        assertEquals("https://accounts.google.com/verify", AntigravityClient.extractLoginUrl(ineligible))

        val unsafe = JSONObject("""{"verificationRequired":{"verificationUrl":"http://evil.example/login"}}""")
        assertNull(AntigravityClient.extractLoginUrl(unsafe))

        assertEquals(
            "https://accounts.google.com/o/oauth2/v2/auth?scope=openid",
            AntigravityClient.extractOAuthUrl("Open https://accounts.google.com/o/oauth2/v2/auth?scope=openid to sign in"),
        )
        assertNull(AntigravityClient.extractOAuthUrl("Visit https://example.com/foo"))
    }

    @Test fun sendsCsrfAndParsesAuthAndCascadeEndpoints() {
        val client = AntigravityClient(baseUrl)
        assertTrue(client.isHubUp())
        assertEquals("test-csrf-123", client.fetchCsrfToken())

        val auth = client.authStatus()
        assertTrue(auth.hasValidAuth)
        assertEquals("test-csrf-123", lastCsrf)

        val login = client.login()
        assertFalse(login.hasValidAuth)
        assertEquals("https://accounts.google.com/o/oauth2/auth?x=1", login.verificationUrl)

        assertEquals("Santosh", client.userDisplayName())
        assertEquals("cas-42", client.startCascade())

        client.sendMessage("cas-42", "hello")
        assertTrue(lastBody!!.contains("\"cascadeId\":\"cas-42\""))
        assertTrue(lastBody!!.contains("\"text\":\"hello\""))

        val steps = client.trajectorySteps("cas-42", 0)
        assertEquals(1, steps.length())
        assertEquals("Aaj dhoop rahegi.", steps.getJSONObject(0).getJSONObject("plannerResponse").getString("response"))

        client.cancelCascade("cas-42")
        assertTrue(lastPath!!.endsWith("/CancelCascadeInvocation"))
        client.logout()
        assertTrue(lastPath!!.endsWith("/AuthLogout"))
    }
}
