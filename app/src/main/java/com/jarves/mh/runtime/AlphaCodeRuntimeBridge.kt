package com.jarves.mh.runtime

import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import com.jarves.mh.R
import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.ChangeItem
import com.jarves.mh.model.ChatMessage
import com.jarves.mh.model.ProjectKind
import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.RuntimeEvent
import com.jarves.mh.model.ToolRequest
import com.jarves.mh.ui.AppStrings
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.withContext

internal data class AlphaCodeRoute(
    val cliProvider: String,
    val requiresApiKey: Boolean,
    val apiKeyEnv: String?,
    val extraEnv: Map<String, String> = emptyMap(),
)

internal object AlphaCodeRouteMapper {
    fun build(profile: ProviderProfile, secret: String): AlphaCodeRoute = when (profile.kind) {
        ProviderKind.ALPHACODE_FREE -> AlphaCodeRoute(
            cliProvider = "alphax-free",
            requiresApiKey = false,
            apiKeyEnv = if (secret.isNotBlank()) "ALPHAX_FREE_API_KEY" else null,
        )
        ProviderKind.LLM_ROUTER -> AlphaCodeRoute(
            cliProvider = "openrouter",
            requiresApiKey = true,
            apiKeyEnv = "OPENROUTER_API_KEY",
        )
        ProviderKind.DEEPSEEK -> AlphaCodeRoute(
            cliProvider = "deepseek",
            requiresApiKey = true,
            apiKeyEnv = "DEEPSEEK_API_KEY",
        )
        ProviderKind.ANTHROPIC -> AlphaCodeRoute(
            cliProvider = "anthropic-api",
            requiresApiKey = true,
            apiKeyEnv = "ANTHROPIC_API_KEY",
        )
        ProviderKind.KIMI -> AlphaCodeRoute(
            cliProvider = "kimi",
            requiresApiKey = true,
            apiKeyEnv = "KIMI_API_KEY",
        )
        ProviderKind.OPENCODE_GO -> AlphaCodeRoute(
            cliProvider = "opencode-go",
            requiresApiKey = true,
            apiKeyEnv = "OPENCODE_GO_API_KEY",
        )
        ProviderKind.NVIDIA_NIM -> AlphaCodeRoute(
            cliProvider = "nvidia-nim",
            requiresApiKey = true,
            apiKeyEnv = "NVIDIA_API_KEY",
        )
        ProviderKind.CUSTOM -> {
            val base = profile.resolvedBaseUrl.trim().trimEnd('/')
            val extra = buildMap {
                if (base.isNotEmpty()) put("ALPHACODE_OPENAI_COMPAT_API_BASE", base)
            }
            AlphaCodeRoute(
                cliProvider = "openai-compatible",
                requiresApiKey = false,
                apiKeyEnv = "OPENAI_COMPAT_API_KEY",
                extraEnv = extra,
            )
        }
        ProviderKind.CLAUDE -> AlphaCodeRoute(
            cliProvider = "anthropic-api",
            requiresApiKey = true,
            apiKeyEnv = "ANTHROPIC_API_KEY",
        )
        ProviderKind.OPENCODE_ZEN -> AlphaCodeRoute(
            cliProvider = "opencode",
            requiresApiKey = true,
            apiKeyEnv = "OPENCODE_API_KEY",
        )
    }

    fun buildEnvironment(profile: ProviderProfile, secret: String): Map<String, String> {
        val route = build(profile, secret)
        return linkedMapOf<String, String>().apply {
            // Never auto-update inside PRoot; updates are managed by RuntimeInstaller.
            put("ALPHACODE_NO_AUTO_UPDATE", "1")
            // Keep AlphaCode's default fail-closed command risk gate in headless mode:
            // intentionally do NOT set ALPHACODE_ALLOW_DESTRUCTIVE_CONFIRM.
            putAll(route.extraEnv)
            val keyEnv = route.apiKeyEnv
            if (keyEnv != null && secret.isNotBlank()) {
                put(keyEnv, secret)
            }
        }
    }
}

