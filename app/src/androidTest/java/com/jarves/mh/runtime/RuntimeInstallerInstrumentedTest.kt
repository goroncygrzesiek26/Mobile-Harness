package com.jarves.mh.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jarves.mh.LogRedactor
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * On-device / ARM64 emulator instrumentation tests for [RuntimeInstaller] filesystem semantics
 * (Android symlink resolution, `canExecute()` inside app private storage, and SELinux-safe repair).
 */
@RunWith(AndroidJUnit4::class)
class RuntimeInstallerInstrumentedTest {
    @Test
    fun repairsGuestAbsoluteNodeSymlinksOnAndroidFilesystem() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootfs = File(context.cacheDir, "test-rootfs-symlinks-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val nodeBinDir = File(rootfs, "usr/local/lib/nodejs/node-v24.19.0-linux-arm64/bin").apply { mkdirs() }
            listOf("node", "npm", "npx").forEach { cmd ->
                File(nodeBinDir, cmd).apply {
                    writeText("#!/system/bin/sh\necho ok\n")
                    setExecutable(true)
                }
            }
            File(rootfs, "usr/local/bin").mkdirs()

            Files.createSymbolicLink(
                File(rootfs, "usr/local/lib/nodejs/current").toPath(),
                Paths.get("/usr/local/lib/nodejs/node-v24.19.0-linux-arm64"),
            )
            listOf("node", "npm", "npx").forEach { cmd ->
                Files.createSymbolicLink(
                    File(rootfs, "usr/local/bin/$cmd").toPath(),
                    Paths.get("/usr/local/lib/nodejs/current/bin/$cmd"),
                )
            }

            assertFalse(File(rootfs, "usr/local/bin/node").exists())

            val repaired = repairAbsoluteNodeSymlinks(rootfs)
            assertEquals(4, repaired)
            assertTrue(File(rootfs, "usr/local/bin/node").exists())
            assertTrue(File(rootfs, "usr/local/bin/node").canExecute())
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun validateRootfsLayoutChecksMergedUsrWithoutSideEffects() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val rootfs = File(context.cacheDir, "test-rootfs-layout-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            File(rootfs, "usr/bin").mkdirs()
            File(rootfs, "usr/lib").mkdirs()
            File(rootfs, "usr/sbin").mkdirs()

            val missingBefore = validateRootfsLayout(rootfs)
            assertTrue(missingBefore.isNotEmpty())
            assertFalse(Files.isSymbolicLink(File(rootfs, "bin").toPath()))

            Files.createSymbolicLink(File(rootfs, "bin").toPath(), Paths.get("usr/bin"))
            Files.createSymbolicLink(File(rootfs, "lib").toPath(), Paths.get("usr/lib"))
            Files.createSymbolicLink(File(rootfs, "sbin").toPath(), Paths.get("usr/sbin"))
            File(rootfs, "usr/bin/env").apply { writeText("#!/system/bin/sh\n"); setExecutable(true) }
            File(rootfs, "usr/bin/bash").apply { writeText("#!/system/bin/sh\n"); setExecutable(true) }
            File(rootfs, "usr/lib/ld-linux-aarch64.so.1").writeText("elf")

            assertEquals(emptyList<String>(), validateRootfsLayout(rootfs))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun logRedactorWorksOnAndroidRuntime() {
        val input = "Authorization: Bearer secret_token_1234567890"
        assertEquals("Authorization: Bearer [REDACTED]", LogRedactor.redact(input))
    }
}
