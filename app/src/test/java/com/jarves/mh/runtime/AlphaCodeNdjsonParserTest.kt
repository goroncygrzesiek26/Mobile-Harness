package com.jarves.mh.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlphaCodeNdjsonParserTest {
    @Test
    fun parsesStartEvent() {
        val event = AlphaCodeNdjsonParser.parseLine(
            """{"type":"start","session_id":"sess-123","provider":"alphax-free"}""",
        )
        assertEquals(AlphaCodeEvent.Start("sess-123", "alphax-free"), event)
    }

    @Test
    fun parsesTextDeltaAndTextReplace() {
        assertEquals(
            AlphaCodeEvent.TextDelta("Hello "),
            AlphaCodeNdjsonParser.parseLine("""{"type":"text_delta","text":"Hello "}"""),
        )
        assertEquals(
            AlphaCodeEvent.TextReplace("Hello world!"),
            AlphaCodeNdjsonParser.parseLine("""{"type":"text_replace","text":"Hello world!"}"""),
        )
    }

    @Test
    fun parsesToolLifecycleEvents() {
        assertEquals(
            AlphaCodeEvent.ToolStart("call-1", "bash"),
            AlphaCodeNdjsonParser.parseLine("""{"type":"tool_start","id":"call-1","name":"bash"}"""),
        )
        assertEquals(
            AlphaCodeEvent.ToolInput("""{"command":"ls -la"}"""),
            AlphaCodeNdjsonParser.parseLine("""{"type":"tool_input","delta":"{\"command\":\"ls -la\"}"}"""),
        )
        assertEquals(
            AlphaCodeEvent.ToolExec("call-1", "bash"),
            AlphaCodeNdjsonParser.parseLine("""{"type":"tool_exec","id":"call-1","name":"bash"}"""),
        )

        val okDone = AlphaCodeNdjsonParser.parseLine(
            """{"type":"tool_done","id":"call-1","name":"bash","output":"README.md\nsrc","error":null}""",
        )
        assertEquals(
            AlphaCodeEvent.ToolDone("call-1", "bash", "README.md\nsrc", null),
            okDone,
        )

        val errDone = AlphaCodeNdjsonParser.parseLine(
            """{"type":"tool_done","id":"call-2","name":"bash","output":"exit 1","error":"command denied"}""",
        )
        assertEquals(
            AlphaCodeEvent.ToolDone("call-2", "bash", "exit 1", "command denied"),
            errDone,
        )

        val boolErrDone = AlphaCodeNdjsonParser.parseLine(
            """{"type":"tool_done","id":"call-3","name":"read","output":"","error":true}""",
        )
        assertEquals(
            AlphaCodeEvent.ToolDone("call-3", "read", "", "Tool failed"),
            boolErrDone,
        )
    }

    @Test
    fun parsesSessionErrorDoneAndInterrupted() {
        assertEquals(
            AlphaCodeEvent.Session("sess-456"),
            AlphaCodeNdjsonParser.parseLine("""{"type":"session","session_id":"sess-456"}"""),
        )
        assertEquals(
            AlphaCodeEvent.Error("Rate limited", 30L),
            AlphaCodeNdjsonParser.parseLine("""{"type":"error","message":"Rate limited","retry_after_secs":30}"""),
        )
        val noRetry = AlphaCodeNdjsonParser.parseLine(
            """{"type":"error","message":"Auth failed","retry_after_secs":null}""",
        )
        assertTrue(noRetry is AlphaCodeEvent.Error)
        assertEquals("Auth failed", (noRetry as AlphaCodeEvent.Error).message)
        assertNull(noRetry.retryAfterSecs)

        assertEquals(
            AlphaCodeEvent.Done("sess-456", "openrouter", "All done."),
            AlphaCodeNdjsonParser.parseLine(
                """{"type":"done","session_id":"sess-456","provider":"openrouter","text":"All done."}""",
            ),
        )
        assertEquals(
            AlphaCodeEvent.Interrupted,
            AlphaCodeNdjsonParser.parseLine("""{"type":"interrupted"}"""),
        )
    }

    @Test
    fun routesAuxiliaryEventsAndNonJsonSafely() {
        assertEquals(
            AlphaCodeEvent.Log("AlphaCode", "Continuing remaining tasks (2 open)"),
            AlphaCodeNdjsonParser.parseLine("""{"type":"auto_poke","incomplete_todos":2}"""),
        )
        assertEquals(
            AlphaCodeEvent.Log("AlphaCode", "Compacted context (saved 1200 tokens)"),
            AlphaCodeNdjsonParser.parseLine("""{"type":"compaction","tokens_saved":1200}"""),
        )
        assertEquals(
            AlphaCodeEvent.Ignored,
            AlphaCodeNdjsonParser.parseLine("""{"type":"tokens","input":100,"output":50}"""),
        )
        assertEquals(
            AlphaCodeEvent.Ignored,
            AlphaCodeNdjsonParser.parseLine("   "),
        )
        assertEquals(
            AlphaCodeEvent.NonJson("warning: retrying request"),
            AlphaCodeNdjsonParser.parseLine("warning: retrying request"),
        )
        assertEquals(
            AlphaCodeEvent.NonJson("{malformed json"),
            AlphaCodeNdjsonParser.parseLine("{malformed json"),
        )
    }

    @Test
    fun summarizesToolInputAndOutput() {
        assertEquals(
            "git status --short",
            AlphaCodeNdjsonParser.summarizeToolInput("""{"command":"git status --short"}"""),
        )
        assertEquals(
            "app/build.gradle.kts",
            AlphaCodeNdjsonParser.summarizeToolInput("""{"file_path":"app/build.gradle.kts","offset":1}"""),
        )
        assertEquals(
            "Error: permission denied",
            AlphaCodeNdjsonParser.summarizeToolOutput("stderr", "permission denied"),
        )
        assertEquals(
            "Done",
            AlphaCodeNdjsonParser.summarizeToolOutput("", null),
        )
    }
}
