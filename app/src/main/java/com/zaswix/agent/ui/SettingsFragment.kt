package com.zaswix.agent.ui

import android.content.Intent
import android.os.Bundle
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import com.zaswix.agent.R
import com.zaswix.agent.service.JarvisService
import com.zaswix.agent.voice.WakePhrase
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged
import com.zaswix.agent.ai.Endpoints
import androidx.fragment.app.Fragment
import com.zaswix.agent.CLOUD_VOICES
import com.zaswix.agent.CloudVoiceConfig
import com.zaswix.agent.KOKORO_VOICES
import com.zaswix.agent.Settings
import com.zaswix.agent.databinding.FragmentSettingsBinding
import com.zaswix.agent.voice.Kokoro
import com.zaswix.agent.voice.Speaker
import com.zaswix.agent.voice.SystemVoice

class SettingsFragment : Fragment() {

    private var _ui: FragmentSettingsBinding? = null
    private val ui get() = _ui!!
    private lateinit var settings: Settings
    private val refreshers = mutableListOf<() -> Unit>()
    private var preview: Speaker? = null
    private val onDownload: () -> Unit = { refreshers.forEach { it() } }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _ui = FragmentSettingsBinding.inflate(inflater, container, false)
        settings = Settings(requireContext())
        val activity = requireActivity()

        // Voice
        ui.engineChips.addChoice(getString(R.string.engine_kokoro), "kokoro")
        ui.engineChips.addChoice(getString(R.string.engine_system), "system")
        CLOUD_VOICES.forEach { ui.engineChips.addChoice(it.name, it.id) }
        ui.engineChips.select(settings.voiceEngine)
        ui.engineChips.setOnCheckedStateChangeListener { _, _ ->
            saveCloudFields()
            settings.voiceEngine = ui.engineChips.selectedTag ?: "kokoro"
            showVoiceSection()
        }
        refreshers += Setup.bindRows(activity, ui.kokoroRow, listOf(Setup.Item.VOICE))
        KOKORO_VOICES.forEach { ui.voiceChips.addChoice("${it.name} · ${if (it.accent.startsWith("British")) "UK" else "US"}", it.sid.toString()) }
        ui.voiceChips.select(settings.kokoroSpeaker.toString())
        ui.voiceChips.setOnCheckedStateChangeListener { _, _ ->
            ui.voiceChips.selectedTag?.toIntOrNull()?.let {
                settings.kokoroSpeaker = it
                Kokoro.prerender(requireContext(), it, settings.voiceSpeed)
            }
        }
        updateSystemVoiceLabel()
        ui.systemVoiceButton.setOnClickListener { pickSystemVoice() }
        ui.pitch.value = settings.voicePitch.coerceIn(0.7f, 1.3f).let { (Math.round(it * 20) / 20f) }
        ui.pitchLabel.text = getString(R.string.voice_pitch, ui.pitch.value)
        ui.pitch.addOnChangeListener { _, v, _ ->
            settings.voicePitch = v
            ui.pitchLabel.text = getString(R.string.voice_pitch, v)
        }
        ui.speed.value = settings.voiceSpeed.coerceIn(0.7f, 1.5f).let { (Math.round(it * 20) / 20f) }
        ui.speedLabel.text = speedText(ui.speed.value)
        ui.speed.addOnChangeListener { _, v, _ ->
            settings.voiceSpeed = v
            ui.speedLabel.text = speedText(v)
        }
        ui.previewButton.setOnClickListener { previewVoice() }
        showVoiceSection()

        var previousVoiceUrl = ui.cloudUrl.text.toString()
        ui.cloudUrl.doAfterTextChanged {
            val next = it.toString()
            if (!Endpoints.sameOrigin(previousVoiceUrl, next)) ui.cloudKey.text?.clear()
            previousVoiceUrl = next
        }

        // Wake word
        refreshers += Setup.bindRows(activity, ui.wakeRow, listOf(Setup.Item.WAKE_WORD, Setup.Item.SPEECH))
        ui.customWake.text = getString(R.string.wake_phrase_value, settings.wakePromptPhrase)
        ui.customWake.setOnClickListener { editWakePhrase() }
        ui.wakeSwitch.isChecked = settings.wakeWordEnabled
        ui.bootSwitch.isChecked = settings.startOnBoot
        ui.wakeSwitch.setOnCheckedChangeListener { _, v -> settings.wakeWordEnabled = v }
        ui.bootSwitch.setOnCheckedChangeListener { _, v -> settings.startOnBoot = v }
        ui.bargeSwitch.isChecked = settings.interruptByTalking
        ui.bargeSwitch.setOnCheckedChangeListener { _, v -> settings.interruptByTalking = v }
        ui.followUpSwitch.isChecked = settings.followUp
        ui.followUpSwitch.setOnCheckedChangeListener { _, v -> settings.followUp = v }


