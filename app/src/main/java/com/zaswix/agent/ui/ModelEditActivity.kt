package com.zaswix.agent.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.core.widget.doAfterTextChanged
import com.zaswix.agent.ai.AiMode
import com.zaswix.agent.ai.Endpoints
import com.zaswix.agent.ai.LocalServerManager
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zaswix.agent.ApiKind
import com.zaswix.agent.ModelProfile
import com.zaswix.agent.PROVIDERS
import com.zaswix.agent.ProviderPreset
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.agent.AntigravityClient
import com.zaswix.agent.agent.Llm
import com.zaswix.agent.databinding.ActivityModelEditBinding

/** Add a new model, or edit/delete an existing one. */
class ModelEditActivity : AppCompatActivity() {

    private lateinit var ui: ActivityModelEditBinding
    private lateinit var settings: Settings
    private var existing: ModelProfile? = null
    private var preset: ProviderPreset = PROVIDERS.first()
    private val efforts = listOf("low", "medium", "high", "xhigh", "max")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityModelEditBinding.inflate(layoutInflater)
        setContentView(ui.root)
        ui.root.padForSystemBars()
        settings = Settings(this)
        existing = intent.getStringExtra(EXTRA_ID)?.let { id -> settings.profiles().firstOrNull { it.id == id } }

        ui.pageTitle.text = getString(if (existing == null) R.string.add_model else R.string.edit_model)
        ui.delete.visibility = if (existing == null) View.GONE else View.VISIBLE
        ui.back.setOnClickListener { finish() }
        ui.delete.setOnClickListener { confirmDelete() }
        ui.testButton.setOnClickListener { test() }
        ui.saveButton.setOnClickListener { save() }
        ui.agySetupButton.setOnClickListener { setupAntigravity() }
        ui.agySignInButton.setOnClickListener { signInAntigravity() }
        ui.agySignOutButton.setOnClickListener { signOutAntigravity() }

        PROVIDERS.forEach { ui.providerChips.addChoice(it.label.substringBefore(" ("), it.id) }
        efforts.forEach { ui.effortChips.addChoice(EFFORTS[it]?.let(::getString) ?: it.replaceFirstChar(Char::uppercase), it) }

        val start = existing
        if (start != null) {
            preset = start.preset
            ui.name.setText(start.name)
            ui.apiKey.setText(start.toConfig().apiKey)
            ui.model.setText(start.model)
            ui.baseUrl.setText(start.toConfig().baseUrl)
            ui.effortChips.select(start.effort)
            ui.primarySwitch.isChecked = settings.primaryId == start.id
        } else {
            applyPresetDefaults(preset, previous = null)
            ui.effortChips.select("medium")
            ui.primarySwitch.isChecked = settings.profiles().isEmpty()
        }
        ui.providerChips.select(preset.id)
        showFieldsFor(preset)

        var lastUrl = ui.baseUrl.text.toString()
        ui.baseUrl.doAfterTextChanged {
            val next = it.toString()
            if (!Endpoints.sameOrigin(lastUrl, next)) ui.apiKey.text?.clear()
            lastUrl = next
        }
        ui.providerChips.setOnCheckedStateChangeListener { _, _ ->
            val next = PROVIDERS.firstOrNull { it.id == ui.providerChips.selectedTag } ?: return@setOnCheckedStateChangeListener
            if (next == preset) return@setOnCheckedStateChangeListener
            ui.apiKey.text?.clear()
            applyPresetDefaults(next, previous = preset)
            preset = next
            showFieldsFor(next)
            ui.testResult.visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        if (preset.kind == ApiKind.ANTIGRAVITY) refreshAntigravityStatus()
    }

    /** Fill in the new provider's defaults, but keep anything the user typed themselves. */
    private fun applyPresetDefaults(next: ProviderPreset, previous: ProviderPreset?) {
        fun untouched(current: String, oldDefault: String?) = current.isBlank() || current == oldDefault
        if (untouched(ui.name.text.toString(), previous?.label?.substringBefore(" ("))) ui.name.setText(next.label.substringBefore(" ("))
        if (untouched(ui.model.text.toString(), previous?.defaultModel)) ui.model.setText(next.defaultModel)
        ui.baseUrl.setText(next.defaultBaseUrl)
    }

