package com.zaswix.agent.agent

import android.content.Context
import android.os.Build
import com.zaswix.agent.ai.ProviderModels
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class AgyAuthState(
    val hasValidAuth: Boolean,
    val uiMessage: String = "",
)

data class AgyTokenStats(
    val lastInput: Long = 0L,
    val lastOutput: Long = 0L,
    val lastThinking: Long = 0L,
    val lastTotal: Long = 0L,
    val lifetimeTotal: Long = 0L,
)

data class AgyChatResult(
    val conversationId: String,
    val text: String,
    val status: String,
)

/** Minimal runner interface so [AntigravitySession] stays pure and unit-testable. */
interface AgyRunner {
    fun chat(
        requestId: String,
        prompt: String,
        conversationId: String?,
        model: String,
        effort: String = "",
        isCancelled: () -> Boolean,
        onDelta: (String) -> Unit,
    ): AgyChatResult

    fun cancel(requestId: String)
}

/**
 * Manages the standalone Bionic `android_arm64` Antigravity CLI (`agy`) directly inside Jarvis's
 * private app storage — no separate Termux app, no Python bridge, and no localhost port required.
 *
 * Requires `targetSdk = 28` so Android permits executing binaries from `filesDir`.
 */
class EmbeddedAgyRuntime(
    context: Context,
    private val http: OkHttpClient = defaultHttp,
) : AgyRunner {

    data class Manifest(
        val version: String,
        val url: String,
        val sha512: String,
    )

    sealed class NdjsonEvent {
        data class Init(val conversationId: String) : NdjsonEvent()
        data class Delta(val conversationId: String, val textDelta: String) : NdjsonEvent()
        data class Result(
            val conversationId: String,
            val status: String,
            val response: String,
            val usage: AgyTokenStats? = null,
        ) : NdjsonEvent()
        data class Error(val message: String) : NdjsonEvent()
    }

    private val appContext = context.applicationContext
    private val statsPrefs = appContext.getSharedPreferences("jarvis_agy", Context.MODE_PRIVATE)
    val agyHome = File(appContext.filesDir, "agy-home")
    private val binDir = File(agyHome, ".local/bin")
    private val workspaceDir = File(agyHome, "workspace")
    private val tmpDir = File(appContext.cacheDir, "agy-tmp")
    val binaryFile = File(binDir, "agy")
    private val versionFile = File(agyHome, ".installed-version")

    private val installCancelled = AtomicBoolean(false)
    @Volatile private var installing = false
    @Volatile private var loginProcess: Process? = null
    @Volatile private var activeChatId: String? = null
    @Volatile private var activeChatProcess: Process? = null
    @Volatile private var cachedAuth: AgyAuthState? = null
    @Volatile private var cachedAuthAtMs: Long = 0L

    fun isSupported(): Boolean = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }

    fun isInstalled(): Boolean =
        binaryFile.isFile && binaryFile.canExecute() && binaryFile.length() > MIN_BINARY_BYTES

    fun isInstalling(): Boolean = installing

    fun installedVersion(): String? =
        versionFile.takeIf { it.isFile }?.runCatching { readText().trim() }?.getOrNull()?.takeIf { it.isNotEmpty() }

    fun invalidateAuthCache() {
        cachedAuth = null
        cachedAuthAtMs = 0L
    }

    fun cancelInstall() {
        installCancelled.set(true)
    }

    fun cancelLogin() {
        val proc = loginProcess
        loginProcess = null
        runCatching { proc?.destroyForcibly() }
    }

    override fun cancel(requestId: String) {
        if (activeChatId == requestId) {
            val proc = activeChatProcess
            activeChatProcess = null
            activeChatId = null
            runCatching { proc?.destroyForcibly() }
        }
    }

    private fun ensureDirs() {
        for (dir in listOf(agyHome, binDir, workspaceDir, tmpDir)) {
            if (!dir.exists() && !dir.mkdirs()) {
                throw IOException("Could not create ${dir.name} directory.")
            }
        }
        makeOwnerOnly(agyHome)
        makeOwnerOnly(workspaceDir)
        makeOwnerOnly(tmpDir)
    }

    /** Downloads the latest official `android_arm64` binary, verifies SHA-512, and installs atomically. */
    fun install(onProgress: (percent: Int, message: String) -> Unit): Result<String> {
        if (!isSupported()) {
            return Result.failure(IOException("Antigravity needs a 64-bit ARM (arm64-v8a) phone."))
        }
        if (installing) {
            return Result.failure(IOException("Antigravity is already downloading."))
        }
        installing = true
        installCancelled.set(false)
        var partFile: File? = null
        var extractedFile: File? = null
        return try {
            ensureDirs()
            if (appContext.filesDir.usableSpace < MIN_FREE_BYTES) {
                throw IOException("Not enough storage space. Free at least 500 MB and try again.")
            }
            onProgress(2, "Checking latest Antigravity release…")
            val manifest = fetchManifest()
            if (installCancelled.get()) throw IOException("Download cancelled.")

            partFile = File(tmpDir, "cli_android_arm64.tar.gz.part")
            if (partFile.exists()) partFile.delete()
            downloadFile(manifest.url, partFile) { pct, downloaded, total ->
                val dlMb = downloaded / (1024 * 1024)
                val totMb = if (total > 0) " / ${total / (1024 * 1024)} MB" else " MB"
                onProgress(5 + (pct * 75 / 100), "Downloading Antigravity… ${dlMb}$totMb")
            }
            if (installCancelled.get()) throw IOException("Download cancelled.")

            onProgress(84, "Verifying download…")
            if (!verifySha512(partFile, manifest.sha512)) {
                throw IOException("Downloaded file failed SHA-512 verification. Please retry.")
            }
            if (installCancelled.get()) throw IOException("Download cancelled.")

            onProgress(90, "Installing Antigravity…")
            extractedFile = File(binDir, "agy.new")
            if (extractedFile.exists()) extractedFile.delete()
            extractAgyBinary(partFile, extractedFile)
            extractedFile.setReadable(false, false)
            extractedFile.setWritable(false, false)
            extractedFile.setExecutable(false, false)
            extractedFile.setReadable(true, true)
            extractedFile.setWritable(true, true)
            extractedFile.setExecutable(true, true)

            if (!extractedFile.renameTo(binaryFile)) {
                if (binaryFile.exists()) binaryFile.delete()
                if (!extractedFile.renameTo(binaryFile)) {
                    throw IOException("Failed to place Antigravity binary.")
                }
            }
            extractedFile = null
            versionFile.writeText(manifest.version)
            partFile.delete()
            partFile = null
            invalidateAuthCache()
            onProgress(100, "Antigravity ${manifest.version} installed.")
            Result.success(manifest.version)
        } catch (e: Exception) {
            Result.failure(if (e is IOException) e else IOException(e.message ?: "Install failed.", e))
        } finally {
            partFile?.takeIf { it.exists() }?.delete()
            extractedFile?.takeIf { it.exists() }?.delete()
            installing = false
        }
    }

    private fun fetchManifest(): Manifest {
        val req = Request.Builder().url(MANIFEST_URL).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Could not fetch Antigravity manifest (HTTP ${resp.code}).")
            }
            val body = resp.body?.string().orEmpty()
            return parseManifest(body) ?: throw IOException("Invalid Antigravity release manifest.")
        }
    }

    private fun downloadFile(
        url: String,
        dest: File,
        onBytes: (percent: Int, downloaded: Long, total: Long) -> Unit,
    ) {
        val req = Request.Builder().url(url).get().build()
        downloadHttp.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("Download failed (HTTP ${resp.code}).")
            }
            val body = resp.body ?: throw IOException("Empty download response.")
            val total = body.contentLength()
            var downloaded = 0L
            var lastReported = -1
            body.byteStream().use { input ->
                FileOutputStream(dest).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (installCancelled.get()) throw IOException("Download cancelled.")
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        val pct = if (total > 0) ((downloaded * 100) / total).toInt().coerceIn(0, 100) else 0
                        if (pct != lastReported && (total <= 0 || pct % 2 == 0 || pct == 100)) {
                            lastReported = pct
                            onBytes(pct, downloaded, total)
                        }
                    }
                    out.flush()
                }
            }
        }
    }

    fun authStatus(forceRefresh: Boolean = false): AgyAuthState {
        if (!isInstalled()) {
            return AgyAuthState(false, "Antigravity is not installed yet.")
        }
        val now = System.currentTimeMillis()
        val cached = cachedAuth
        if (!forceRefresh && cached != null && now - cachedAuthAtMs < AUTH_CACHE_MS) {
            return cached
        }
        val state = runCatching { checkAuthViaUsage() }.getOrElse {
            AgyAuthState(false, "Sign in with Google to activate.")
        }
        cachedAuth = state
        cachedAuthAtMs = now
        return state
    }

    private fun checkAuthViaUsage(): AgyAuthState {
        ensureDirs()
        val proc = startProcess(listOf(binaryFile.absolutePath, "usage"))
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (output.length < 4096) output.append(line).append('\n')
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = proc.waitFor(AUTH_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            return AgyAuthState(false, "Auth check timed out. Try signing in again.")
        }
        reader.join(1000)
        val text = output.toString()
        val lower = text.lowercase()
        val needsLogin = lower.contains("not logged in") ||
            lower.contains("not signed in") ||
            lower.contains("please login") ||
            lower.contains("please sign in") ||
            lower.contains("agy login") ||
            lower.contains("unauthenticated")
        return if (proc.exitValue() == 0 && !needsLogin) {
            AgyAuthState(true, "Signed in with Google")
        } else {
            AgyAuthState(false, "Sign in with Google to activate.")
        }
    }

    /**
     * Runs `agy login` directly inside Jarvis so the OS doesn't kill an external Termux app while
     * the user signs in via the browser. Invokes [onUrl] once with the Google OAuth URL.
     */
    fun startLogin(onUrl: (String) -> Unit, onComplete: (Result<Unit>) -> Unit) {
        cancelLogin()
        Thread({
            var proc: Process? = null
            try {
                if (!isInstalled()) throw IOException("Install Antigravity first.")
                ensureDirs()
                proc = startProcess(listOf(binaryFile.absolutePath, "login"))
                loginProcess = proc
                var urlSent = false
                val reader = Thread {
                    runCatching {
                        proc.inputStream.bufferedReader().forEachLine { line ->
                            if (!urlSent) {
                                val url = extractOAuthUrl(line)
                                if (url != null) {
                                    urlSent = true
                                    onUrl(url)
                                }
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }

                val finished = proc.waitFor(LOGIN_TIMEOUT_SEC, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    throw IOException("Sign-in timed out. Please try again.")
                }
                reader.join(1000)
                invalidateAuthCache()
                if (proc.exitValue() == 0) {
                    onComplete(Result.success(Unit))
                } else {
                    onComplete(Result.failure(IOException("Sign-in didn't finish. Please try again.")))
                }
            } catch (e: Exception) {
                invalidateAuthCache()
                onComplete(Result.failure(if (e is IOException) e else IOException(e.message ?: "Sign-in failed.", e)))
            } finally {
                if (loginProcess === proc) loginProcess = null
            }
        }, "jarvis-agy-login").apply { isDaemon = true }.start()
    }

    fun logout(): Result<Unit> = runCatching {
        if (!isInstalled()) return@runCatching
        ensureDirs()
        val proc = startProcess(listOf(binaryFile.absolutePath, "logout"))
        val finished = proc.waitFor(AUTH_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!finished) proc.destroyForcibly()
        invalidateAuthCache()
    }

    fun saveScreenshot(jpeg: ByteArray): String? = runCatching {
        ensureDirs()
        val file = File(workspaceDir, "screen.jpg")
        file.writeBytes(jpeg)
        file.absolutePath
    }.getOrNull()

    fun tokenStats(): AgyTokenStats = AgyTokenStats(
        lastInput = statsPrefs.getLong("last_input", 0L),
        lastOutput = statsPrefs.getLong("last_output", 0L),
        lastThinking = statsPrefs.getLong("last_thinking", 0L),
        lastTotal = statsPrefs.getLong("last_total", 0L),
        lifetimeTotal = statsPrefs.getLong("lifetime_total", 0L),
    )

    private fun recordUsage(u: AgyTokenStats) {
        val total = statsPrefs.getLong("lifetime_total", 0L) + u.lastTotal
        statsPrefs.edit()
            .putLong("last_input", u.lastInput)
            .putLong("last_output", u.lastOutput)
            .putLong("last_thinking", u.lastThinking)
            .putLong("last_total", u.lastTotal)
            .putLong("lifetime_total", total)
            .apply()
    }

    private fun runQuickCommand(vararg args: String): Result<String> = runCatching {
        if (!isInstalled()) throw IOException("Install Antigravity first.")
        ensureDirs()
        val proc = startProcess(listOf(binaryFile.absolutePath) + args)
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    if (out.length < 16_384) out.append(line).append('\n')
                }
            }
        }.apply { isDaemon = true; start() }
        val finished = proc.waitFor(AUTH_TIMEOUT_SEC, TimeUnit.SECONDS)
        if (!finished) {
            proc.destroyForcibly()
            throw IOException("Command timed out.")
        }
        reader.join(1000)
        val text = out.toString()
        if (proc.exitValue() != 0) {
            throw IOException(friendlyError(stripCliNoise(text).ifBlank { "Command failed (exit ${proc.exitValue()})." }))
        }
        text
    }

    /** Lists available model IDs from `agy models`. */
    fun fetchModels(): Result<List<String>> = runQuickCommand("models").map { parseModelsOutput(it) }

    /** Reads live quota / reset time output from `agy usage`. */
    fun fetchUsage(): Result<String> = runQuickCommand("usage").map { parseUsageOutput(it) }

    override fun chat(
        requestId: String,
        prompt: String,
        conversationId: String?,
        model: String,
        effort: String,
        isCancelled: () -> Boolean,
        onDelta: (String) -> Unit,
    ): AgyChatResult {
        if (!isInstalled()) {
            throw IOException("Antigravity isn't installed yet. Open Models to install and sign in.")
        }
        ensureDirs()
        val cmd = buildList {
            add(binaryFile.absolutePath)
            add("-p")
            add(prompt)
            add("--output-format")
            add("stream-json")
            add("--mode")
            add("auto")
            val safeConv = conversationId?.trim().orEmpty()
            if (safeConv.isNotEmpty() && SAFE_ID.matches(safeConv)) {
                add("--conversation")
                add(safeConv)
            }
            val safeModel = model.trim()
            if (safeModel.isNotEmpty() && !ProviderModels.isAuto(safeModel) && SAFE_ID.matches(safeModel)) {
                add("--model")
                add(safeModel)
            }
            val safeEffort = effort.trim().lowercase()
            if (safeEffort in VALID_EFFORTS) {
                add("--effort")
                add(safeEffort)
            }
        }

        val proc = startProcess(cmd)
        activeChatId = requestId
        activeChatProcess = proc

        var convId = conversationId.orEmpty()
        val accumulated = StringBuilder()
        var finalText: String? = null
        var finalStatus = "SUCCESS"
        var streamError: String? = null
        val noiseTail = StringBuilder()
        val timedOut = AtomicBoolean(false)

        val watchdog = Thread({
            try {
                if (!proc.waitFor(CHAT_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    timedOut.set(true)
                    proc.destroyForcibly()
                }
            } catch (_: InterruptedException) {
            }
        }, "jarvis-agy-timeout").apply { isDaemon = true; start() }

        try {
            proc.inputStream.bufferedReader().use { reader ->
                while (true) {
                    if (isCancelled()) {
                        proc.destroyForcibly()
                        break
                    }
                    val raw = reader.readLine() ?: break
                    when (val ev = parseNdjsonLine(raw)) {
                        is NdjsonEvent.Init -> {
                            if (ev.conversationId.isNotBlank()) convId = ev.conversationId
                        }
                        is NdjsonEvent.Delta -> {
                            if (ev.conversationId.isNotBlank()) convId = ev.conversationId
                            if (ev.textDelta.isNotEmpty()) {
                                accumulated.append(ev.textDelta)
                                onDelta(ev.textDelta)
                            }
                        }
                        is NdjsonEvent.Result -> {
                            if (ev.conversationId.isNotBlank()) convId = ev.conversationId
                            finalStatus = ev.status
                            if (ev.response.isNotEmpty()) finalText = ev.response
                            ev.usage?.let { recordUsage(it) }
                        }
                        is NdjsonEvent.Error -> {
                            streamError = ev.message
                        }
                        null -> {
                            if (raw.isNotBlank() && noiseTail.length < 1000) {
                                noiseTail.append(raw.trim()).append(' ')
                            }
                        }
                    }
                }
            }
            val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (isCancelled()) return AgyChatResult(convId, "", "CANCELLED")
            if (timedOut.get()) throw IOException("Antigravity took too long to answer.")
            if (streamError != null) throw IOException(friendlyError(streamError!!))
            val text = (finalText ?: accumulated.toString()).trim()
            if (finalStatus.equals("ERROR", ignoreCase = true) || finalStatus.equals("FAILED", ignoreCase = true)) {
                throw IOException(friendlyError(text.ifBlank { "Antigravity returned status $finalStatus." }))
            }
            if (exitCode != 0 && text.isEmpty()) {
                val hint = noiseTail.toString().trim()
                throw IOException(friendlyError(hint.ifBlank { "Antigravity exited with code $exitCode." }))
            }
            return AgyChatResult(convId, text, finalStatus)
        } finally {
            watchdog.interrupt()
            runCatching { proc.destroy() }
            if (activeChatId == requestId) {
                activeChatId = null
                activeChatProcess = null
            }
        }
    }

    private fun startProcess(cmd: List<String>): Process {
        val pb = ProcessBuilder(cmd)
            .directory(workspaceDir)
            .redirectErrorStream(true)
        pb.environment().putAll(buildEnv(agyHome, tmpDir))
        val proc = pb.start()
        // Close stdin immediately so agy can never block waiting for interactive input.
        runCatching { proc.outputStream.close() }
        return proc
    }

    private fun friendlyError(raw: String): String {
        val lower = raw.lowercase()
        if (lower.contains("not logged in") || lower.contains("not signed in") ||
            lower.contains("agy login") || lower.contains("unauthenticated")
        ) {
            invalidateAuthCache()
            return "Sign in with Google under Models → Antigravity first."
        }
        return raw.take(260)
    }

    private fun makeOwnerOnly(dir: File) {
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
    }

    companion object {
        const val MANIFEST_URL =
            "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/android_arm64.json"
        private const val MIN_BINARY_BYTES = 1_000_000L
        private const val MIN_FREE_BYTES = 500L * 1024 * 1024
        private const val AUTH_CACHE_MS = 60_000L
        private const val AUTH_TIMEOUT_SEC = 12L
        private const val LOGIN_TIMEOUT_SEC = 300L
        private const val CHAT_TIMEOUT_SEC = 120L

        private val VALID_EFFORTS = setOf("none", "low", "medium", "high", "xhigh", "max")
        private val ANSI = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
        private val HEX_128 = Regex("^[0-9a-fA-F]{128}$")
        private val SAFE_ID = Regex("^[A-Za-z0-9._-]+$")
        private val OAUTH_URL = Regex("""https://accounts\.google\.com/[^\s"'<>]+""")

        private val defaultHttp = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(false)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()

        private val downloadHttp = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()

        @Volatile private var instance: EmbeddedAgyRuntime? = null
        @Volatile private var appContext: Context? = null

        fun init(context: Context): EmbeddedAgyRuntime {
            val ctx = context.applicationContext
            appContext = ctx
            return get(ctx)
        }

        fun get(context: Context): EmbeddedAgyRuntime =
            instance ?: synchronized(this) {
                instance ?: EmbeddedAgyRuntime(context.applicationContext).also { instance = it }
            }

        fun current(): EmbeddedAgyRuntime? = instance ?: appContext?.let { get(it) }

        fun buildEnv(home: File, tmp: File): Map<String, String> = mapOf(
            "HOME" to home.absolutePath,
            "USERPROFILE" to home.absolutePath,
            "TMPDIR" to tmp.absolutePath,
            "PATH" to "${File(home, ".local/bin").absolutePath}:${File(home, ".gemini/bin").absolutePath}:/system/bin:/system/xbin",
            "CI" to "1",
            "AGY_NO_UPDATE_PROMPT" to "1",
            "DEBIAN_FRONTEND" to "noninteractive",
            "NO_COLOR" to "1",
        )

        fun parseManifest(jsonText: String): Manifest? {
            val json = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
            val version = json.optString("version").trim()
            val url = json.optString("url").trim()
            val sha512 = json.optString("sha512").trim()
            if (version.isEmpty() || !url.startsWith("https://") || !HEX_128.matches(sha512)) {
                return null
            }
            return Manifest(version, url, sha512.lowercase())
        }

        fun verifySha512(file: File, expectedHex: String): Boolean {
            if (!HEX_128.matches(expectedHex.trim())) return false
            val md = MessageDigest.getInstance("SHA-512")
            FileInputStream(file).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            return MessageDigest.isEqual(actual.toByteArray(), expectedHex.trim().lowercase().toByteArray())
        }

        fun extractAgyBinary(tarGz: File, outFile: File) {
            outFile.parentFile?.mkdirs()
            TarArchiveInputStream(GzipCompressorInputStream(BufferedInputStream(FileInputStream(tarGz)))).use { tar ->
                while (true) {
                    val entry = tar.nextEntry ?: break
                    if (entry.isDirectory) continue
                    val name = entry.name.trim().removePrefix("./")
                    if (name == "antigravity" || name == "agy" || name.endsWith("/antigravity") || name.endsWith("/agy")) {
                        FileOutputStream(outFile).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = tar.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                        return
                    }
                }
            }
            throw IOException("Antigravity binary not found inside archive.")
        }

        fun extractOAuthUrl(line: String): String? =
            OAUTH_URL.find(line)?.value?.trimEnd('.', ',', ')', ']')

        fun stripCliNoise(raw: String): String = raw
            .replace(ANSI, "")
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("ERROR: logging before google.Init:") }
            .joinToString("\n")

        fun parseModelsOutput(raw: String): List<String> {
            val cleaned = stripCliNoise(raw)
            val ids = LinkedHashSet<String>()
            cleaned.lineSequence().forEach { line ->
                if (line.startsWith("Available") || line.startsWith("Model") && line.contains("ID", ignoreCase = true) ||
                    line.startsWith("---") || line.startsWith("===")
                ) return@forEach
                val token = line.trimStart('*', '-', '•', ' ', '\t')
                    .split(Regex("""\s+"""))
                    .firstOrNull()
                    ?.trim()
                    .orEmpty()
                if (token.length >= 2 && SAFE_ID.matches(token) && token.any { it.isLetter() } &&
                    token.lowercase() !in setOf("usage:", "models", "default", "alias", "name", "id")
                ) {
                    ids += token
                }
            }
            return ids.toList()
        }

        fun parseUsageOutput(raw: String): String = stripCliNoise(raw)

        fun parseNdjsonLine(raw: String): NdjsonEvent? {
            val line = raw.trim()
            if (!line.startsWith("{")) return null
            val ev = runCatching { JSONObject(line) }.getOrNull() ?: return null
            return when (ev.optString("event")) {
                "init" -> NdjsonEvent.Init(ev.optString("conversation_id"))
                "step_update" -> {
                    val su = ev.optJSONObject("step_update") ?: return null
                    if (su.optString("step_type") != "agent_response") return null
                    NdjsonEvent.Delta(
                        conversationId = su.optString("conversation_id"),
                        textDelta = su.optString("text_delta"),
                    )
                }
                "result" -> {
                    val r = ev.optJSONObject("result") ?: return null
                    val u = r.optJSONObject("usage")
                    val stats = if (u != null) {
                        val inp = u.optLong("input_tokens", 0L)
                        val out = u.optLong("output_tokens", 0L)
                        val think = u.optLong("thinking_tokens", 0L)
                        val tot = u.optLong("total_tokens", inp + out + think)
                        AgyTokenStats(
                            lastInput = inp,
                            lastOutput = out,
                            lastThinking = think,
                            lastTotal = tot,
                        )
                    } else null
                    NdjsonEvent.Result(
                        conversationId = r.optString("conversation_id"),
                        status = r.optString("status", "SUCCESS"),
                        response = r.optString("response"),
                        usage = stats,
                    )
                }
                "error" -> NdjsonEvent.Error(ev.optString("error").ifBlank { "Antigravity error." })
                else -> null
            }
        }
    }
}
