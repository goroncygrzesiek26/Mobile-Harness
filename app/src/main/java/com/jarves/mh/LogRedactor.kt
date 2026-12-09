package com.jarves.mh

/**
 * Redacts credentials, tokens, and API keys from setup logs, crash reports,
 * and clipboard diagnostics before they are written to disk or copied out.
 */
object LogRedactor {
    private const val REDACTED = "[REDACTED]"

    private val replacements: List<Pair<Regex, String>> = listOf(
        // GitHub personal access tokens (classic and fine-grained) and OAuth/installation tokens
        Regex("""\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_]{20,}\b""") to REDACTED,
        Regex("""\bgithub_pat_[A-Za-z0-9_]{20,}\b""") to REDACTED,
        // Provider API keys (OpenAI, Anthropic, OpenRouter, DeepSeek, etc.)
        Regex("""\bsk-(?:proj-|ant-api\d+-|ant-|or-v1-)?[A-Za-z0-9_-]{16,}\b""") to REDACTED,
        // Google AI / Gemini API keys
        Regex("""\bAIza[0-9A-Za-z_-]{30,}\b""") to REDACTED,
        // URL-embedded GitHub or HTTP basic credentials
        Regex("""(x-access-token:)([^@\s]+)(@)""") to "$1$REDACTED$3",
        Regex("""(https?://[^/\s:@]+:)([^@\s]+)(@)""") to "$1$REDACTED$3",
        // HTTP Authorization headers
        Regex("""(?i)(\bBearer\s+)[A-Za-z0-9._~+/=-]{8,}""") to "$1$REDACTED",
        Regex("""(?i)(\bBasic\s+)[A-Za-z0-9+/=]{8,}""") to "$1$REDACTED",
        // Key/value pairs in headers, env vars, or JSON-like logs
        Regex("""(?i)((?<![A-Za-z0-9_-])(?:api[_-]?key|x-api-key|access[_-]?token|auth[_-]?token|refresh[_-]?token|secret[_-]?key|client[_-]?secret|password)\b\s*[:=]\s*["']?)(?!\[REDACTED\])([^\s"',;}{]{8,})(["']?)""") to "$1$REDACTED$3",
    )

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        var result = text
        for ((pattern, replacement) in replacements) {
            result = pattern.replace(result, replacement)
        }
        return result
    }
}