    private fun showFieldsFor(p: ProviderPreset) {
        val local = p.id in setOf("lmstudio", "ollama", "custom")
        val agy = p.kind == ApiKind.ANTIGRAVITY
        // Cloud providers have a fixed address, so only local/custom servers show it.
        ui.baseUrlLayout.visibility = if (local) View.VISIBLE else View.GONE
        ui.apiKeyLayout.visibility = if (!agy && (p.needsKey || p.id == "custom")) View.VISIBLE else View.GONE
        ui.apiKeyLayout.hint = getString(if (p.needsKey) R.string.api_key else R.string.api_key_optional)
        ui.effortSection.visibility = if (p.kind == ApiKind.ANTHROPIC) View.VISIBLE else View.GONE
        ui.antigravityPanel.visibility = if (agy) View.VISIBLE else View.GONE
        ui.providerHint.text = HINTS[p.id]?.let(::getString).orEmpty()
        if (agy) refreshAntigravityStatus()
    }

    private fun agyBaseUrl(): String =
        ui.baseUrl.text.toString().trim().ifBlank { preset.defaultBaseUrl }

    private fun refreshAntigravityStatus() {
        val url = agyBaseUrl()
        if (!Endpoints.allowed(ApiKind.ANTIGRAVITY, url)) return
        ui.agyStatus.setTextColor(color(R.color.text_dim))
        ui.agyStatus.setText(R.string.agy_status_checking)
        Thread {
            val client = AntigravityClient(url)
            val up = client.isHubUp()
            val auth = if (up) runCatching { client.authStatus() }.getOrNull() else null
            val display = if (auth?.hasValidAuth == true) runCatching { client.userDisplayName() }.getOrDefault("") else ""
            runOnUiThread {
                if (isFinishing || isDestroyed || preset.kind != ApiKind.ANTIGRAVITY) return@runOnUiThread
                when {
                    !up -> {
                        ui.agyStatus.setTextColor(color(R.color.danger))
                        ui.agyStatus.setText(R.string.agy_status_hub_stopped)
                        ui.agySetupButton.visibility = View.VISIBLE
                        ui.agySignInButton.isEnabled = false
                        ui.agySignOutButton.visibility = View.GONE
                    }
                    auth?.hasValidAuth == true -> {
                        ui.agyStatus.setTextColor(color(R.color.ok))
                        ui.agyStatus.text = if (display.isNotBlank()) getString(R.string.agy_status_signed_in, display)
                        else getString(R.string.agy_status_signed_in_generic)
                        ui.agySetupButton.visibility = View.GONE
                        ui.agySignInButton.visibility = View.GONE
                        ui.agySignOutButton.visibility = View.VISIBLE
                    }
                    else -> {
                        ui.agyStatus.setTextColor(color(R.color.text_dim))
                        ui.agyStatus.setText(R.string.agy_status_signed_out)
                        ui.agySetupButton.visibility = View.GONE
                        ui.agySignInButton.visibility = View.VISIBLE
                        ui.agySignInButton.isEnabled = true
                        ui.agySignOutButton.visibility = View.GONE
                    }
                }
            }
        }.start()
    }

