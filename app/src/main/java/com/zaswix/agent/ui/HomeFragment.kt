package com.zaswix.agent.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.zaswix.agent.CrashReporter
import com.zaswix.agent.R
import com.zaswix.agent.Settings
import com.zaswix.agent.databinding.FragmentHomeBinding
import com.zaswix.agent.memory.MemoryActivity
import com.zaswix.agent.service.JarvisService
import com.zaswix.agent.service.JarvisService.Companion.Phase
import com.zaswix.agent.voice.LiveCallManager

class HomeFragment : Fragment() {

    private var _ui: FragmentHomeBinding? = null
    private val ui get() = _ui!!
    private lateinit var settings: Settings
    private var liveListener: ((LiveCallManager.Snapshot) -> Unit)? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        _ui = FragmentHomeBinding.inflate(inflater, container, false)
        settings = Settings(requireContext())
        ui.reactor.setOnClickListener {
            if (JarvisService.running) JarvisService.stop(requireContext()) else startJarvis()
            ui.root.postDelayed({ if (_ui != null) refresh() }, 400)
        }
        ui.powerButton.setOnClickListener {
            if (LiveCallManager.isActive) {
                LiveCallManager.stop()
            } else if (JarvisService.running) {
                JarvisService.stop(requireContext())
            } else {
                startJarvis()
            }
            ui.root.postDelayed({ if (_ui != null) refresh() }, 400)
        }
        ui.abortButton.setOnClickListener {
            if (LiveCallManager.isActive) LiveCallManager.stop()
            else if (JarvisService.running) startJarvis(JarvisService.ACTION_STOP_TASK)
        }
        ui.talkButton.setOnClickListener {
            if (settings.geminiApiKey().isNotBlank() && Setup.isDone(requireContext(), Setup.Item.MICROPHONE)) {
                LiveCallManager.toggle(requireContext())
            } else {
                startJarvis(JarvisService.ACTION_LISTEN)
            }
        }
        ui.routinesButton.setOnClickListener { startActivity(Intent(requireContext(), RoutinesActivity::class.java)) }
        ui.historyButton.setOnClickListener {
            startActivity(Intent(requireContext(), MemoryActivity::class.java).putExtra(MemoryActivity.EXTRA_HISTORY, true))
        }
        ui.sendButton.setOnClickListener { runTypedCommand() }
        ui.commandInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEND) { runTypedCommand(); true } else false
        }
        ui.crashShare.setOnClickListener {
            val report = CrashReporter.pending(requireContext()) ?: return@setOnClickListener
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Zaswix crash report")
                        .putExtra(Intent.EXTRA_TEXT, report),
                    getString(R.string.crash_share_title),
                ),
            )
            CrashReporter.dismiss(requireContext())
            refresh()
        }
        ui.crashDismiss.setOnClickListener { CrashReporter.dismiss(requireContext()); refresh() }
        ui.modelPill.setOnClickListener { (activity as? MainActivity)?.goTo(R.id.nav_models) }
        ui.setupBanner.setOnClickListener {
            val needsModel = settings.primary() == null
            val needsPermissions = Setup.remaining(requireContext()).any { it.required }
            (activity as? MainActivity)?.goTo(if (needsModel && !needsPermissions) R.id.nav_models else R.id.nav_settings)
        }
        return ui.root
    }

    override fun onResume() {
        super.onResume()
        if (_ui == null) return
        ui.reactor.animate = true
        applyPalette(AppThemePalette.forId(settings.appTheme))
        refreshAvatar()
        JarvisService.statusListener = { activity?.runOnUiThread { if (_ui != null && isAdded) refresh() } }
        val ll: (LiveCallManager.Snapshot) -> Unit = { _ ->
            activity?.runOnUiThread { if (_ui != null && isAdded) refresh() }
        }
        liveListener = ll
        LiveCallManager.addListener(ll)
        refresh()
    }

    override fun onPause() {
        super.onPause()
        JarvisService.statusListener = null
        liveListener?.let { LiveCallManager.removeListener(it) }
        liveListener = null
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _ui = null
    }

    fun applyPalette(p: AppThemePalette) {
        if (_ui == null) return
        ui.reactor.palette = p
        ui.homeTitle.setTextColor(p.onSurface)
        ui.statusLabel.setTextColor(p.onSurface)
        ui.statusText.setTextColor(p.onSurfaceVar)
        ui.wakeExample.setTextColor(p.onSurfaceDim)
    }

    fun refreshAvatar() {
        val ctx = context ?: return
        if (_ui == null) return
        ui.reactor.avatarBitmap = FloatingAvatarOverlay.loadAvatarBitmap(ctx)
    }

    private fun refresh() {
        val ctx = context ?: return
        if (_ui == null) return
        val p = AppThemePalette.forId(settings.appTheme)
        ui.wakeExample.text = getString(R.string.wake_example, settings.wakePromptPhrase)

        val liveSnap = LiveCallManager.current
        val liveOn = LiveCallManager.isActive
        val running = JarvisService.running || liveOn
        val phase = if (JarvisService.running) JarvisService.phase else Phase.OFF

        if (liveOn) {
            ui.reactor.audioLevel = liveSnap.level
            ui.reactor.mode = when (liveSnap.state) {
                LiveCallManager.State.CONNECTING -> ArcReactorView.Mode.WORKING
                LiveCallManager.State.SPEAKING -> ArcReactorView.Mode.SPEAKING
                else -> ArcReactorView.Mode.LISTENING
            }
            ui.statusLabel.text = getString(R.string.live_call_active)
            ui.statusText.text = liveSnap.caption.ifBlank { getString(R.string.live_call_connecting) }
            ui.abortButton.visibility = View.VISIBLE
            ui.abortButton.text = getString(R.string.live_call_end)
        } else {
            ui.reactor.audioLevel = 0f
            ui.reactor.mode = when (phase) {
                Phase.OFF -> ArcReactorView.Mode.OFF
                Phase.IDLE -> ArcReactorView.Mode.IDLE
                Phase.LISTENING -> ArcReactorView.Mode.LISTENING
                Phase.WORKING -> ArcReactorView.Mode.WORKING
            }
            ui.statusLabel.text = when (phase) {
                Phase.OFF -> getString(R.string.phase_off)
                Phase.IDLE -> getString(R.string.phase_ready)
                Phase.LISTENING -> getString(R.string.phase_listening)
                Phase.WORKING -> getString(R.string.phase_working)
            }
            ui.statusText.text = when {
                JarvisService.running -> JarvisService.status
                liveSnap.state == LiveCallManager.State.ERROR && !liveSnap.error.isNullOrBlank() -> "Live Call: ${liveSnap.error}"
                else -> getString(R.string.home_off_status)
            }
            ui.abortButton.visibility = if (phase == Phase.WORKING) View.VISIBLE else View.GONE
            ui.abortButton.text = getString(R.string.abort_task)
        }

        val last = JarvisService.lastResult
        ui.lastResult.visibility = if (!liveOn && last != null && phase != Phase.WORKING) View.VISIBLE else View.GONE
        ui.lastResult.text = getString(R.string.last_task, last)

        ui.powerButton.text = getString(if (running) R.string.turn_off else R.string.turn_on)
        ui.powerButton.backgroundTintList = ColorStateList.valueOf(if (running) p.surfaceHigh else p.primary)
        val fg = if (running) p.onSurface else p.onPrimary
        ui.powerButton.setTextColor(fg)
        ui.powerButton.iconTint = ColorStateList.valueOf(fg)

        ui.crashCard.visibility = if (CrashReporter.pending(ctx) != null) View.VISIBLE else View.GONE

        val primary = settings.primary()
        ui.modelPill.text = primary?.name ?: getString(R.string.add_a_model)

        val missing = Setup.remaining(ctx).filter { it.required }.map { getString(it.title).lowercase() } +
            (if (primary == null) listOf(getString(R.string.setup_needs_model)) else emptyList())
        ui.setupBanner.visibility = if (missing.isEmpty()) View.GONE else View.VISIBLE
        ui.setupBannerText.text = getString(R.string.setup_banner, missing.joinToString(", "))
    }

    private fun runTypedCommand() {
        val task = ui.commandInput.text?.toString()?.trim().orEmpty()
        if (task.isEmpty()) return
        if (LiveCallManager.isActive) {
            LiveCallManager.sendText(task)
            ui.commandInput.setText("")
            return
        }
        if (startJarvis(JarvisService.ACTION_RUN, task)) {
            ui.commandInput.setText("")
            val hasA11y = com.zaswix.agent.accessibility.JarvisAccessibilityService.instance != null
            if (shouldMoveToBack(task, hasA11y)) {
                activity?.moveTaskToBack(true)
            } else {
                val imm = context?.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(ui.commandInput.windowToken, 0)
            }
        }
    }

    private fun startJarvis(action: String? = null, task: String? = null): Boolean {
        val ctx = context ?: return false
        val started = JarvisService.start(ctx, action, task)
        if (!started) {
            Toast.makeText(ctx, getString(R.string.needs_mic), Toast.LENGTH_LONG).show()
            activity?.requestPermissions(Setup.PERMISSIONS, 1)
        }
        return started
    }

    companion object {
        fun shouldMoveToBack(task: String, hasAccessibility: Boolean): Boolean =
            hasAccessibility && !com.zaswix.agent.router.TaskRouting.isConversation(task)
    }
}
