package com.jarves.mh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRedactorTest {
    @Test
    fun redactsGitHubTokens() {
        val classic = "push failed with ghp_1234567890abcdef1234567890ABCDEF1234 in stderr"
        val fineGrained = "token=github_pat_11AAAAAA0123456789abcdef_0123456789abcdefABCDEF"

        val redactedClassic = LogRedactor.redact(classic)
        val redactedFine = LogRedactor.redact(fineGrained)

        assertFalse(redactedClassic.contains("ghp_"))
        assertTrue(redactedClassic.contains("[REDACTED]"))
        assertFalse(redactedFine.contains("github_pat_"))
        assertTrue(redactedFine.contains("[REDACTED]"))
    }

    @Test
    fun redactsProviderApiKeysAndAuthHeaders() {
        val log = buildString {
            appendLine("OPENAI_API_KEY=sk-proj-abcdefghijklmnopqrstuvwxyz123456")
            appendLine("ANTHROPIC_API_KEY=sk-ant-api03-abcdefghijklmnopqrstuvwxyz123456")
            appendLine("OPENROUTER=sk-or-v1-abcdefghijklmnopqrstuvwxyz123456")
            appendLine("GEMINI=AIzaSyA1234567890abcdefghijklmnopqrstuv")
            appendLine("Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig")
            appendLine("x-api-key: custom-secret-key-value-987654")
        }

        val redacted = LogRedactor.redact(log)

        assertFalse(redacted.contains("sk-proj-"))
        assertFalse(redacted.contains("sk-ant-"))
        assertFalse(redacted.contains("sk-or-v1-"))
        assertFalse(redacted.contains("AIzaSy"))
        assertFalse(redacted.contains("eyJhbGciOi"))
        assertFalse(redacted.contains("custom-secret-key-value-987654"))
        assertTrue(redacted.contains("Authorization: Bearer [REDACTED]"))
        assertTrue(redacted.contains("x-api-key: [REDACTED]"))
    }

    @Test
    fun redactsUrlEmbeddedCredentials() {
        val gitUrl = "fatal: repository 'https://x-access-token:ghp_secret12345678901234567890@github.com/owner/repo.git/' not found"
        val basicUrl = "curl https://alice:supersecretpass@example.com/api"

        val redactedGit = LogRedactor.redact(gitUrl)
        val redactedBasic = LogRedactor.redact(basicUrl)

        assertFalse(redactedGit.contains("ghp_secret"))
        assertTrue(redactedGit.contains("https://x-access-token:[REDACTED]@github.com/owner/repo.git/"))
        assertFalse(redactedBasic.contains("supersecretpass"))
        assertTrue(redactedBasic.contains("https://alice:[REDACTED]@example.com/api"))
    }

    @Test
    fun preservesNormalLogsAndSha256Hashes() {
        val normal = "Downloading johnascode-core-arm64-2026.12.1.tar.zst sha256=a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
        assertEquals(normal, LogRedactor.redact(normal))
    }
}
