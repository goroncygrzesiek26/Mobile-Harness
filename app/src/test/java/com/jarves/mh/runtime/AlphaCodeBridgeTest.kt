package com.jarves.mh.runtime

import com.jarves.mh.model.AgentKind
import com.jarves.mh.model.ProviderKind
import com.jarves.mh.model.ProviderProfile
import com.jarves.mh.model.providersForAgent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlphaCodeBridgeTest {
    @Test
    fun freeProviderWorksWithEmptyApiKeyAndFailClosedEnv() {
        val profile = ProviderProfile(kind = ProviderKind.ALPHACODE_FREE)
        val route = AlphaCodeRouteMapper.build(profile, "")
        assertEquals("alphax-free", route.cliProvider)
        assertFalse(route.requiresApiKey)
        assertNull(route.apiKeyEnv)

        val env = AlphaCodeRouteMapper.buildEnvironment(profile, "")
        assertEquals("1", env["ALPHACODE_NO_AUTO_UPDATE"])
        assertFalse("Must stay fail-closed by default", env.containsKey("ALPHACODE_ALLOW_DESTRUCTIVE_CONFIRM"))
        assertFalse(env.containsKey("ALPHAX_FREE_API_KEY"))
    }

    @Test
    fun mapsKeyedProvidersToExactAlphaCodeEnvVars() {
        val openRouterEnv = AlphaCodeRouteMapper.buildEnvironment(
            ProviderProfile(kind = ProviderKind.LLM_ROUTER),
            "sk-or-test",
        )
        assertEquals("sk-or-test", openRouterEnv["OPENROUTER_API_KEY"])

        val deepSeekEnv = AlphaCodeRouteMapper.buildEnvironment(
            ProviderProfile(kind = ProviderKind.DEEPSEEK),
            "sk-ds-test",
        )
        assertEquals("sk-ds-test", deepSeekEnv["DEEPSEEK_API_KEY"])

        val anthropicEnv = AlphaCodeRouteMapper.buildEnvironment(
            ProviderProfile(kind = ProviderKind.ANTHROPIC),
            "sk-ant-test",
        )
        assertEquals("sk-ant-test", anthropicEnv["ANTHROPIC_API_KEY"])

        val customEnv = AlphaCodeRouteMapper.buildEnvironment(
            ProviderProfile(kind = ProviderKind.CUSTOM, baseUrl = "https://llm.example.com/v1/"),
            "sk-custom-test",
        )
        assertEquals("sk-custom-test", customEnv["OPENAI_COMPAT_API_KEY"])
        assertEquals("https://llm.example.com/v1", customEnv["ALPHACODE_OPENAI_COMPAT_API_BASE"])
    }

    @Test
    fun buildsExpectedHeadlessCommandWithOptionalResumeAndModel() {
        val freeCmd = AlphaCodeCommandBuilder.build(
            guestWorkspacePath = "/workspace/demo",
            providerFlag = "alphax-free",
            model = "alphax-free",
            resumeSessionId = null,
            isFreeProvider = true,
        )
        assertEquals(
            listOf(
                RuntimeInstaller.ALPHACODE_GUEST_PATH,
                "-C", "/workspace/demo",
                "-p", "alphax-free",
                "--no-update",
                "run", "--ndjson", "--stdin",
            ),
            freeCmd,
        )

        val resumeCmd = AlphaCodeCommandBuilder.build(
            guestWorkspacePath = "/workspace/demo",
            providerFlag = "openrouter",
            model = "anthropic/claude-sonnet-4",
            resumeSessionId = "sess-42",
            isFreeProvider = false,
        )
        assertEquals(
            listOf(
                RuntimeInstaller.ALPHACODE_GUEST_PATH,
                "-C", "/workspace/demo",
                "-p", "openrouter",
                "-m", "anthropic/claude-sonnet-4",
                "--resume", "sess-42",
                "--no-update",
                "run", "--ndjson", "--stdin",
            ),
            resumeCmd,
        )
    }

    @Test
    fun alphaCodeProvidersStartWithFreeTier() {
        val providers = providersForAgent(AgentKind.ALPHACODE)
        assertTrue(providers.isNotEmpty())
        assertEquals(ProviderKind.ALPHACODE_FREE, providers.first())
        assertTrue(ProviderKind.LLM_ROUTER in providers)
        assertTrue(ProviderKind.DEEPSEEK in providers)
        assertTrue(ProviderKind.ANTHROPIC in providers)
        assertTrue(ProviderKind.CUSTOM in providers)
        assertFalse(ProviderKind.CLAUDE in providers)
    }
}
