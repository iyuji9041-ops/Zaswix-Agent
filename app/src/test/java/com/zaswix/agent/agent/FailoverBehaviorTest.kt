package com.zaswix.agent.agent

import com.zaswix.agent.PROVIDERS
import com.zaswix.agent.ProviderConfig
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FailoverBehaviorTest {
    private val server = MockWebServer()
    private val asked = CopyOnWriteArrayList<String>()
    private var handler: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(500) }

    @Before
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
        server.start()
    }

    @After
    fun stop() = server.shutdown()

    @Test
    fun geminiSkipsMoreThanThreeZeroQuotaModelsToFindAWorkingOne() {
        val zeroQuota = """{"error":{"code":429,"message":"Quota exceeded, limit: 0","status":"RESOURCE_EXHAUSTED","details":[{"quotaId":"GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}}"""
        handler = { req ->
            if (req.method == "GET") {
                MockResponse().setBody(
                    """{"models":[
                        {"name":"models/gemini-4-hydrogen","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-3.8-flash","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-3.5-flash-lite","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-2.5-flash-lite","supportedGenerationMethods":["generateContent"]}
                    ]}"""
                )
            } else {
                val model = JSONObject(req.body.readUtf8()).getString("model")
                asked += model
                if (model == "gemini-2.5-flash-lite") {
                    MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"Worked on $model"},"finish_reason":"stop"}]}""")
                } else {
                    MockResponse().setResponseCode(429).setBody(zeroQuota)
                }
            }
        }
        val cfg = ProviderConfig(PROVIDERS.first { it.id == "gemini" }, server.url("/v1beta/openai").toString().trimEnd('/'), "key-zero-quota-test", "auto", "")
        val reply = OpenAiCompatibleSession(cfg, "sys", emptyList()).send("hi", emptyList()).text
        assertEquals("Worked on gemini-2.5-flash-lite", reply)
        assertEquals(5, asked.size)
        // Next request jumps straight to the working model without re-hitting zero-quota ones.
        asked.clear()
        val reply2 = OpenAiCompatibleSession(cfg, "sys", emptyList()).send("hi again", emptyList()).text
        assertEquals("Worked on gemini-2.5-flash-lite", reply2)
        assertEquals(listOf("gemini-2.5-flash-lite"), asked.toList())
    }

    @Test
    fun hasFallbackThrowsRateLimitedImmediatelyWithoutSleeping() {
        handler = { req ->
            if (req.method == "GET") {
                MockResponse().setBody("""{"data":[{"id":"llama-3.3-70b-versatile"}]}""")
            } else {
                asked += JSONObject(req.body.readUtf8()).getString("model")
                MockResponse().setResponseCode(429).setHeader("Retry-After", "12").setBody("""{"error":{"message":"Rate limit reached"}}""")
            }
        }
        val cfg = ProviderConfig(PROVIDERS.first { it.id == "groq" }, server.url("/openai/v1").toString().trimEnd('/'), "key-groq-fast", "llama-3.3-70b-versatile", "")
        val session = OpenAiCompatibleSession(cfg, "sys", emptyList()).apply { setHasFallback(true) }
        val startMs = System.currentTimeMillis()
        try {
            session.send("hi", emptyList())
            fail("expected RateLimited")
        } catch (_: RateLimited) {
            val elapsed = System.currentTimeMillis() - startMs
            assertTrue("Expected immediate failover without sleeping 12s, took ${elapsed}ms", elapsed < 3_000L)
        }
    }

    @Test
    fun groqAutoPicksWorkingModelAndSwitchesOnDecommissioned400() {
        handler = { req ->
            if (req.method == "GET" && req.path?.endsWith("/models") == true) {
                MockResponse().setBody(
                    """{"data":[
                        {"id":"whisper-large-v3"},
                        {"id":"llama-3.3-70b-versatile"},
                        {"id":"llama-3.1-8b-instant"}
                    ]}"""
                )
            } else {
                val model = JSONObject(req.body.readUtf8()).getString("model")
                asked += model
                if (model == "llama-3.3-70b-versatile") {
                    MockResponse().setResponseCode(400).setBody("""{"error":{"message":"The model `llama-3.3-70b-versatile` has been decommissioned"}}""")
                } else {
                    MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"Hi from $model"},"finish_reason":"stop"}]}""")
                }
            }
        }
        val cfg = ProviderConfig(PROVIDERS.first { it.id == "groq" }, server.url("/openai/v1").toString().trimEnd('/'), "key-groq-auto", "auto", "")
        val reply = OpenAiCompatibleSession(cfg, "sys", emptyList()).send("hello", emptyList()).text
        assertEquals("Hi from llama-3.1-8b-instant", reply)
        assertEquals(listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant"), asked.toList())
    }

    @Test
    fun openAiAutoPicksModelFromApiAndHandles429Switch() {
        handler = { req ->
            if (req.method == "GET" && req.path?.endsWith("/models") == true) {
                MockResponse().setBody(
                    """{"data":[
                        {"id":"text-embedding-3-small"},
                        {"id":"gpt-4.1"},
                        {"id":"gpt-4o-mini"}
                    ]}"""
                )
            } else {
                val model = JSONObject(req.body.readUtf8()).getString("model")
                asked += model
                if (model == "gpt-4.1") {
                    MockResponse().setResponseCode(429).setBody("""{"error":{"message":"quota exceeded"}}""")
                } else {
                    MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"Reply from $model"},"finish_reason":"stop"}]}""")
                }
            }
        }
        val cfg = ProviderConfig(PROVIDERS.first { it.id == "openai" }, server.url("/v1").toString().trimEnd('/'), "key-openai-auto", "auto", "")
        val reply = OpenAiCompatibleSession(cfg, "sys", emptyList()).send("hello", emptyList()).text
        assertEquals("Reply from gpt-4o-mini", reply)
    }

    @Test
    fun gemini503OverloadedSwitchesToAnotherModel() {
        handler = { req ->
            if (req.method == "GET") {
                MockResponse().setBody(
                    """{"models":[
                        {"name":"models/gemini-2.5-flash","supportedGenerationMethods":["generateContent"]},
                        {"name":"models/gemini-2.5-pro","supportedGenerationMethods":["generateContent"]}
                    ]}"""
                )
            } else {
                val model = JSONObject(req.body.readUtf8()).getString("model")
                asked += model
                if (model == "gemini-2.5-flash") {
                    MockResponse().setResponseCode(503).setBody("""{"error":{"code":503,"message":"The model is overloaded."}}""")
                } else {
                    MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":"OK from $model"},"finish_reason":"stop"}]}""")
                }
            }
        }
        val cfg = ProviderConfig(PROVIDERS.first { it.id == "gemini" }, server.url("/v1beta/openai").toString().trimEnd('/'), "key-503-test", "auto", "")
        val reply = OpenAiCompatibleSession(cfg, "sys", emptyList()).send("hi", emptyList()).text
        assertEquals("OK from gemini-2.5-pro", reply)
    }
}
