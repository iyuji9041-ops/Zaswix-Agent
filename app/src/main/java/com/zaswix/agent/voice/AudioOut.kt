package com.zaswix.agent.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

/**
 * The speaker output shared by every voice that produces raw audio (Kokoro and the cloud voices):
 * one 24 kHz stream, with interruption and a loudness timeline the island can follow.
 *
 * Usage: call [interrupt] on the calling thread (it stops whatever is playing and returns a ticket),
 * then on a worker thread create a [Playback] with that ticket and [Playback.write] audio into it.
 * A newer [interrupt] or [stop] makes older playbacks refuse further audio.
 */
object AudioOut {
    const val SAMPLE_RATE = 24000

    private val generation = AtomicInteger()
    @Volatile private var track: AudioTrack? = null

    /** Diagnostics: samples sent to the speaker for the most recent utterance. */
    @Volatile var lastSamplesPlayed = 0L
        private set

    /** Loudness of queued speech over time (one value per 20 ms). */
    private class Envelope(val startMs: Long, val levels: FloatArray)
    private val envelopes = CopyOnWriteArrayList<Envelope>()

    /** Stops anything playing and returns a ticket for the next utterance. */
    fun interrupt(): Int {
        val gen = generation.incrementAndGet()
        envelopes.clear()
        release()
        return gen
    }

    fun stop() { interrupt() }

    fun isCurrent(ticket: Int) = generation.get() == ticket

    /** How loud the speech playing right now is, 0..1. */
    fun level(): Float {
        val now = SystemClock.elapsedRealtime()
        for (e in envelopes) {
            val i = ((now - e.startMs) / 20).toInt()
            if (i in e.levels.indices) return e.levels[i]
        }
        return 0f
    }

    /** Frees the speaker; it's recreated cleanly on the next utterance so no stale buffer pops play. */
    @Synchronized
    fun release() {
        val old = track
        track = null
        if (old != null) {
            runCatching { old.pause() }
            runCatching { old.flush() }
            runCatching { old.release() }
        }
    }

    /** One utterance. Not thread-safe: use it from a single worker thread. */
    class Playback(private val ticket: Int) {
        private var endAt = 0L
        private var started = false
        private val out = createTrack()

        init { if (isCurrent(ticket)) lastSamplesPlayed = 0 }

        /** Plays [samples] (24 kHz mono floats). Returns false once this speech has been interrupted. */
        fun write(samples: FloatArray): Boolean {
            if (!isCurrent(ticket)) return false
            if (samples.isEmpty()) return true
            val firstChunk = !started
            val pcm = ShortArray(samples.size) { i ->
                var s = samples[i].coerceIn(-1f, 1f)
                // Tiny 5 ms fade-in on first chunk eliminates start-of-track pop/buzz clicks.
                if (firstChunk && i < FADE_SAMPLES) {
                    s *= i.toFloat() / FADE_SAMPLES
                }
                (s * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            }
            if (firstChunk) { out.play(); started = true }
            recordEnvelope(maxOf(endAt, SystemClock.elapsedRealtime()), samples)
            out.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            lastSamplesPlayed += samples.size
            val now = SystemClock.elapsedRealtime()
            endAt = maxOf(endAt, now) + samples.size * 1000L / SAMPLE_RATE
            return isCurrent(ticket)
        }

        /** Plays 16-bit little-endian PCM at [rate] Hz, resampled to the speaker's rate. */
        fun writePcm16(bytes: ByteArray, length: Int, rate: Int): Boolean {
            val n = length / 2
            val samples = FloatArray(n) { i ->
                ((bytes[2 * i].toInt() and 0xFF) or (bytes[2 * i + 1].toInt() shl 8)).toShort() / 32768f
            }
            return write(if (rate == SAMPLE_RATE) samples else resample(samples, rate))
        }

        /** Waits until everything written has been heard (or the speech is interrupted), then releases cleanly. */
        fun finish() {
            if (!started) {
                releaseIfCurrent()
                return
            }
            while (isCurrent(ticket) && SystemClock.elapsedRealtime() < endAt + 120) Thread.sleep(20)
            if (isCurrent(ticket)) runCatching { out.stop() }
            releaseIfCurrent()
        }

        private fun releaseIfCurrent() {
            synchronized(AudioOut) {
                if (track === out) {
                    track = null
                    runCatching { out.release() }
                } else {
                    runCatching { out.release() }
                }
            }
        }
    }

    private const val FADE_SAMPLES = SAMPLE_RATE / 200 // 5 ms @ 24 kHz

    private fun resample(x: FloatArray, from: Int): FloatArray {
        val ratio = from.toDouble() / SAMPLE_RATE
        val n = (x.size / ratio).toInt()
        return FloatArray(n) { i ->
            val pos = i * ratio
            val j = pos.toInt()
            val f = (pos - j).toFloat()
            val a = x[j.coerceAtMost(x.size - 1)]
            val b = x[(j + 1).coerceAtMost(x.size - 1)]
            a + (b - a) * f
        }
    }

    private fun recordEnvelope(startMs: Long, samples: FloatArray) {
        val step = SAMPLE_RATE / 50 // 20 ms
        val levels = FloatArray((samples.size + step - 1) / step) { i ->
            var sum = 0f
            val end = minOf(samples.size, (i + 1) * step)
            for (j in i * step until end) sum += samples[j] * samples[j]
            (sqrt(sum / (end - i * step)) * 6f).coerceAtMost(1f)
        }
        val now = SystemClock.elapsedRealtime()
        envelopes.removeAll { it.startMs + it.levels.size * 20L < now - 1000 }
        envelopes += Envelope(startMs, levels)
    }

    @Synchronized
    private fun createTrack(): AudioTrack {
        release()
        val minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minBuf, SAMPLE_RATE * 2 / 4)) // ~250 ms @ 16-bit mono
            .build()
        track = t
        return t
    }
}