    private fun setupAntigravity() {
        val url = agyBaseUrl()
        val manager = LocalServerManager(this, settings)
        ui.agySetupButton.isEnabled = false
        ui.agyStatus.setTextColor(color(R.color.text_dim))
        ui.agyStatus.setText(R.string.agy_status_checking)
        Thread {
            val started = manager.requestStartScript(LocalServerManager.ANTIGRAVITY_SCRIPT_PATH, requireAutoStart = false)
            if (started == LocalServerManager.StartResult.NO_TERMUX || started == LocalServerManager.StartResult.NO_PERMISSION) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    ui.agySetupButton.isEnabled = true
                    ui.agyStatus.setTextColor(color(R.color.danger))
                    ui.agyStatus.setText(R.string.agy_termux_missing)
                }
                return@Thread
            }
            val client = AntigravityClient(url)
            var up = false
            val deadline = System.currentTimeMillis() + 4_000L
            while (System.currentTimeMillis() < deadline) {
                if (client.isHubUp()) { up = true; break }
                try { Thread.sleep(400) } catch (_: InterruptedException) { break }
            }
            val installResult = if (!up) manager.requestInstallAntigravity() else null
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ui.agySetupButton.isEnabled = true
                if (up) {
                    refreshAntigravityStatus()
                } else {
                    ui.agyStatus.setTextColor(
                        color(if (installResult == LocalServerManager.StartResult.SENT) R.color.ok else R.color.danger),
                    )
                    ui.agyStatus.setText(
                        if (installResult == LocalServerManager.StartResult.SENT) R.string.agy_termux_started
                        else R.string.agy_termux_missing,
                    )
                }
            }
        }.start()
    }

    private fun signInAntigravity() {
        val url = agyBaseUrl()
        if (!Endpoints.allowed(ApiKind.ANTIGRAVITY, url)) return
        ui.agySignInButton.isEnabled = false
        ui.agyStatus.setTextColor(color(R.color.text_dim))
        ui.agyStatus.setText(R.string.agy_signing_in)
        Thread {
            val client = AntigravityClient(url)
            val result = runCatching { client.login() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ui.agySignInButton.isEnabled = true
                result.onSuccess { auth ->
                    auth.verificationUrl?.takeIf { it.startsWith("https://") }?.let { oauthUrl ->
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(oauthUrl))) }
                    }
                    if (auth.hasValidAuth && existing == null) ui.primarySwitch.isChecked = true
                    refreshAntigravityStatus()
                }.onFailure {
                    ui.agyStatus.setTextColor(color(R.color.danger))
                    ui.agyStatus.text = "✗ ${it.message?.take(200) ?: it.javaClass.simpleName}"
                }
            }
        }.start()
    }

    private fun signOutAntigravity() {
        val url = agyBaseUrl()
        if (!Endpoints.allowed(ApiKind.ANTIGRAVITY, url)) return
        Thread {
            runCatching { AntigravityClient(url).logout() }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) refreshAntigravityStatus()
            }
        }.start()
    }

    private fun current(): ModelProfile? {
        ui.apiKeyLayout.error = null
        ui.name.error = null
        val url = if (preset.needsKey || preset.kind == ApiKind.ANTIGRAVITY) preset.defaultBaseUrl else ui.baseUrl.text.toString().trim().ifBlank { preset.defaultBaseUrl }
        if (!Endpoints.allowed(preset.kind, url)) {
            ui.baseUrlLayout.error = "Use an HTTPS address with a trusted certificate."
            return null
        }
        ui.baseUrlLayout.error = null
        val key = if (preset.needsKey || preset.id == "custom") ui.apiKey.text.toString().trim() else ""
        // Leave model empty or "auto" to pick a working model automatically from the provider's API.
        val model = ui.model.text.toString().trim().ifBlank { com.zaswix.agent.ai.ProviderModels.AUTO }
        if (preset.needsKey && key.isBlank()) { ui.apiKeyLayout.error = getString(R.string.paste_api_key); return null }
        if (model.isBlank()) { ui.model.error = getString(R.string.enter_model_id); return null }
        return ModelProfile(
            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
            name = ui.name.text.toString().trim().ifBlank { preset.label.substringBefore(" (") },
            providerId = preset.id,
            baseUrl = url,
            apiKey = key,
            model = model,
            effort = ui.effortChips.selectedTag ?: "medium",
        )
    }

    private fun test() {
        if (settings.aiMode == AiMode.OFFLINE) {
            ui.testResult.visibility = View.VISIBLE
            ui.testResult.setTextColor(color(R.color.danger))
            ui.testResult.setText(R.string.mode_offline_hint)
            return
        }
        val profile = current() ?: return
        ui.testButton.isEnabled = false
        ui.testButton.setText(R.string.testing)
        ui.testResult.visibility = View.GONE
        Thread {
            val result = runCatching { Llm.test(profile.toConfig()) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ui.testButton.isEnabled = true
                ui.testButton.setText(R.string.test_connection)
                ui.testResult.visibility = View.VISIBLE
                result.onSuccess {
                    ui.testResult.setTextColor(color(R.color.ok))
                    ui.testResult.text = getString(R.string.test_ok, profile.name, it.take(100))
                }.onFailure {
                    ui.testResult.setTextColor(color(R.color.danger))
                    ui.testResult.text = "✗ ${it.message?.take(300) ?: it.javaClass.simpleName}"
                }
            }
        }.start()
    }

    private fun save() {
        val profile = current() ?: return
        settings.saveProfile(profile)
        if (ui.primarySwitch.isChecked) settings.primaryId = profile.id
        finish()
    }

    private fun confirmDelete() {
        val profile = existing ?: return
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.delete_model_title, profile.name))
            .setMessage(R.string.delete_model_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete) { _, _ ->
                settings.deleteProfile(profile.id)
                finish()
            }
            .show()
    }

    companion object {
        const val EXTRA_ID = "id"
        private val EFFORTS = mapOf(
            "low" to R.string.effort_low, "medium" to R.string.effort_medium, "high" to R.string.effort_high,
            "xhigh" to R.string.effort_xhigh, "max" to R.string.effort_max,
        )
        private val HINTS = mapOf(
            "antigravity" to R.string.help_antigravity,
            "anthropic" to R.string.help_anthropic,
            "openai" to R.string.help_openai,
            "lmstudio" to R.string.help_lmstudio,
            "ollama" to R.string.help_ollama,
            "openrouter" to R.string.help_openrouter,
            "gemini" to R.string.help_gemini,
            "groq" to R.string.help_groq,
            "custom" to R.string.help_custom,
        )
    }
}