internal object AlphaCodeCommandBuilder {
    fun build(
        guestWorkspacePath: String,
        providerFlag: String,
        model: String,
        resumeSessionId: String?,
        isFreeProvider: Boolean,
    ): List<String> = buildList {
        add(RuntimeInstaller.ALPHACODE_GUEST_PATH)
        add("-C")
        add(guestWorkspacePath)
        add("-p")
        add(providerFlag)
        val trimmedModel = model.trim()
        val shouldPassModel = trimmedModel.isNotEmpty() &&
            !(isFreeProvider && trimmedModel.equals("alphax-free", ignoreCase = true))
        if (shouldPassModel) {
            add("-m")
            add(trimmedModel)
        }
        val trimmedResume = resumeSessionId?.trim().orEmpty()
        if (trimmedResume.isNotEmpty()) {
            add("--resume")
            add(trimmedResume)
        }
        add("--no-update")
        add("run")
        add("--ndjson")
        add("--stdin")
    }
}

private data class AlphaCodeRunResult(
    val completed: Boolean,
    val failure: String,
    val sawActivity: Boolean,
    val sawToolActivity: Boolean,
    val discoveredSessionId: String?,
    val diagnostic: String,
)

/**
 * [RuntimeBridge] driving AlphaCode (`alphacode run --ndjson --stdin`) inside PRoot.
 *
 * Keeps AlphaCode's default fail-closed permission model in headless mode (does not set
 * `ALPHACODE_ALLOW_DESTRUCTIVE_CONFIRM`), supports free zero-key execution via `alphax-free`,
 * persists `session_id` for `--resume`, and falls back cleanly to a full context prompt if
 * session resume fails before producing output.
 */