        // Permissions (includes Floating Overlay for Avatar & Task Window)
        refreshers += Setup.bindRows(
            activity,
            ui.permissionRows,
            listOf(Setup.Item.MICROPHONE, Setup.Item.PHONE_CONTROL, Setup.Item.OVERLAY, Setup.Item.BACKGROUND),
        )

        // Tap Gemini voice field to pick from live/curated human voices (Fola, Charon, Kore, Aoede, etc.)
        ui.cloudVoice.setOnClickListener {
            if (shownCloud == "gemini") pickGeminiVoice()
        }

        // About you
        ui.notes.setText(settings.personalNotes)
        ui.appTips.setText(settings.appTips)
        ui.maxSteps.setText(settings.maxSteps.toString())
        ui.islandSwitch.isChecked = settings.showIsland
        ui.islandSwitch.setOnCheckedChangeListener { _, v -> settings.showIsland = v }
        ui.screenshotSwitch.isChecked = settings.allowScreenshots
        ui.screenshotSwitch.setOnCheckedChangeListener { _, v -> settings.allowScreenshots = v }
        ui.showCursorSwitch.isChecked = settings.showAgentCursor
        ui.showCursorSwitch.setOnCheckedChangeListener { _, v -> settings.showAgentCursor = v }

        ui.rerunSetup.setOnClickListener {
            startActivity(Intent(requireContext(), OnboardingActivity::class.java))
        }
        // Zaswix Expressive extras: Themes, Dock style, Floating Avatar, Unlock Helper, Background Screen.
        runCatching {
            refreshers += ZaswixExtrasSection.attach(activity, settings, ui.scroll.getChildAt(0) as ViewGroup)
        }.onFailure { android.util.Log.e("Settings", "could not add the Zaswix extras section", it) }
        // Assistant behaviour: AI mode, voice language, safety and memory switches, on-phone model status.
        runCatching {
            refreshers += AssistantSection.attach(requireContext(), settings, ui.scroll.getChildAt(0) as ViewGroup)
        }.onFailure { android.util.Log.e("Settings", "could not add the Assistant section", it) }
        attachCategoryBar(ui.scroll.getChildAt(0) as ViewGroup)
        return ui.root
    }

    private fun attachCategoryBar(container: ViewGroup) {
        val ctx = requireContext()
        val p = AppThemePalette.forId(settings.appTheme)
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val headerCategories = mapOf(
            getString(R.string.voice) to "voice",
            getString(R.string.section_listening) to "agent",
            getString(R.string.section_permissions) to "permissions",
            getString(R.string.section_appearance) to "appearance",
            getString(R.string.section_floating_agent) to "agent",
            getString(R.string.section_background_screen) to "agent",
            getString(R.string.section_about_you) to "about",
        )
        val categorized = mutableListOf<Pair<View, String>>()
        var activeCat = "all"
        for (i in 1 until container.childCount) {
            val child = container.getChildAt(i)
            val txt = (child as? android.widget.TextView)?.text?.toString()
            val mapped = if (txt != null) headerCategories[txt] else null
            if (mapped != null) {
                activeCat = mapped
            } else if (child.id == R.id.rerunSetup || child.findViewById<View>(R.id.aiModeChips) != null) {
                activeCat = "about"
            }
            categorized += child to activeCat
        }

        val chips = com.google.android.material.chip.ChipGroup(ctx).apply {
            isSingleSelection = true
            isSelectionRequired = true
            isSingleLine = true
            chipSpacingHorizontal = dp(6)
        }
        val categories = listOf(
            "all" to R.string.cat_all,
            "voice" to R.string.cat_voice,
            "agent" to R.string.cat_agent,
            "permissions" to R.string.cat_permissions,
            "appearance" to R.string.cat_appearance,
            "about" to R.string.cat_ai_about,
        )
        fun applyFilter(cat: String) {
            categorized.forEach { (view, vCat) ->
                view.visibility = if (cat == "all" || vCat == cat) View.VISIBLE else View.GONE
            }
            ui.scroll.scrollTo(0, 0)
        }
        categories.forEachIndexed { idx, (id, labelRes) ->
            chips.addView(com.google.android.material.chip.Chip(ctx).apply {
                setText(labelRes)
                isCheckable = true
                tag = id
                isChecked = idx == 0
                chipCornerRadius = dp(999).toFloat()
                setTextColor(p.onSurface)
                setOnClickListener { applyFilter(id) }
            })
        }
        val bar = android.widget.HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(4)
            }
            addView(chips)
        }
        container.addView(bar, 1)
    }

    private fun pickGeminiVoice() {
        val ctx = context ?: return
        val key = ui.cloudKey.text?.toString()?.trim().orEmpty().ifBlank { settings.geminiApiKey() }
        val current = ui.cloudVoice.text?.toString()?.trim().orEmpty().ifBlank { settings.geminiLiveVoice }
        val initial = com.zaswix.agent.ai.GeminiModels.PREBUILT_VOICES
        Toast.makeText(ctx, "Loading Gemini voices…", Toast.LENGTH_SHORT).show()
        Thread {
            val voices = com.zaswix.agent.ai.GeminiModels.fetchVoices(
                okhttp3.OkHttpClient(),
                "https://generativelanguage.googleapis.com/v1beta",
                key,
            ).ifEmpty { initial }
            activity?.runOnUiThread {
                if (!isAdded || _ui == null) return@runOnUiThread
                val selected = voices.indexOfFirst { it.equals(current, ignoreCase = true) }.coerceAtLeast(0)
                AlertDialog.Builder(requireContext())
                    .setTitle(R.string.gemini_voice_picker_title)
                    .setSingleChoiceItems(voices.toTypedArray(), selected) { dialog, idx ->
                        val picked = voices[idx]
                        ui.cloudVoice.setText(picked)
                        settings.geminiLiveVoice = picked
                        saveCloudFields()
                        dialog.dismiss()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        }.start()
    }

    private fun editWakePhrase() {
        val field = EditText(requireContext()).apply {
            setSingleLine()
            hint = "Hey Computer"
            setText(settings.customWakePhrase)
        }
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.custom_wake_title)
            .setMessage(R.string.custom_wake_message)
            .setView(field).setPositiveButton(R.string.save, null).setNegativeButton(R.string.cancel, null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val phrase = WakePhrase.normalize(field.text.toString())
            if (phrase.isNotEmpty() && !WakePhrase.isValid(phrase)) {
                field.error = getString(R.string.wake_phrase_invalid)
                return@setOnClickListener
            }
            settings.customWakePhrase = phrase.takeUnless { it.equals(WakePhrase.DEFAULT, true) || it.equals("Jarvis", true) }.orEmpty()
            ui.customWake.text = getString(R.string.wake_phrase_value, settings.wakePromptPhrase)
            if (JarvisService.running) {
                requireContext().startService(Intent(requireContext(), JarvisService::class.java).setAction(JarvisService.ACTION_WAKE_SETTINGS))
            }
            dialog.dismiss()
        }
    }

    override fun onResume() {
        super.onResume()
        Kokoro.warmUp(requireContext()) // so Preview responds quickly
        Downloads.listen(onDownload)
        refreshers.forEach { it() }
    }

    override fun onPause() {
        super.onPause()
        Downloads.unlisten(onDownload)
        if (_ui == null) return
        if (settings.voiceEngine == "kokoro") Kokoro.prerender(requireContext(), settings.kokoroSpeaker, settings.voiceSpeed)
        saveCloudFields()
        settings.personalNotes = ui.notes.text.toString()
        settings.appTips = ui.appTips.text.toString()
        settings.maxSteps = ui.maxSteps.text.toString().toIntOrNull()?.coerceIn(5, 200) ?: 40
    }

    override fun onDestroyView() {
        super.onDestroyView()
        preview?.stop()
        preview = null
        refreshers.clear()
        _ui = null
    }

    /** The cloud voice whose settings are in the fields right now, if any. */
    private var shownCloud: String? = null

    private fun showVoiceSection() {
        val engine = settings.voiceEngine
        ui.kokoroSection.visibility = if (engine == "kokoro") View.VISIBLE else View.GONE
        ui.systemSection.visibility = if (engine == "system") View.VISIBLE else View.GONE
        val preset = CLOUD_VOICES.firstOrNull { it.id == engine }
        ui.cloudSection.visibility = if (preset != null) View.VISIBLE else View.GONE
        ui.voiceError.visibility = View.GONE
        shownCloud = preset?.id
        if (preset == null) return
        val config = settings.cloudVoice(preset.id)
        ui.cloudHint.setText(preset.keyHint)
        ui.cloudKeyLayout.hint = getString(if (preset.needsKey) R.string.api_key else R.string.api_key_optional)
        ui.cloudVoice.setText(config.voice)
        ui.cloudVoiceHint.setText(preset.voiceHint)
        ui.cloudModel.setText(config.model)
        ui.cloudUrl.setText(config.baseUrl)
        ui.cloudKey.setText(config.apiKey)
        ui.cloudUrlLayout.visibility = if (preset.editableUrl) View.VISIBLE else View.GONE
    }

    private fun updateSystemVoiceLabel() {
        val saved = settings.systemVoiceName
        ui.systemVoiceButton.text = if (saved.isBlank()) {
            getString(R.string.system_voice_default)
        } else {
            getString(R.string.system_voice_value, saved)
        }
    }

    private fun pickSystemVoice() {
        ui.systemVoiceButton.isEnabled = false
        ui.systemVoiceButton.setText(R.string.system_voice_loading)
        SystemVoice.listVoices(requireContext()) { voices ->
            val currentUi = _ui ?: return@listVoices
            if (!isAdded) return@listVoices
            currentUi.systemVoiceButton.isEnabled = true
            updateSystemVoiceLabel()
            if (voices.isEmpty()) {
                Toast.makeText(requireContext(), R.string.system_voice_none, Toast.LENGTH_SHORT).show()
                return@listVoices
            }
            val names = listOf("") + voices.map { it.name }
            val labels = (listOf(getString(R.string.system_voice_system_default)) + voices.map { it.label }).toTypedArray()
            val selected = names.indexOf(settings.systemVoiceName).takeIf { it >= 0 } ?: 0
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.system_voice_picker_title)
                .setSingleChoiceItems(labels, selected) { dialog, index ->
                    settings.systemVoiceName = names[index]
                    updateSystemVoiceLabel()
                    dialog.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun saveCloudFields() {
        val id = shownCloud ?: return
        val ui = _ui ?: return
        val preset = CLOUD_VOICES.first { it.id == id }
        settings.saveCloudVoice(CloudVoiceConfig(
            id = id,
            apiKey = ui.cloudKey.text.toString(),
            model = ui.cloudModel.text.toString().ifBlank { preset.defaultModel },
            voice = ui.cloudVoice.text.toString(),
            baseUrl = if (preset.editableUrl) ui.cloudUrl.text.toString().ifBlank { preset.defaultBaseUrl } else preset.defaultBaseUrl,
        ))
    }

    private fun speedText(v: Float) = getString(R.string.voice_speed, v)

    private fun previewVoice() {
        saveCloudFields()
        val cloud = CLOUD_VOICES.firstOrNull { it.id == settings.voiceEngine }
        if (cloud != null && cloud.needsKey && settings.cloudVoice(cloud.id).apiKey.isBlank()) {
            Toast.makeText(requireContext(), getString(R.string.add_key_first, cloud.name), Toast.LENGTH_SHORT).show()
            return
        }
        if (settings.voiceEngine == "kokoro" && !Kokoro.isInstalled(requireContext())) {
            Toast.makeText(requireContext(), getString(R.string.kokoro_not_downloaded), Toast.LENGTH_SHORT).show()
        }
        val voice = when {
            cloud != null -> cloud.name
            settings.voiceEngine == "system" -> settings.systemVoiceName.ifBlank { "default system" }
            else -> KOKORO_VOICES.firstOrNull { it.sid == settings.kokoroSpeaker }?.name ?: "Jarvis"
        }
        ui.previewButton.isEnabled = false
        ui.previewButton.text = getString(R.string.speaking_ellipsis)
        val speaker = preview ?: Speaker(requireContext()).also { preview = it }
        speaker.speak("Good evening. This is the $voice voice. All systems are online and ready when you are.") {
            _ui?.let {
                it.previewButton.isEnabled = true
                it.previewButton.setText(R.string.preview_voice)
                // If the voice had a problem, say so here rather than failing silently.
                val error = speaker.lastError
                // A voice that can't keep up with its own speech has to pause; say why.
                val factor = Kokoro.realTimeFactor?.takeIf { cloud == null && error == null && settings.voiceEngine == "kokoro" && it > 1.1f }
                it.voiceError.visibility = if (error != null || factor != null) View.VISIBLE else View.GONE
                it.voiceError.text = when {
                    factor != null -> it.root.context.getString(R.string.kokoro_slow, factor)
                    cloud != null -> it.root.context.getString(R.string.played_backup, error)
                    else -> it.root.context.getString(R.string.kokoro_problem, error)
                }
            }
        }
    }
}
