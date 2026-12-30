package com.zaswix.agent.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zaswix.agent.ApiKind
import com.zaswix.agent.ModelProfile
import com.zaswix.agent.PROVIDERS
import com.zaswix.agent.ProviderPreset
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.agent.EmbeddedAgyRuntime
import com.zaswix.agent.agent.Llm
import com.zaswix.agent.ai.AiMode
import com.zaswix.agent.ai.Endpoints
import com.zaswix.agent.databinding.ActivityModelEditBinding

/** Add a new model, or edit/delete an existing one. */
class ModelEditActivity : AppCompatActivity() {

    private lateinit var ui: ActivityModelEditBinding
    private lateinit var settings: Settings
    private val agy by lazy { EmbeddedAgyRuntime.get(this) }
    private var existing: ModelProfile? = null
    private var preset: ProviderPreset = PROVIDERS.first()
    private val efforts = listOf("low", "medium", "high", "xhigh", "max")
    @Volatile private var signingIn = false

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
        ui.agySetupButton.setOnClickListener { installAntigravity() }
        ui.agySignInButton.setOnClickListener { signInAntigravity() }
        ui.agyCancelButton.setOnClickListener { cancelAntigravityAction() }
        ui.agyPickModelButton.setOnClickListener { pickAntigravityModel() }
        ui.pickModelButton.setOnClickListener { pickProviderModel() }
        ui.agyUsageButton.setOnClickListener { checkAntigravityUsage() }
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
            ui.effortChips.select(if (preset.kind == ApiKind.ANTIGRAVITY) "low" else "medium")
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
        if (preset.kind == ApiKind.ANTIGRAVITY && !agy.isInstalling() && !signingIn) {
            refreshAntigravityStatus()
        }
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) agy.cancelLogin()
        super.onDestroy()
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
        val agySelected = p.kind == ApiKind.ANTIGRAVITY
        // Cloud providers have a fixed address, so only local/custom servers show it.
        ui.baseUrlLayout.visibility = if (local) View.VISIBLE else View.GONE
        ui.apiKeyLayout.visibility = if (!agySelected && (p.needsKey || p.id == "custom")) View.VISIBLE else View.GONE
        ui.apiKeyLayout.hint = getString(if (p.needsKey) R.string.api_key else R.string.api_key_optional)
        ui.effortSection.visibility = if (p.kind == ApiKind.ANTHROPIC || agySelected) View.VISIBLE else View.GONE
        ui.antigravityPanel.visibility = if (agySelected) View.VISIBLE else View.GONE
        ui.pickModelButton.visibility = if (agySelected) View.GONE else View.VISIBLE
        ui.providerHint.text = HINTS[p.id]?.let(::getString).orEmpty()
        if (agySelected) refreshAntigravityStatus()
    }

    private fun hideSignedInAgyExtras() {
        ui.agyPickModelButton.visibility = View.GONE
        ui.agyUsageButton.visibility = View.GONE
        ui.agyUsageText.visibility = View.GONE
    }

    private fun refreshAntigravityStatus(forceRefresh: Boolean = false) {
        if (!agy.isSupported()) {
            ui.agyStatus.setTextColor(color(R.color.danger))
            ui.agyStatus.setText(R.string.agy_status_unsupported)
            ui.agyProgress.visibility = View.GONE
            ui.agySetupButton.visibility = View.GONE
            ui.agySignInButton.visibility = View.GONE
            ui.agyCancelButton.visibility = View.GONE
            ui.agySignOutButton.visibility = View.GONE
            hideSignedInAgyExtras()
            return
        }
        if (agy.isInstalling()) {
            ui.agyProgress.visibility = View.VISIBLE
            ui.agySetupButton.visibility = View.GONE
            ui.agySignInButton.visibility = View.GONE
            ui.agyCancelButton.visibility = View.VISIBLE
            ui.agySignOutButton.visibility = View.GONE
            hideSignedInAgyExtras()
            return
        }
        if (!agy.isInstalled()) {
            ui.agyStatus.setTextColor(color(R.color.text_dim))
            ui.agyStatus.setText(R.string.agy_status_not_installed)
            ui.agyProgress.visibility = View.GONE
            ui.agySetupButton.visibility = View.VISIBLE
            ui.agySetupButton.isEnabled = true
            ui.agySetupButton.setText(R.string.agy_install)
            ui.agySignInButton.visibility = View.GONE
            ui.agyCancelButton.visibility = View.GONE
            ui.agySignOutButton.visibility = View.GONE
            hideSignedInAgyExtras()
            return
        }

        val version = agy.installedVersion()
        ui.agyStatus.setTextColor(color(R.color.text_dim))
        ui.agyStatus.setText(R.string.agy_status_checking)
        ui.agyProgress.visibility = View.GONE
        ui.agyCancelButton.visibility = View.GONE
        Thread {
            val auth = agy.authStatus(forceRefresh = forceRefresh)
            runOnUiThread {
                if (isFinishing || isDestroyed || preset.kind != ApiKind.ANTIGRAVITY || agy.isInstalling() || signingIn) {
                    return@runOnUiThread
                }
                ui.agySetupButton.visibility = View.VISIBLE
                ui.agySetupButton.isEnabled = true
                ui.agySetupButton.setText(R.string.agy_update)
                if (auth.hasValidAuth) {
                    ui.agyStatus.setTextColor(color(R.color.ok))
                    ui.agyStatus.text = if (version != null) {
                        getString(R.string.agy_status_signed_in_version, version)
                    } else {
                        getString(R.string.agy_status_signed_in_generic)
                    }
                    ui.agySignInButton.visibility = View.GONE
                    ui.agySignOutButton.visibility = View.VISIBLE
                    ui.agyPickModelButton.visibility = View.VISIBLE
                    ui.agyUsageButton.visibility = View.VISIBLE
                    val stats = agy.tokenStats()
                    if (stats.lifetimeTotal > 0L) {
                        ui.agyUsageText.visibility = View.VISIBLE
                        ui.agyUsageText.text = getString(
                            R.string.agy_tokens_summary,
                            stats.lastTotal,
                            stats.lastInput,
                            stats.lastOutput,
                            stats.lastThinking,
                            stats.lifetimeTotal,
                        )
                    }
                    if (existing == null) ui.primarySwitch.isChecked = true
                } else {
                    ui.agyStatus.setTextColor(color(R.color.text_dim))
                    ui.agyStatus.text = if (version != null) {
                        getString(R.string.agy_status_signed_out, version)
                    } else {
                        getString(R.string.agy_status_signed_out_plain)
                    }
                    ui.agySignInButton.visibility = View.VISIBLE
                    ui.agySignInButton.isEnabled = true
                    ui.agySignOutButton.visibility = View.GONE
                    hideSignedInAgyExtras()
                }
            }
        }.start()
    }

    private fun pickAntigravityModel() {
        ui.agyPickModelButton.isEnabled = false
        ui.agyPickModelButton.setText(R.string.agy_loading_models)
        Thread {
            val result = agy.fetchModels()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ui.agyPickModelButton.isEnabled = true
                ui.agyPickModelButton.setText(R.string.agy_pick_model)
                result.onSuccess { models ->
                    if (models.isEmpty()) {
                        ui.agyUsageText.visibility = View.VISIBLE
                        ui.agyUsageText.setText(R.string.agy_no_models)
                        return@onSuccess
                    }
                    val values = listOf("auto") + models
                    val labels = (listOf("auto (default)") + models).toTypedArray()
                    val currentModel = ui.model.text.toString().trim().ifBlank { "auto" }
                    val selected = values.indexOf(currentModel).takeIf { it >= 0 } ?: 0
                    MaterialAlertDialogBuilder(this)
                        .setTitle(R.string.agy_pick_model)
                        .setSingleChoiceItems(labels, selected) { dialog, index ->
                            ui.model.setText(values[index])
                            dialog.dismiss()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }.onFailure { err ->
                    ui.agyUsageText.visibility = View.VISIBLE
                    ui.agyUsageText.text = err.message ?: "Could not load models."
                }
            }
        }.start()
    }

    private fun pickProviderModel() {
        val url = if (preset.needsKey) preset.defaultBaseUrl else ui.baseUrl.text.toString().trim().ifBlank { preset.defaultBaseUrl }
        if (!Endpoints.allowed(preset.kind, url)) {
            ui.baseUrlLayout.error = "Use an HTTPS address with a trusted certificate."
            return
        }
        ui.baseUrlLayout.error = null
        val key = if (preset.needsKey || preset.id == "custom") ui.apiKey.text.toString().trim() else ""
        if (preset.needsKey && key.isBlank()) {
            ui.apiKeyLayout.error = getString(R.string.paste_api_key)
            return
        }
        ui.apiKeyLayout.error = null

        val activePreset = preset
        val config = com.zaswix.agent.ProviderConfig(activePreset, url, key, ui.model.text.toString().trim(), "")
        ui.pickModelButton.isEnabled = false
        ui.pickModelButton.setText(R.string.loading_models)
        Thread {
            val result = runCatching {
                com.zaswix.agent.ai.ProviderModels.listChoices(okhttp3.OkHttpClient(), config)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ui.pickModelButton.isEnabled = true
                ui.pickModelButton.setText(R.string.pick_model_button)
                var usedFallback = false
                val models = result.getOrElse {
                    if (activePreset.id == "gemini") {
                        usedFallback = true
                        com.zaswix.agent.ai.GeminiModels.CHAT_PREFERRED_ORDER
                    } else {
                        android.widget.Toast.makeText(
                            this,
                            it.message ?: getString(R.string.pick_model_empty),
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                        return@runOnUiThread
                    }
                }
                if (models.isEmpty()) {
                    if (activePreset.id == "gemini") {
                        usedFallback = true
                    } else {
                        android.widget.Toast.makeText(this, R.string.pick_model_empty, android.widget.Toast.LENGTH_SHORT).show()
                        return@runOnUiThread
                    }
                }
                val finalModels = if (models.isEmpty()) com.zaswix.agent.ai.GeminiModels.CHAT_PREFERRED_ORDER else models
                if (usedFallback) {
                    android.widget.Toast.makeText(this, R.string.pick_model_fallback_hint, android.widget.Toast.LENGTH_SHORT).show()
                }
                val values = listOf("auto") + finalModels
                val labels = buildList {
                    add("auto (recommended)")
                    finalModels.forEachIndexed { idx, id ->
                        add(if (idx == 0 && activePreset.id == "gemini") "$id (free-tier recommended)" else id)
                    }
                }.toTypedArray()
                val currentModel = ui.model.text.toString().trim().ifBlank { "auto" }
                val selected = values.indexOf(currentModel).takeIf { it >= 0 } ?: 0
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.pick_model_title)
                    .setSingleChoiceItems(labels, selected) { dialog, index ->
                        ui.model.setText(values[index])
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }.start()
    }

    private fun checkAntigravityUsage() {
        ui.agyUsageButton.isEnabled = false
        ui.agyUsageText.visibility = View.VISIBLE
        ui.agyUsageText.setTextColor(color(R.color.text_dim))
        ui.agyUsageText.setText(R.string.agy_loading_usage)
        Thread {
            val result = agy.fetchUsage()
            val stats = agy.tokenStats()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                ui.agyUsageButton.isEnabled = true
                val tokenLine = getString(
                    R.string.agy_tokens_summary,
                    stats.lastTotal,
                    stats.lastInput,
                    stats.lastOutput,
                    stats.lastThinking,
                    stats.lifetimeTotal,
                )
                result.onSuccess { usage ->
                    ui.agyUsageText.setTextColor(color(R.color.text))
                    ui.agyUsageText.text = if (usage.isNotBlank()) "$usage\n\n$tokenLine" else tokenLine
                }.onFailure { err ->
                    ui.agyUsageText.setTextColor(color(R.color.danger))
                    ui.agyUsageText.text = "${err.message ?: "Usage check failed."}\n\n$tokenLine"
                }
            }
        }.start()
    }

    private fun installAntigravity() {
        ui.agyStatus.setTextColor(color(R.color.text_dim))
        ui.agyProgress.visibility = View.VISIBLE
        ui.agyProgress.isIndeterminate = false
        ui.agyProgress.setProgressCompat(2, false)
        ui.agySetupButton.visibility = View.GONE
        ui.agySignInButton.visibility = View.GONE
        ui.agySignOutButton.visibility = View.GONE
        ui.agyCancelButton.visibility = View.VISIBLE
        Thread {
            val result = agy.install { pct, message ->
                runOnUiThread {
                    if (isFinishing || isDestroyed || preset.kind != ApiKind.ANTIGRAVITY) return@runOnUiThread
                    ui.agyProgress.setProgressCompat(pct, true)
                    ui.agyStatus.text = message
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed || preset.kind != ApiKind.ANTIGRAVITY) return@runOnUiThread
                ui.agyProgress.visibility = View.GONE
                ui.agyCancelButton.visibility = View.GONE
                result.onSuccess {
                    refreshAntigravityStatus(forceRefresh = true)
                }.onFailure { err ->
                    ui.agyStatus.setTextColor(color(R.color.danger))
                    ui.agyStatus.text = err.message ?: "Install failed."
                    ui.agySetupButton.visibility = View.VISIBLE
                    ui.agySetupButton.isEnabled = true
                    ui.agySetupButton.setText(if (agy.isInstalled()) R.string.agy_update else R.string.agy_install)
                    if (agy.isInstalled()) ui.agySignInButton.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    private fun signInAntigravity() {
        signingIn = true
        ui.agyStatus.setTextColor(color(R.color.text_dim))
        ui.agyStatus.setText(R.string.agy_signing_in)
        ui.agyProgress.visibility = View.VISIBLE
        ui.agyProgress.isIndeterminate = true
        ui.agySetupButton.visibility = View.GONE
        ui.agySignInButton.visibility = View.GONE
        ui.agySignOutButton.visibility = View.GONE
        ui.agyCancelButton.visibility = View.VISIBLE
        agy.startLogin(
            onUrl = { url ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val opened = runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        true
                    }.getOrDefault(false)
                    if (opened) {
                        ui.agyStatus.setText(R.string.agy_signing_in_browser)
                    } else {
                        signingIn = false
                        agy.cancelLogin()
                        ui.agyProgress.visibility = View.GONE
                        ui.agyCancelButton.visibility = View.GONE
                        ui.agyStatus.setTextColor(color(R.color.danger))
                        ui.agyStatus.setText(R.string.agy_no_browser)
                        ui.agySignInButton.visibility = View.VISIBLE
                    }
                }
            },
            onComplete = { result ->
                runOnUiThread {
                    signingIn = false
                    if (isFinishing || isDestroyed || preset.kind != ApiKind.ANTIGRAVITY) return@runOnUiThread
                    ui.agyProgress.visibility = View.GONE
                    ui.agyProgress.isIndeterminate = false
                    ui.agyCancelButton.visibility = View.GONE
                    result.onSuccess {
                        refreshAntigravityStatus(forceRefresh = true)
                    }.onFailure { err ->
                        ui.agyStatus.setTextColor(color(R.color.danger))
                        ui.agyStatus.text = err.message ?: "Sign-in failed."
                        ui.agySetupButton.visibility = View.VISIBLE
                        ui.agySignInButton.visibility = View.VISIBLE
                        ui.agySignInButton.isEnabled = true
                    }
                }
            },
        )
    }

    private fun cancelAntigravityAction() {
        agy.cancelInstall()
        agy.cancelLogin()
        signingIn = false
        ui.agyProgress.visibility = View.GONE
        ui.agyProgress.isIndeterminate = false
        ui.agyCancelButton.visibility = View.GONE
        refreshAntigravityStatus(forceRefresh = true)
    }

    private fun signOutAntigravity() {
        ui.agySignOutButton.isEnabled = false
        Thread {
            agy.logout()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    ui.agySignOutButton.isEnabled = true
                    refreshAntigravityStatus(forceRefresh = true)
                }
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
        if (profile.providerId == "gemini" && profile.apiKey.isNotBlank()) {
            settings.autoConfigureGeminiKey(profile.apiKey)
            Thread {
                com.zaswix.agent.ai.GeminiModels.warmCatalog(okhttp3.OkHttpClient(), profile.apiKey)
            }.start()
            android.widget.Toast.makeText(this, R.string.gemini_auto_enabled, android.widget.Toast.LENGTH_SHORT).show()
        }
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
            "deepseek" to R.string.help_deepseek,
            "custom" to R.string.help_custom,
        )
    }
}
