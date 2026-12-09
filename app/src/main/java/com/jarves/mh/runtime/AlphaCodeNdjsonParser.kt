package com.jarves.mh.runtime

import org.json.JSONObject

/**
 * Parsed representation of one line emitted by `alphacode run --ndjson`.
 *
 * Because Mobile Harness merges stdout and stderr into a single capture file,
 * non-JSON lines are returned as [AlphaCodeEvent.NonJson] so the bridge can
 * route them to diagnostics / [com.jarves.mh.model.RuntimeEvent.RuntimeLog].
 */
sealed interface AlphaCodeEvent {
    data class Start(val sessionId: String, val provider: String) : AlphaCodeEvent
    data class TextDelta(val text: String) : AlphaCodeEvent
    data class TextReplace(val text: String) : AlphaCodeEvent
    data class ToolStart(val id: String, val name: String) : AlphaCodeEvent
    data class ToolInput(val delta: String) : AlphaCodeEvent
    data class ToolExec(val id: String, val name: String) : AlphaCodeEvent
    data class ToolDone(
        val id: String,
        val name: String,
        val output: String,
        val error: String?,
    ) : AlphaCodeEvent
    data class Session(val sessionId: String) : AlphaCodeEvent
    data class Error(val message: String, val retryAfterSecs: Long? = null) : AlphaCodeEvent
    data class Done(
        val sessionId: String,
        val provider: String,
        val text: String,
    ) : AlphaCodeEvent
    data object Interrupted : AlphaCodeEvent
    data class Log(val title: String, val detail: String) : AlphaCodeEvent
    data class NonJson(val line: String) : AlphaCodeEvent
    data object Ignored : AlphaCodeEvent
}

/**
 * Pure, stateless NDJSON parser for AlphaCode headless output (`alphacode run --ndjson`).
 */
object AlphaCodeNdjsonParser {
    private const val MAX_SUMMARY_CHARS = 240
    private val PREFERRED_INPUT_KEYS = listOf(
        "command",
        "cmd",
        "file_path",
        "path",
        "pattern",
        "query",
        "url",
        "description",
    )

