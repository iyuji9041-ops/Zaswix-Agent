package com.zaswix.agent.agent

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EmbeddedAgyRuntimeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun parsesValidManifestAndRejectsUnsafeOnes() {
        val validSha = "a".repeat(128)
        val valid = """{"version":"1.6.5","url":"https://storage.googleapis.com/example/cli.tar.gz","sha512":"$validSha"}"""
        val parsed = EmbeddedAgyRuntime.parseManifest(valid)
        assertNotNull(parsed)
        assertEquals("1.6.5", parsed!!.version)
        assertEquals(validSha, parsed.sha512)

        assertNull(EmbeddedAgyRuntime.parseManifest("""{"version":"1.6.5","url":"http://insecure/cli.tar.gz","sha512":"$validSha"}"""))
        assertNull(EmbeddedAgyRuntime.parseManifest("""{"version":"1.6.5","url":"https://example.com/cli.tar.gz","sha512":"short"}"""))
        assertNull(EmbeddedAgyRuntime.parseManifest("""{"version":"","url":"https://example.com/cli.tar.gz","sha512":"$validSha"}"""))
        assertNull(EmbeddedAgyRuntime.parseManifest("not json"))
    }

    @Test fun verifiesSha512Digest() {
        val file = temp.newFile("sample.bin")
        val content = "antigravity-binary-bytes".toByteArray()
        file.writeBytes(content)
        val expected = MessageDigest.getInstance("SHA-512").digest(content)
            .joinToString("") { "%02x".format(it) }
        assertTrue(EmbeddedAgyRuntime.verifySha512(file, expected))
        assertTrue(EmbeddedAgyRuntime.verifySha512(file, expected.uppercase()))
        assertFalse(EmbeddedAgyRuntime.verifySha512(file, "0".repeat(128)))
        assertFalse(EmbeddedAgyRuntime.verifySha512(file, "invalid"))
    }

    @Test fun extractsAgyBinaryFromTarGzArchive() {
        val tarGz = temp.newFile("cli_android_arm64.tar.gz")
        val payload = "#!/bin/sh\necho ok\n".toByteArray()
        TarArchiveOutputStream(GzipCompressorOutputStream(FileOutputStream(tarGz))).use { tar ->
            val other = TarArchiveEntry("README.txt").apply { size = 4L }
            tar.putArchiveEntry(other)
            tar.write("info".toByteArray())
            tar.closeArchiveEntry()

            val bin = TarArchiveEntry("antigravity").apply {
                size = payload.size.toLong()
                mode = 0b111_101_101
            }
            tar.putArchiveEntry(bin)
            tar.write(payload)
            tar.closeArchiveEntry()
        }

        val outFile = File(temp.root, "bin/agy")
        EmbeddedAgyRuntime.extractAgyBinary(tarGz, outFile)
        assertTrue(outFile.exists())
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test fun extractsGoogleOAuthUrlOnly() {
        val line = "  https://accounts.google.com/o/oauth2/auth?client_id=abc&state=xyz  "
        assertEquals(
            "https://accounts.google.com/o/oauth2/auth?client_id=abc&state=xyz",
            EmbeddedAgyRuntime.extractOAuthUrl(line),
        )
        assertNull(EmbeddedAgyRuntime.extractOAuthUrl("Opening http://localhost:1235/auth"))
        assertNull(EmbeddedAgyRuntime.extractOAuthUrl("Visit https://evil.example/o/oauth2/auth"))
    }

    @Test fun parsesRealAgyStreamJsonEventsAndSkipsNoise() {
        assertNull(EmbeddedAgyRuntime.parseNdjsonLine("ERROR: logging before google.Init: Initialized timezone"))

        val init = EmbeddedAgyRuntime.parseNdjsonLine("""{"event":"init","conversation_id":"conv-1"}""")
        assertTrue(init is EmbeddedAgyRuntime.NdjsonEvent.Init)
        assertEquals("conv-1", (init as EmbeddedAgyRuntime.NdjsonEvent.Init).conversationId)

        val delta = EmbeddedAgyRuntime.parseNdjsonLine(
            """{"event":"step_update","step_update":{"conversation_id":"conv-1","step_index":1,"state":"ACTIVE","step_type":"agent_response","text_delta":"Namaste "}}""",
        )
        assertTrue(delta is EmbeddedAgyRuntime.NdjsonEvent.Delta)
        assertEquals("Namaste ", (delta as EmbeddedAgyRuntime.NdjsonEvent.Delta).textDelta)

        assertNull(
            EmbeddedAgyRuntime.parseNdjsonLine(
                """{"event":"step_update","step_update":{"conversation_id":"conv-1","step_index":0,"state":"DONE","step_type":"user_input"}}""",
            ),
        )

        val result = EmbeddedAgyRuntime.parseNdjsonLine(
            """{"event":"result","result":{"conversation_id":"conv-1","status":"SUCCESS","response":"Namaste ji!\n"}}""",
        )
        assertTrue(result is EmbeddedAgyRuntime.NdjsonEvent.Result)
        val r = result as EmbeddedAgyRuntime.NdjsonEvent.Result
        assertEquals("SUCCESS", r.status)
        assertEquals("Namaste ji!\n", r.response)

        val err = EmbeddedAgyRuntime.parseNdjsonLine("""{"event":"error","error":"not logged in"}""")
        assertTrue(err is EmbeddedAgyRuntime.NdjsonEvent.Error)
        assertEquals("not logged in", (err as EmbeddedAgyRuntime.NdjsonEvent.Error).message)
    }

    @Test fun buildsIsolatedPrivateEnvironment() {
        val home = File(temp.root, "agy-home")
        val tmp = File(temp.root, "agy-tmp")
        val env = EmbeddedAgyRuntime.buildEnv(home, tmp)
        assertEquals(home.absolutePath, env["HOME"])
        assertEquals(home.absolutePath, env["USERPROFILE"])
        assertEquals(tmp.absolutePath, env["TMPDIR"])
        assertTrue(env["PATH"]!!.startsWith(File(home, ".local/bin").absolutePath))
        assertEquals("1", env["AGY_NO_UPDATE_PROMPT"])
        assertEquals("1", env["CI"])
    }

    @Test fun parsesModelsUsageAndTokenStats() {
        val modelsOut = """
            ERROR: logging before google.Init: Initialized timezone
            Available models:
            - gemini-2.5-pro    Recommended
            * claude-sonnet-4.6
        """.trimIndent()
        assertEquals(listOf("gemini-2.5-pro", "claude-sonnet-4.6"), EmbeddedAgyRuntime.parseModelsOutput(modelsOut))

        val usageOut = "ERROR: logging before google.Init: tz\n\u001B[32mQuota remaining: 82%\u001B[0m\nResets in 3h 14m\n"
        assertEquals("Quota remaining: 82%\nResets in 3h 14m", EmbeddedAgyRuntime.parseUsageOutput(usageOut))

        val resultLine = """{"event":"result","result":{"conversation_id":"c1","status":"SUCCESS","response":"OK\n","usage":{"input_tokens":100,"output_tokens":20,"thinking_tokens":15,"total_tokens":135}}}"""
        val ev = EmbeddedAgyRuntime.parseNdjsonLine(resultLine) as EmbeddedAgyRuntime.NdjsonEvent.Result
        assertNotNull(ev.usage)
        assertEquals(100L, ev.usage!!.lastInput)
        assertEquals(20L, ev.usage!!.lastOutput)
        assertEquals(15L, ev.usage!!.lastThinking)
        assertEquals(135L, ev.usage!!.lastTotal)
    }
}
