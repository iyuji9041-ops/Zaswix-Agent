package com.zaswix.agent.ai

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.zaswix.agent.ApiKind
import com.zaswix.agent.ModelProfile
import com.zaswix.agent.PROVIDERS
import com.zaswix.agent.Settings
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AntigravityRoutingTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val settings = Settings(app)

    @Before fun reset() {
        app.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        settings.embeddedRuntimeEnabled = false
    }

    @Test fun antigravityPresetExistsWithoutKeyRequirement() {
        val preset = PROVIDERS.firstOrNull { it.id == "antigravity" }
        assertNotNull(preset)
        assertEquals(ApiKind.ANTIGRAVITY, preset!!.kind)
        assertEquals("http://localhost:1235", preset.defaultBaseUrl)
        assertFalse(preset.needsKey)
    }

    @Test fun loopbackHttpAllowedOnlyForAntigravity() {
        assertTrue(Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://localhost:1235"))
        assertTrue(Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://127.0.0.1:1235"))
        assertFalse(Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://example.com:1235"))
        assertFalse(Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://localhost:1235?x=1"))
        assertFalse(Endpoints.allowed(ApiKind.ANTIGRAVITY, "http://user:pass@localhost:1235"))
        assertFalse(Endpoints.allowed(ApiKind.OPENAI_COMPATIBLE, "http://localhost:1235"))
        assertFalse(Endpoints.secure("http://localhost:1235"))
    }

    @Test fun offlineModeExcludesAntigravityProfile() {
        settings.saveProfile(
            ModelProfile(
                name = "Antigravity",
                providerId = "antigravity",
                baseUrl = "http://localhost:1235",
                apiKey = "",
                model = "auto",
            )
        )
        settings.aiMode = AiMode.OFFLINE
        val router = AiRouter(app, settings, LocalServerManager(app, settings), { null })
        assertTrue(router.plan("hello", TaskKind.CHAT).isEmpty())
        assertTrue(router.hasCloudModel())
    }

    @Test fun deepSeekPresetAndAntigravityEffortPreserved() {
        val deepseek = PROVIDERS.firstOrNull { it.id == "deepseek" }
        assertNotNull(deepseek)
        assertEquals("https://api.deepseek.com/v1", deepseek!!.defaultBaseUrl)
        assertTrue(deepseek.needsKey)
        assertTrue(Endpoints.allowed(deepseek.kind, deepseek.defaultBaseUrl))

        val agyProfile = ModelProfile(
            name = "Antigravity",
            providerId = "antigravity",
            baseUrl = "http://localhost:1235",
            apiKey = "",
            model = "auto",
            effort = "high",
        )
        assertEquals("high", agyProfile.toConfig().effort)
        assertEquals("deepseek-chat", ProviderModels.pick("deepseek", listOf("deepseek-reasoner", "deepseek-chat")))
    }
}
