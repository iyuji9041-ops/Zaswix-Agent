package com.zaswix.agent.ui

import android.Manifest
import android.app.Application
import android.content.Context
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.service.JarvisService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomeSendSafetyTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        app.getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit().clear().commit()
        JarvisService.resetForTest()
        Settings(app).onboarded = true
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun sendingChatCommandFromHomeStaysInApp() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val input = activity.findViewById<EditText>(R.id.commandInput)
                input.setText("what is the capital of India")
                activity.findViewById<android.view.View>(R.id.sendButton).performClick()
                ShadowLooper.idleMainLooper()
                assertEquals("", input.text.toString())
                assertFalse("Sending a chat question must not minimize the app", activity.isFinishing)
                assertTrue(HomeFragment.shouldMoveToBack("open youtube", hasAccessibility = true))
                assertFalse(HomeFragment.shouldMoveToBack("what is the capital of India", hasAccessibility = true))
                assertFalse(HomeFragment.shouldMoveToBack("open youtube", hasAccessibility = false))
            }
        }
    }
}
