package com.zaswix.agent.agent

import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

class AntigravityClientTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private var lastCsrf: String? = null
    private var lastPath: String? = null
    private var lastBody: String? = null

    @Before fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        baseUrl = "http://localhost:$port"

        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            lastPath = path
            lastCsrf = ex.requestHeaders.getFirst("x-codeium-csrf-token")
            lastBody = ex.requestBody.bufferedReader().readText()

            val (code, body) = when (path) {
                "/" -> {
                    ex.responseHeaders.add("x-codeium-csrf-token", "test-csrf-123")
                    200 to "<html>ok</html>"
                }
                "/exa.language_server_pb.LanguageServerService/GetAuthStatus" ->
                    200 to """{"authResult":{"hasValidAuth":true,"uiMessage":"Signed in"}}"""
                "/exa.language_server_pb.LanguageServerService/Login" ->
                    200 to """{"authResult":{"hasValidAuth":false,"verificationRequired":{"verificationUrl":"https://accounts.google.com/o/oauth2/auth?x=1"}}}"""
                "/exa.language_server_pb.LanguageServerService/GetUserStatus" ->
                    200 to """{"userStatus":{"name":"Santosh","email":"s@example.com"}}"""
                "/exa.language_server_pb.LanguageServerService/AuthLogout" ->
                    200 to "{}"
                "/exa.language_server_pb.LanguageServerService/StartCascade" ->
                    200 to """{"cascadeId":"cas-42"}"""
                "/exa.language_server_pb.LanguageServerService/SendUserCascadeMessage" ->
                    200 to "{}"
                "/exa.language_server_pb.LanguageServerService/GetCascadeTrajectorySteps" ->
                    200 to """{"steps":[{"type":"CORTEX_STEP_TYPE_PLANNER_RESPONSE","status":"CORTEX_STEP_STATUS_DONE","plannerResponse":{"response":"Aaj dhoop rahegi."}}]}"""
                "/exa.language_server_pb.LanguageServerService/CancelCascadeInvocation" ->
                    200 to "{}"
                else -> 404 to "{}"
            }
            val bytes = body.toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @After fun tearDown() {
        server.stop(0)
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