    fun parseLine(rawLine: String): AlphaCodeEvent {
        val trimmed = rawLine.trim()
        if (trimmed.isEmpty()) return AlphaCodeEvent.Ignored
        if (!trimmed.startsWith("{")) return AlphaCodeEvent.NonJson(trimmed)

        val json = runCatching { JSONObject(trimmed) }.getOrNull()
            ?: return AlphaCodeEvent.NonJson(trimmed)
        val type = json.optString("type", "").trim()
        if (type.isEmpty()) return AlphaCodeEvent.Ignored

        return when (type) {
            "start" -> AlphaCodeEvent.Start(
                sessionId = json.optString("session_id", "").trim(),
                provider = json.optString("provider", "").trim(),
            )
            "text_delta" -> AlphaCodeEvent.TextDelta(json.optString("text", ""))
            "text_replace" -> AlphaCodeEvent.TextReplace(json.optString("text", ""))
            "tool_start" -> AlphaCodeEvent.ToolStart(
                id = json.optString("id", ""),
                name = json.optString("name", "").ifBlank { "tool" },
            )
            "tool_input" -> AlphaCodeEvent.ToolInput(json.optString("delta", ""))
            "tool_exec" -> AlphaCodeEvent.ToolExec(
                id = json.optString("id", ""),
                name = json.optString("name", "").ifBlank { "tool" },
            )
            "tool_done" -> AlphaCodeEvent.ToolDone(
                id = json.optString("id", ""),
                name = json.optString("name", "").ifBlank { "tool" },
                output = json.optString("output", ""),
                error = parseErrorField(json),
            )
            "session" -> {
                val id = json.optString("session_id", "").trim()
                if (id.isEmpty()) AlphaCodeEvent.Ignored else AlphaCodeEvent.Session(id)
            }
            "error" -> {
                val message = json.optString("message", "").trim().ifEmpty { "AlphaCode error" }
                val retryAfter = if (json.has("retry_after_secs") && !json.isNull("retry_after_secs")) {
                    json.optLong("retry_after_secs", -1L).takeIf { it >= 0L }
                } else {
                    null
                }
                AlphaCodeEvent.Error(message = message, retryAfterSecs = retryAfter)
            }
            "done" -> AlphaCodeEvent.Done(
                sessionId = json.optString("session_id", "").trim(),
                provider = json.optString("provider", "").trim(),
                text = json.optString("text", ""),
            )
            "interrupted" -> AlphaCodeEvent.Interrupted
            "status_detail" -> {
                val detail = json.optString("detail", "").trim()
                if (detail.isEmpty()) AlphaCodeEvent.Ignored else AlphaCodeEvent.Log("AlphaCode", detail)
            }
            "upstream_provider" -> {
                val provider = json.optString("provider", "").trim()
                if (provider.isEmpty()) AlphaCodeEvent.Ignored else AlphaCodeEvent.Log("AlphaCode", "Upstream provider: $provider")
            }
            "compaction" -> {
                val saved = json.optLong("tokens_saved", 0L)
                val detail = if (saved > 0L) "Compacted context (saved $saved tokens)" else "Compacted context"
                AlphaCodeEvent.Log("AlphaCode", detail)
            }
            "auto_poke" -> {
                val count = json.optInt("incomplete_todos", 0)
                val rotated = json.optBoolean("rotated", false)
                val detail = when {
                    rotated && count > 0 -> "Continuing remaining tasks ($count open, rotated)"
                    count > 0 -> "Continuing remaining tasks ($count open)"
                    else -> "Continuing remaining tasks"
                }
                AlphaCodeEvent.Log("AlphaCode", detail)
            }
            "auto_poke_confidence_summary" -> {
                val todos = json.optInt("todos", 0)
                val detail = if (todos > 0) "Validating completion ($todos tasks)" else "Validating completion"
                AlphaCodeEvent.Log("AlphaCode", detail)
            }
            "auto_poke_stopped" -> {
                val reason = json.optString("reason", "").trim()
                val detail = if (reason.isNotEmpty()) "Auto-continue stopped ($reason)" else "Auto-continue stopped"
                AlphaCodeEvent.Log("AlphaCode", detail)
            }
            "batch_progress" -> {
                val progress = json.optString("progress", "").trim()
                if (progress.isEmpty()) AlphaCodeEvent.Ignored else AlphaCodeEvent.Log("AlphaCode", progress)
            }
            "tokens",
            "connection_type",
            "connection_phase",
            "memory_injected",
            "message_end",
            "soft_interrupt_injected",
            -> AlphaCodeEvent.Ignored
            else -> AlphaCodeEvent.Ignored
        }
    }

    /**
     * Extracts a compact, human-readable detail string from accumulated `tool_input` JSON deltas.
     */
    fun summarizeToolInput(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return ""
        val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
        if (parsed != null) {
            for (key in PREFERRED_INPUT_KEYS) {
                val value = parsed.optString(key, "").trim()
                if (value.isNotEmpty()) {
                    return singleLinePreview(value, MAX_SUMMARY_CHARS)
                }
            }
            val keys = parsed.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = parsed.opt(key)?.toString()?.trim().orEmpty()
                if (value.isNotEmpty() && value != "null") {
                    return singleLinePreview("$key: $value", MAX_SUMMARY_CHARS)
                }
            }
        }
        return singleLinePreview(trimmed, MAX_SUMMARY_CHARS)
    }

    /**
     * Produces a concise summary for [com.jarves.mh.model.RuntimeEvent.ToolCompleted].
     */
    fun summarizeToolOutput(output: String, error: String?): String {
        val err = error?.trim().orEmpty()
        if (err.isNotEmpty()) {
            return "Error: ${singleLinePreview(err, MAX_SUMMARY_CHARS)}"
        }
        val cleanOutput = output.trim()
        if (cleanOutput.isEmpty()) return "Done"
        return singleLinePreview(cleanOutput, MAX_SUMMARY_CHARS)
    }

    private fun parseErrorField(json: JSONObject): String? {
        if (!json.has("error") || json.isNull("error")) return null
        val raw = json.opt("error") ?: return null
        return when (raw) {
            is Boolean -> if (raw) "Tool failed" else null
            is String -> raw.trim().takeIf { it.isNotEmpty() }
            else -> raw.toString().trim().takeIf { it.isNotEmpty() && it != "null" && it != "false" }
        }
    }

    private fun singleLinePreview(text: String, maxChars: Int): String {
        val collapsed = text.replace(Regex("\\s+"), " ").trim()
        return if (collapsed.length <= maxChars) collapsed else collapsed.take(maxChars - 1) + "…"
    }
}
