package com.zaswix.agent.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.zaswix.agent.Settings
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Hands-free full-duplex Gemini Live voice call manager.
 * Streams 16 kHz PCM uplink (with hardware AEC/NS/AGC) and plays 24 kHz PCM downlink with instant barge-in flush.
 * No Talk button or wake word required during an active call.
 */
object LiveCallManager {

    enum class State { IDLE, CONNECTING, LISTENING, SPEAKING, ERROR }

    data class Snapshot(
        val state: State,
        val level: Float = 0f,
        val caption: String = "",
        val model: String = "",
        val error: String? = null,
    )

    private const val TAG = "LiveCallManager"
    private const val IN_RATE = 16000
    private const val OUT_RATE = 24000
    private const val MIC_CHUNK_BYTES = 1280 // 40 ms @ 16 kHz 16-bit mono

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Snapshot) -> Unit>()
    private val active = AtomicBoolean(false)

    @Volatile private var snapshot = Snapshot(State.IDLE)
    @Volatile private var client: GeminiLiveClient? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var track: AudioTrack? = null
    @Volatile private var aec: AcousticEchoCanceler? = null
    @Volatile private var ns: NoiseSuppressor? = null
    @Volatile private var agc: AutomaticGainControl? = null
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    @Volatile private var captureThread: Thread? = null
    @Volatile private var speakingResetToken = 0

    val isActive: Boolean get() = active.get()
    val current: Snapshot get() = snapshot

    fun addListener(l: (Snapshot) -> Unit) {
        listeners += l
        l(snapshot)
    }

    fun removeListener(l: (Snapshot) -> Unit) {
        listeners -= l
    }

    private fun publish(next: Snapshot) {
        snapshot = next
        main.post {
            listeners.forEach { it(next) }
            val a11y = com.zaswix.agent.accessibility.JarvisAccessibilityService.instance
            if (a11y != null && Settings(a11y).showIsland) {
                val isl = a11y.island
                when (next.state) {
                    State.CONNECTING -> {
                        isl.working("Gemini Live")
                        isl.status(next.caption.ifBlank { "Connecting…" })
                    }
                    State.LISTENING -> {
                        isl.listening(partialText = { next.caption }, level = { next.level })
                    }
                    State.SPEAKING -> {
                        isl.speaking(next.caption.ifBlank { "Speaking…" }) { snapshot.level }
                    }
                    State.ERROR -> {
                        if (!next.error.isNullOrBlank()) isl.finish(false, next.error)
                    }
                    State.IDLE -> {
                        if (isl.isShowing && !com.zaswix.agent.service.JarvisService.running) isl.hide()
                    }
                }
            }
        }
    }

    fun toggle(context: Context): Boolean {
        return if (active.get()) {
            stop()
            false
        } else {
            start(context)
        }
    }

    @SuppressLint("MissingPermission")
    fun start(context: Context): Boolean {
        val app = context.applicationContext
        val settings = Settings(app)
        val key = settings.geminiApiKey()
        if (key.isBlank()) {
            publish(Snapshot(State.ERROR, error = "Add a Google Gemini API key in Models first."))
            return false
        }
        if (!active.compareAndSet(false, true)) return true

        // Release idle wake-word AudioRecord so Xiaomi/Android 15 never silences Live Call's mic.
        com.zaswix.agent.service.JarvisService.pauseMicForLiveCall()

        val am = app.getSystemService(AudioManager::class.java)
        audioManager = am
        runCatching {
            previousAudioMode = am.mode
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = true
        }

        val voice = settings.cloudVoice("gemini").voice.ifBlank { settings.geminiLiveVoice }.ifBlank { "Charon" }
        publish(Snapshot(State.CONNECTING, caption = "Connecting Gemini Live ($voice)…"))

        initOutputTrack()

        val setupWatchdog = Runnable {
            if (active.get() && snapshot.state == State.CONNECTING) {
                val attempted = client?.model?.takeIf { it.isNotBlank() } ?: "Gemini Live"
                Log.w(TAG, "Gemini Live setup timed out on $attempted")
                publish(Snapshot(State.ERROR, error = "Timed out connecting to $attempted. Check API key / internet."))
                stop(keepError = true)
            }
        }
        main.postDelayed(setupWatchdog, 20_000L)

        val toolExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "zaswix-live-tools").apply { isDaemon = true }
        }
        var lastAutoFrameMs = 0L
        lateinit var wsClient: GeminiLiveClient
        val dispatcher = LiveToolsDispatcher(
            context = app,
            onPushImage = { jpeg ->
                if (active.get()) wsClient.sendImageFrame(jpeg)
            },
            onStep = { step ->
                if (active.get()) publish(snapshot.copy(caption = step))
            },
            canAct = { active.get() },
        )

        val a11yReady = com.zaswix.agent.accessibility.JarvisAccessibilityService.instance != null
        val liveSystemPrompt = GeminiLiveClient.DEFAULT_PROMPT +
            "\nDEVICE STATUS: Zaswix phone control (Accessibility) is currently ${if (a11yReady) "ON and ready" else "OFF"}. " +
            "Screenshots allowed: ${settings.allowScreenshots}."

        val userTranscriptBuf = StringBuilder()
        var lastTranscriptAtMs = 0L

        wsClient = GeminiLiveClient(
            apiKey = key,
            voiceName = voice,
            systemPrompt = liveSystemPrompt,
            toolsPayload = LiveToolsDispatcher.buildToolsPayload(),
            listener = object : GeminiLiveClient.Listener {
                override fun onAttempting(model: String) {
                    if (!active.get()) return
                    publish(Snapshot(State.CONNECTING, model = model, caption = "Connecting $model ($voice)…"))
                }

                override fun onConnected(model: String) {
                    main.removeCallbacks(setupWatchdog)
                    com.zaswix.agent.ai.GeminiModels.rememberWorkingLive(key, model)
                    val readyHint = if (com.zaswix.agent.accessibility.JarvisAccessibilityService.instance != null) {
                        "Listening hands-free · $voice"
                    } else {
                        "Listening · Enable Phone control for actions"
                    }
                    publish(Snapshot(State.LISTENING, model = model, caption = readyHint))
                    startMicCapture()
                    // Push one initial screen frame right away so Gemini sees the current screen immediately.
                    runCatching {
                        toolExecutor.execute {
                            val a11y = com.zaswix.agent.accessibility.JarvisAccessibilityService.instance ?: return@execute
                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && settings.allowScreenshots) {
                                runCatching {
                                    val (jpeg, _) = a11y.screenshot(maxWidth = 640)
                                    if (active.get()) wsClient.sendImageFrame(jpeg)
                                }
                            }
                        }
                    }
                }

                override fun onAudioChunk(pcm24k: ByteArray) {
                    if (!active.get()) return
                    val level = rmsLevel(pcm24k, pcm24k.size)
                    writeOutput(pcm24k)
                    speakingResetToken++
                    publish(snapshot.copy(state = State.SPEAKING, level = level))
                }

                override fun onUserTranscript(text: String) {
                    if (!active.get()) return
                    val now = System.currentTimeMillis()
                    if (now - lastTranscriptAtMs > 2500L) userTranscriptBuf.clear()
                    lastTranscriptAtMs = now
                    if (userTranscriptBuf.isNotEmpty()) userTranscriptBuf.append(' ')
                    userTranscriptBuf.append(text.trim())
                    val combined = userTranscriptBuf.toString().takeLast(200)
                    publish(snapshot.copy(caption = "You: $combined"))
                    if (LiveToolsDispatcher.isScreenQuery(combined) && now - lastAutoFrameMs > 2000L) {
                        lastAutoFrameMs = now
                        runCatching {
                            toolExecutor.execute {
                                val a11y = com.zaswix.agent.accessibility.JarvisAccessibilityService.instance ?: return@execute
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && settings.allowScreenshots) {
                                    runCatching {
                                        val (jpeg, _) = a11y.screenshot(maxWidth = 640)
                                        if (active.get()) wsClient.sendImageFrame(jpeg)
                                    }
                                }
                            }
                        }
                    }
                }

                override fun onModelTranscript(text: String) {
                    if (!active.get()) return
                    publish(snapshot.copy(caption = text))
                }

                override fun onToolCall(calls: List<GeminiLiveClient.ToolCall>) {
                    if (!active.get()) return
                    runCatching {
                        toolExecutor.execute {
                            val responses = org.json.JSONArray()
                            for (call in calls) {
                                if (!active.get()) return@execute
                                Log.i(TAG, "Live tool call: ${call.name}(${call.args})")
                                val output = dispatcher.execute(call.name, call.args)
                                responses.put(
                                    org.json.JSONObject()
                                        .put("id", call.id)
                                        .put("name", call.name)
                                        .put("response", org.json.JSONObject().put("output", output)),
                                )
                            }
                            if (active.get()) wsClient.sendToolResponses(responses)
                        }
                    }
                }

                override fun onInterrupted() {
                    flushOutput()
                    userTranscriptBuf.clear()
                    publish(snapshot.copy(state = State.LISTENING, level = 0f))
                }

                override fun onTurnComplete() {
                    userTranscriptBuf.clear()
                    val token = ++speakingResetToken
                    main.postDelayed({
                        if (active.get() && token == speakingResetToken) {
                            publish(snapshot.copy(state = State.LISTENING, level = 0f))
                        }
                    }, 350L)
                }

                override fun onError(message: String, code: Int?) {
                    main.removeCallbacks(setupWatchdog)
                    Log.w(TAG, "Gemini Live error: $message (code=$code)")
                    publish(Snapshot(State.ERROR, error = message, caption = message))
                }

                override fun onClosed() {
                    main.removeCallbacks(setupWatchdog)
                    toolExecutor.shutdownNow()
                    if (active.get()) stop(keepError = snapshot.state == State.ERROR)
                }
            },
        )
        client = wsClient
        Thread({ wsClient.connect() }, "zaswix-live-connect").apply { isDaemon = true; start() }
        return true
    }

    fun sendText(text: String) {
        if (active.get()) client?.sendText(text)
    }

    fun stop(keepError: Boolean = false) {
        val prevError = snapshot.takeIf { keepError && it.state == State.ERROR }
        if (!active.compareAndSet(true, false)) {
            if (!keepError && snapshot.state != State.IDLE) publish(Snapshot(State.IDLE))
            return
        }
        runCatching { client?.close() }
        client = null
        captureThread?.interrupt()
        captureThread = null
        runCatching { aec?.release() }; aec = null
        runCatching { ns?.release() }; ns = null
        runCatching { agc?.release() }; agc = null
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { track?.pause(); track?.flush(); track?.release() }
        track = null
        runCatching { audioManager?.mode = previousAudioMode }
        com.zaswix.agent.service.JarvisService.resumeMicAfterLiveCall()
        publish(prevError ?: Snapshot(State.IDLE))
    }

    private fun initOutputTrack() {
        val minBuf = AudioTrack.getMinBufferSize(
            OUT_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(OUT_RATE / 5)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(OUT_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t
    }

    private fun writeOutput(pcm24k: ByteArray) {
        val t = track ?: return
        runCatching { t.write(pcm24k, 0, pcm24k.size, AudioTrack.WRITE_BLOCKING) }
    }

    private fun flushOutput() {
        val t = track ?: return
        runCatching {
            t.pause()
            t.flush()
            t.play()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicCapture() {
        val minBuf = AudioRecord.getMinBufferSize(
            IN_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(MIC_CHUNK_BYTES * 4)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                IN_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        } catch (e: Throwable) {
            Log.e(TAG, "AudioRecord init failed", e)
            publish(Snapshot(State.ERROR, error = "Microphone unavailable for Live Call."))
            stop()
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            publish(Snapshot(State.ERROR, error = "Could not open microphone for Live Call."))
            stop()
            return
        }
        val sessionId = rec.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        if (NoiseSuppressor.isAvailable()) ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        if (AutomaticGainControl.isAvailable()) agc = runCatching { AutomaticGainControl.create(sessionId)?.apply { enabled = true } }.getOrNull()
        recorder = rec
        rec.startRecording()

        captureThread = Thread({
            val buf = ByteArray(MIC_CHUNK_BYTES)
            while (active.get() && !Thread.currentThread().isInterrupted) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    client?.sendAudioPcm16(buf, n)
                    if (snapshot.state == State.LISTENING) {
                        val lvl = rmsLevel(buf, n)
                        if (lvl > 0.04f) publish(snapshot.copy(level = lvl))
                    }
                }
            }
        }, "zaswix-live-mic").apply { isDaemon = true; start() }
    }

    internal fun rmsLevel(pcm16: ByteArray, length: Int): Float {
        if (length < 2) return 0f
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < length) {
            val sample = (pcm16[i].toInt() and 0xFF) or (pcm16[i + 1].toInt() shl 8)
            val norm = sample.toShort().toDouble() / 32768.0
            sum += norm * norm
            count++
            i += 2
        }
        if (count == 0) return 0f
        return (sqrt(sum / count) * 3.5).toFloat().coerceIn(0f, 1f)
    }
}