class AlphaCodeRuntimeBridge(
    private val context: Context,
    private val secretFor: (ProviderProfile) -> String?,
    private val savedSessionId: (String) -> String?,
    private val saveSessionId: (String, String) -> Unit,
) : RuntimeBridge {
    private val installer = RuntimeInstaller(context)
    private val checkpoints = WorkspaceCheckpoints(context.filesDir, context)
    private val eventBus = MutableSharedFlow<RuntimeEvent>(extraBufferCapacity = 64)
    override val events: Flow<RuntimeEvent> = eventBus
    private val finishedSessions = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var activeProcess: Process? = null
    @Volatile private var activeSessionId: String? = null
    @Volatile private var userStopRequested: Boolean = false
    @Volatile private var activeProjectSlug: String? = null
    @Volatile private var taskStartedAtElapsedRealtime: Long = 0L
    @Volatile private var lastForegroundProgressAt: Long = 0L
    @Volatile private var foregroundResultPosted: Boolean = false

    fun configureProjectRoot(projectId: String, rootPath: String) {
        checkpoints.configureProjectRoot(projectId, rootPath)
    }

    override suspend fun startSession(
        projectId: String,
        projectSlug: String,
        projectKind: ProjectKind,
        prompt: String,
        conversationHistory: List<ChatMessage>,
        provider: ProviderProfile,
        selectedSkill: String?,
    ): String = withContext(Dispatchers.IO + NonCancellable) {
        val sessionId = UUID.randomUUID().toString()
        finishedSessions.remove(sessionId)
        activeSessionId = sessionId
        userStopRequested = false
        activeProjectSlug = projectSlug
        taskStartedAtElapsedRealtime = android.os.SystemClock.elapsedRealtime()
        lastForegroundProgressAt = 0L
        foregroundResultPosted = false

        eventBus.emit(RuntimeEvent.SessionStarted(sessionId))
        pushForegroundProgress(R.string.rt_bridge_starting, "AlphaCode")

        if (provider.kind == ProviderKind.CLAUDE) {
            emitFailureOnce(
                sessionId,
                "Claude subscription login is not supported by AlphaCode. Pick AlphaCode Free or an API-key provider in Settings.",
            )
            return@withContext sessionId
        }

        val rawSecret = secretFor(provider).orEmpty()
        val effectiveSecret = rawSecret.ifBlank { localServerPlaceholderKey(provider) }
        val route = AlphaCodeRouteMapper.build(provider, effectiveSecret)
        if (route.requiresApiKey && effectiveSecret.isBlank()) {
            emitFailureOnce(sessionId, "No API key is saved for ${provider.kind.title}.")
            return@withContext sessionId
        }

        var skillSession: AgentSkillSession? = null
        runCatching {
            RuntimeTaskController.stopAction = {
                userStopRequested = true
                val running = activeProcess
                if (running != null) {
                    Thread {
                        running.destroy()
                        Thread.sleep(500)
                        if (running.isAlive) running.destroyForcibly()
                    }.start()
                }
            }
            startForegroundRuntime(projectSlug)
            val installed = installer.installedRuntime()
            check(installer.isAgentInstalled(AgentKind.ALPHACODE)) {
                "AlphaCode is not installed. Open Settings → Coding agent to install it."
            }
            val workspace = checkpoints.ensureWorkspace(projectId)
            checkpoints.createCheckpoint(projectId, workspace)
            val before = checkpoints.snapshot(workspace)

            val guestWorkspacePath = "/workspace/$projectSlug"
            skillSession = AgentSkillSession.prepare(
                context,
                installed,
                AgentKind.ALPHACODE,
                projectId,
                workspace,
                guestWorkspacePath,
                selectedSkill,
            )
            val request = skillSession?.prompt(prompt, selectedSkill) ?: prompt
            val contextPrompt = buildContextPrompt(request, conversationHistory, guestWorkspacePath, projectKind)
            val environment = AlphaCodeRouteMapper.buildEnvironment(provider, effectiveSecret)
            val existingResumeId = savedSessionId(projectId)?.trim()?.takeIf(String::isNotEmpty)

            var runResult = executeTurn(
                installed = installed,
                workspace = workspace,
                guestWorkspacePath = guestWorkspacePath,
                environment = environment,
                route = route,
                provider = provider,
                resumeSessionId = existingResumeId,
                stdinPrompt = if (existingResumeId != null) request else contextPrompt,
                sessionId = sessionId,
                projectId = projectId,
                extraBinds = skillSession?.binds.orEmpty(),
            )

            // If --resume failed before producing any assistant/tool activity, clear the
            // stale session ID and fall back once to a fresh session with context prompt.
            if (existingResumeId != null &&
                !runResult.completed &&
                !runResult.sawActivity &&
                !userStopRequested
            ) {
                Log.w("AlphaCodeBridge", "Resume failed for $existingResumeId; falling back to context prompt")
                saveSessionId(projectId, "")
                eventBus.emit(
                    RuntimeEvent.RuntimeLog(
                        sessionId,
                        "AlphaCode",
                        "Session resume unavailable; continuing with conversation context.",
                    ),
                )
                runResult = executeTurn(
                    installed = installed,
                    workspace = workspace,
                    guestWorkspacePath = guestWorkspacePath,
                    environment = environment,
                    route = route,
                    provider = provider,
                    resumeSessionId = null,
                    stdinPrompt = contextPrompt,
                    sessionId = sessionId,
                    projectId = projectId,
                    extraBinds = skillSession?.binds.orEmpty(),
                )
            }

            val changed = checkpoints.changedFiles(workspace, before)
            if (changed.isNotEmpty()) {
                checkpoints.saveChangedPaths(projectId, changed)
                val details = checkpoints.buildChangeDetails(projectId, workspace, checkpoints.readChangedPaths(projectId))
                eventBus.emit(RuntimeEvent.FilesChanged(sessionId, details))
            } else if (!File(checkpoints.checkpointDir(projectId), "changes.json").isFile) {
                acceptLastChanges(projectId)
            }

            if (runResult.completed && runResult.failure.isBlank() && !userStopRequested) {
                runResult.discoveredSessionId?.takeIf(String::isNotBlank)?.let { saveSessionId(projectId, it) }
                emitCompletedOnce(sessionId)
            } else {
                if (userStopRequested) throw AlphaCodeSessionException("Stopped by user")
                val reason = runResult.failure.ifBlank {
                    runResult.diagnostic.ifBlank { "AlphaCode stopped unexpectedly." }
                }
                throw AlphaCodeSessionException(reason)
            }
        }.onFailure { error ->
            Log.e("AlphaCodeBridge", "Session failed", error)
            val message = if (userStopRequested) "Stopped by user" else friendlyError(error)
            emitFailureOnce(sessionId, message)
        }

        skillSession?.close()
        activeProcess = null
        activeSessionId = null
        activeProjectSlug = null
        taskStartedAtElapsedRealtime = 0L
        RuntimeTaskController.stopAction = null
        sessionId
    }

    private suspend fun executeTurn(
        installed: InstalledRuntime,
        workspace: File,
        guestWorkspacePath: String,
        environment: Map<String, String>,
        route: AlphaCodeRoute,
        provider: ProviderProfile,
        resumeSessionId: String?,
        stdinPrompt: String,
        sessionId: String,
        projectId: String,
        extraBinds: List<Pair<File, String>>,
    ): AlphaCodeRunResult {
        val command = AlphaCodeCommandBuilder.build(
            guestWorkspacePath = guestWorkspacePath,
            providerFlag = route.cliProvider,
            model = provider.model,
            resumeSessionId = resumeSessionId,
            isFreeProvider = provider.kind == ProviderKind.ALPHACODE_FREE,
        )
        val process = installer.process(
            installed.proot,
            installed.rootfs,
            workspace,
            environment,
            command,
            guestWorkspacePath = guestWorkspacePath,
            extraBinds = extraBinds,
            emulateHardLinks = false,
        )
        activeProcess = process
        if (userStopRequested) process.destroy()

        runCatching {
            process.outputStream.use { stdin ->
                stdin.write(stdinPrompt.toByteArray(Charsets.UTF_8))
                stdin.flush()
            }
        }

        val nativeProcess = process as? NativeSpawnProcess
            ?: error("Unsupported Android runtime process")

        var outputOffset = 0L
        val pendingOutput = StringBuilder()
        var discardingOversizedLine = false

        var completed = false
        var failure = ""
        var sawActivity = false
        var sawToolActivity = false
        var discoveredSessionId: String? = null
        val emittedText = StringBuilder()
        var activeToolName: String? = null
        val activeToolInput = StringBuilder()
        val diagnosticLines = ArrayDeque<String>()

        suspend fun handleLine(line: String) {
            when (val event = AlphaCodeNdjsonParser.parseLine(line)) {
                is AlphaCodeEvent.Start -> {
                    if (event.sessionId.isNotBlank()) {
                        discoveredSessionId = event.sessionId
                        saveSessionId(projectId, event.sessionId)
                    }
                    pushForegroundProgress(R.string.rt_bridge_working, "AlphaCode")
                }
                is AlphaCodeEvent.Session -> {
                    if (event.sessionId.isNotBlank()) {
                        discoveredSessionId = event.sessionId
                        saveSessionId(projectId, event.sessionId)
                    }
                }
                is AlphaCodeEvent.TextDelta -> if (event.text.isNotEmpty()) {
                    sawActivity = true
                    emittedText.append(event.text)
                    pushForegroundProgress(R.string.rt_bridge_working, "AlphaCode")
                    eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, event.text))
                }
                is AlphaCodeEvent.TextReplace -> if (event.text.isNotEmpty()) {
                    sawActivity = true
                    val previous = emittedText.toString()
                    val delta = when {
                        previous.isEmpty() -> event.text
                        event.text.startsWith(previous) -> event.text.removePrefix(previous)
                        event.text == previous -> ""
                        else -> "\n" + event.text
                    }
                    emittedText.clear()
                    emittedText.append(event.text)
                    if (delta.isNotEmpty()) {
                        pushForegroundProgress(R.string.rt_bridge_working, "AlphaCode")
                        eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, delta))
                    }
                }
                is AlphaCodeEvent.ToolStart -> {
                    sawActivity = true
                    sawToolActivity = true
                    activeToolName = event.name
                    activeToolInput.clear()
                    pushForegroundProgress(
                        AppStrings.get(context, R.string.rt_bridge_running_tool, event.name, ""),
                    )
                    eventBus.emit(RuntimeEvent.ToolStarted(sessionId, event.name, ""))
                }
                is AlphaCodeEvent.ToolInput -> {
                    if (activeToolInput.length < MAX_TOOL_INPUT_BUFFER_CHARS) {
                        val remaining = MAX_TOOL_INPUT_BUFFER_CHARS - activeToolInput.length
                        activeToolInput.append(event.delta.take(remaining))
                    }
                }
                is AlphaCodeEvent.ToolExec -> {
                    sawActivity = true
                    sawToolActivity = true
                    val name = event.name.ifBlank { activeToolName ?: "tool" }
                    val detail = AlphaCodeNdjsonParser.summarizeToolInput(activeToolInput.toString())
                    if (detail.isNotEmpty()) {
                        pushForegroundProgress(
                            AppStrings.get(context, R.string.rt_bridge_running_tool, name, detail),
                        )
                        eventBus.emit(RuntimeEvent.ToolProgress(sessionId, name, detail))
                    }
                }
                is AlphaCodeEvent.ToolDone -> {
                    sawActivity = true
                    sawToolActivity = true
                    val name = event.name.ifBlank { activeToolName ?: "tool" }
                    val summary = AlphaCodeNdjsonParser.summarizeToolOutput(event.output, event.error)
                    activeToolName = null
                    activeToolInput.clear()
                    pushForegroundProgress(R.string.rt_bridge_working, "AlphaCode")
                    eventBus.emit(RuntimeEvent.ToolCompleted(sessionId, name, summary))
                }
                is AlphaCodeEvent.Error -> {
                    failure = if (event.retryAfterSecs != null) {
                        "${event.message} (retry after ${event.retryAfterSecs}s)"
                    } else {
                        event.message
                    }
                }
                is AlphaCodeEvent.Done -> {
                    if (event.sessionId.isNotBlank()) {
                        discoveredSessionId = event.sessionId
                        saveSessionId(projectId, event.sessionId)
                    }
                    if (emittedText.isEmpty() && event.text.isNotBlank()) {
                        sawActivity = true
                        emittedText.append(event.text)
                        eventBus.emit(RuntimeEvent.AssistantDelta(sessionId, event.text))
                    }
                    completed = failure.isBlank()
                }
                AlphaCodeEvent.Interrupted -> {
                    if (failure.isBlank()) failure = "Stopped by user"
                }
                is AlphaCodeEvent.Log -> {
                    eventBus.emit(RuntimeEvent.RuntimeLog(sessionId, event.title, event.detail))
                }
                is AlphaCodeEvent.NonJson -> {
                    if (!event.line.startsWith("proot info:", ignoreCase = true) &&
                        !event.line.startsWith("proot warning:", ignoreCase = true)
                    ) {
                        diagnosticLines.addLast(event.line.take(200))
                        while (diagnosticLines.size > 6) diagnosticLines.removeFirst()
                        eventBus.emit(RuntimeEvent.RuntimeLog(sessionId, "AlphaCode", event.line.take(240)))
                    }
                }
                AlphaCodeEvent.Ignored -> Unit
            }
        }

        while (process.isAlive || nativeProcess.outputFile.length() > outputOffset) {
            val available = nativeProcess.outputFile.length() - outputOffset
            if (available <= 0) {
                delay(50)
                continue
            }
            val bytes = ByteArray(minOf(available, 16L * 1024).toInt())
            val count = RandomAccessFile(nativeProcess.outputFile, "r").use { file ->
                file.seek(outputOffset)
                file.read(bytes)
            }
            if (count <= 0) continue
            outputOffset += count
            var decoded = bytes.decodeToString(0, count)
            if (discardingOversizedLine) {
                val end = decoded.indexOf('\n')
                if (end < 0) continue
                decoded = decoded.substring(end + 1)
                discardingOversizedLine = false
            }
            pendingOutput.append(decoded)
            var newline = pendingOutput.indexOf("\n")
            while (newline >= 0) {
                val line = pendingOutput.substring(0, newline).trimEnd('\r')
                pendingOutput.delete(0, newline + 1)
                handleLine(line)
                newline = pendingOutput.indexOf("\n")
            }
            if (pendingOutput.length > MAX_ALPHACODE_LINE_CHARS) {
                pendingOutput.clear()
                discardingOversizedLine = true
                eventBus.emit(
                    RuntimeEvent.RuntimeLog(sessionId, "AlphaCode", "Skipped oversized output line"),
                )
            }
        }

        pendingOutput.toString().trim().takeIf(String::isNotBlank)?.let { handleLine(it) }
        val exitCode = process.waitFor()
        Log.d("AlphaCodeBridge", "Process exited with code $exitCode, completed=$completed")

        if (!completed && exitCode == 0 && failure.isBlank() && sawActivity) {
            completed = true
        }
        if (!completed && failure.isBlank() && exitCode != 0) {
            val diag = diagnosticLines.joinToString(" | ")
            failure = if (diag.isNotBlank()) {
                "AlphaCode exited with code $exitCode: $diag"
            } else {
                "AlphaCode exited with code $exitCode."
            }
        }

        return AlphaCodeRunResult(
            completed = completed,
            failure = failure,
            sawActivity = sawActivity,
            sawToolActivity = sawToolActivity,
            discoveredSessionId = discoveredSessionId,
            diagnostic = diagnosticLines.joinToString(" | "),
        )
    }

    override suspend fun respondToApproval(request: ToolRequest, approved: Boolean) {
        // AlphaCode headless NDJSON mode does not expose interactive approval prompts.
    }

    override suspend fun stopSession(sessionId: String) = withContext(Dispatchers.IO) {
        if (activeSessionId == sessionId) {
            userStopRequested = true
            activeProcess?.destroy()
            delay(500)
            if (activeProcess?.isAlive == true) activeProcess?.destroyForcibly()
            emitFailureOnce(sessionId, "Stopped by user")
        }
    }

    override suspend fun stopActiveSession() {
        activeSessionId?.let { stopSession(it) }
    }

    override suspend fun undoLastChanges(projectId: String): Boolean = withContext(Dispatchers.IO) {
        val checkpoint = checkpoints.checkpointDir(projectId)
        val backup = File(checkpoint, "project")
        if (!backup.isDirectory || !File(checkpoint, "changes.json").isFile) return@withContext false
        val workspace = checkpoints.ensureWorkspace(projectId)
        val paths = checkpoints.readChangedPaths(projectId).filterNot(checkpoints::isInternalRuntimePath)
        if (paths.isEmpty()) return@withContext false
        paths.forEach { path ->
            val target = checkpoints.safeWorkspaceFile(workspace, path)
            val original = checkpoints.safeWorkspaceFile(backup, path)
            if (original.isFile) {
                target.parentFile?.mkdirs()
                original.copyTo(target, overwrite = true)
            } else if (target.isFile) {
                target.delete()
            }
        }
        checkpoint.deleteRecursively()
        true
    }

    override suspend fun acceptLastChanges(projectId: String) {
        withContext(Dispatchers.IO) {
            checkpoints.checkpointDir(projectId).deleteRecursively()
        }
    }

    override suspend fun loadPendingChanges(projectId: String): List<ChangeItem> = withContext(Dispatchers.IO) {
        val workspace = checkpoints.ensureWorkspace(projectId)
        val paths = checkpoints.readChangedPaths(projectId).filterNot(checkpoints::isInternalRuntimePath)
        if (paths.isEmpty()) emptyList() else checkpoints.buildChangeDetails(projectId, workspace, paths)
    }

    override suspend fun undoFileChange(projectId: String, path: String): Boolean = withContext(Dispatchers.IO) {
        if (checkpoints.isInternalRuntimePath(path) || path !in checkpoints.readChangedPaths(projectId)) return@withContext false
        val workspace = checkpoints.ensureWorkspace(projectId)
        val backup = File(checkpoints.checkpointDir(projectId), "project")
        val target = checkpoints.safeWorkspaceFile(workspace, path)
        val original = checkpoints.safeWorkspaceFile(backup, path)
        if (original.isFile) {
            target.parentFile?.mkdirs()
            original.copyTo(target, overwrite = true)
        } else if (target.isFile) {
            target.delete()
        }
        checkpoints.removeChangedPath(projectId, path)
        true
    }

    override suspend fun acceptFileChange(projectId: String, path: String): Boolean = withContext(Dispatchers.IO) {
        if (checkpoints.isInternalRuntimePath(path) || path !in checkpoints.readChangedPaths(projectId)) return@withContext false
        val workspace = checkpoints.ensureWorkspace(projectId)
        val backup = File(checkpoints.checkpointDir(projectId), "project")
        val current = checkpoints.safeWorkspaceFile(workspace, path)
        val baseline = checkpoints.safeWorkspaceFile(backup, path)
        if (current.isFile) {
            baseline.parentFile?.mkdirs()
            current.copyTo(baseline, overwrite = true)
        } else if (baseline.isFile) {
            baseline.delete()
        }
        checkpoints.removeChangedPath(projectId, path)
        true
    }

    private suspend fun emitCompletedOnce(sessionId: String) {
        if (finishedSessions.add(sessionId)) {
            eventBus.emit(RuntimeEvent.SessionCompleted(sessionId))
            finishForegroundRuntime(
                completed = true,
                projectName = activeProjectSlug ?: AppStrings.get(context, R.string.rt_exec_default_project),
                detail = AppStrings.get(context, R.string.rt_bridge_finished, "AlphaCode"),
            )
        }
    }

    private suspend fun emitFailureOnce(sessionId: String, reason: String) {
        if (finishedSessions.add(sessionId)) {
            eventBus.emit(RuntimeEvent.SessionFailed(sessionId, reason))
            if (userStopRequested) {
                cancelForegroundRuntime()
            } else {
                finishForegroundRuntime(
                    completed = false,
                    projectName = activeProjectSlug ?: AppStrings.get(context, R.string.rt_exec_default_project),
                    detail = reason,
                )
            }
        }
    }

    private fun friendlyError(error: Throwable): String {
        val message = error.message.orEmpty().trim()
        return when {
            error is AlphaCodeSessionException && message.isNotEmpty() -> message.take(500)
            message.contains("not installed", true) -> message.take(300)
            message.contains("invalid api key", true) ||
                message.contains("unauthorized", true) ||
                message.contains("authentication", true) ->
                "The provider rejected the saved API key."
            message.isBlank() -> "AlphaCode could not start."
            else -> message.take(500)
        }
    }

    private fun buildContextPrompt(
        prompt: String,
        history: List<ChatMessage>,
        guestWorkspacePath: String,
        projectKind: ProjectKind,
    ): String {
        val workspaceNote = if (projectKind == ProjectKind.QUICK_PROJECT) {
            "Current working directory: $guestWorkspacePath"
        } else {
            "Current project directory: $guestWorkspacePath"
        }
        val recent = history.recentWithinCharacterBudget(MAX_HISTORY_CHARS)
        if (recent.isEmpty()) return "$workspaceNote\n\n$prompt"
        val transcript = recent.joinToString("\n\n") { msg ->
            val role = if (msg.fromUser) "User" else "Assistant"
            "$role: ${msg.text}"
        }
        return "$workspaceNote\n\nPrevious conversation:\n$transcript\n\nUser: $prompt"
    }

    private fun startForegroundRuntime(projectSlug: String) {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                android.content.Intent(context, RuntimeExecutionService::class.java)
                    .setAction(RuntimeExecutionService.ACTION_START)
                    .putExtra(RuntimeExecutionService.EXTRA_PROJECT_NAME, projectSlug),
            )
        }
    }

    private fun pushForegroundProgress(@androidx.annotation.StringRes resId: Int, vararg args: Any) {
        pushForegroundProgress(AppStrings.get(context, resId, *args))
    }

    private fun pushForegroundProgress(detail: String) {
        if (foregroundResultPosted) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastForegroundProgressAt < 800L) return
        lastForegroundProgressAt = now
        val projectName = activeProjectSlug ?: return
        runCatching {
            context.startService(
                android.content.Intent(context, RuntimeExecutionService::class.java)
                    .setAction(RuntimeExecutionService.ACTION_PROGRESS)
                    .putExtra(RuntimeExecutionService.EXTRA_PROJECT_NAME, projectName)
                    .putExtra(RuntimeExecutionService.EXTRA_DETAIL, detail),
            )
        }
    }

    private fun finishForegroundRuntime(completed: Boolean, projectName: String, detail: String) {
        if (foregroundResultPosted) return
        foregroundResultPosted = true
        runCatching {
            context.startService(
                android.content.Intent(context, RuntimeExecutionService::class.java)
                    .setAction(
                        if (completed) RuntimeExecutionService.ACTION_COMPLETE
                        else RuntimeExecutionService.ACTION_FAILED,
                    )
                    .putExtra(RuntimeExecutionService.EXTRA_PROJECT_NAME, projectName)
                    .putExtra(RuntimeExecutionService.EXTRA_DETAIL, detail),
            )
        }.onFailure {
            context.stopService(android.content.Intent(context, RuntimeExecutionService::class.java))
        }
    }

    private fun cancelForegroundRuntime() {
        if (foregroundResultPosted) return
        foregroundResultPosted = true
        runCatching {
            context.startService(
                android.content.Intent(context, RuntimeExecutionService::class.java)
                    .setAction(RuntimeExecutionService.ACTION_CANCELLED),
            )
        }.onFailure {
            context.stopService(android.content.Intent(context, RuntimeExecutionService::class.java))
        }
    }

    private class AlphaCodeSessionException(message: String) : RuntimeException(message)

    companion object {
        private const val MAX_ALPHACODE_LINE_CHARS = 1_048_576
        private const val MAX_TOOL_INPUT_BUFFER_CHARS = 4_096
        private const val MAX_HISTORY_CHARS = 24_000
    }
}
