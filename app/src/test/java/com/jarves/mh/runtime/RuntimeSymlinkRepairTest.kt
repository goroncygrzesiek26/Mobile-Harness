package com.jarves.mh.runtime

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeSymlinkRepairTest {
    @Test
    fun rewritesGuestAbsoluteNodeSymlinksToRelativeTargets() {
        val rootfs = Files.createTempDirectory("mh-symlink-repair-").toFile()
        try {
            val nodeBinDir = File(rootfs, "usr/local/lib/nodejs/node-v24.19.0-linux-arm64/bin").apply {
                mkdirs()
            }
            listOf("node", "npm", "npx").forEach { name ->
                File(nodeBinDir, name).apply {
                    writeText("#!/bin/sh\n")
                    setExecutable(true)
                }
            }
            File(rootfs, "usr/local/bin").mkdirs()

            val currentLink = File(rootfs, "usr/local/lib/nodejs/current").toPath()
            Files.createSymbolicLink(currentLink, Paths.get("/usr/local/lib/nodejs/node-v24.19.0-linux-arm64"))
            listOf("node", "npm", "npx").forEach { name ->
                val binLink = File(rootfs, "usr/local/bin/$name").toPath()
                Files.createSymbolicLink(binLink, Paths.get("/usr/local/lib/nodejs/current/bin/$name"))
            }

            // Before repair, JVM resolves guest-absolute symlinks against host root and fails.
            assertFalse(File(rootfs, "usr/local/bin/node").exists())

            val repaired = repairAbsoluteNodeSymlinks(rootfs)

            assertEquals(4, repaired)
            assertEquals("node-v24.19.0-linux-arm64", Files.readSymbolicLink(currentLink).toString())
            assertEquals(
                "../lib/nodejs/current/bin/node",
                Files.readSymbolicLink(File(rootfs, "usr/local/bin/node").toPath()).toString(),
            )
            assertEquals(
                "../lib/nodejs/current/bin/npm",
                Files.readSymbolicLink(File(rootfs, "usr/local/bin/npm").toPath()).toString(),
            )
            assertEquals(
                "../lib/nodejs/current/bin/npx",
                Files.readSymbolicLink(File(rootfs, "usr/local/bin/npx").toPath()).toString(),
            )
            assertTrue(File(rootfs, "usr/local/bin/node").exists())
            assertTrue(File(rootfs, "usr/local/bin/node").canExecute())

            // Second pass is a no-op.
            assertEquals(0, repairAbsoluteNodeSymlinks(rootfs))
        } finally {
            rootfs.deleteRecursively()
        }
    }

    @Test
    fun validateRootfsLayoutReportsMissingConditionsWithoutMutatingDisk() {
        val rootfs = Files.createTempDirectory("mh-layout-validate-").toFile()
        try {
            File(rootfs, "usr/bin").mkdirs()
            File(rootfs, "usr/lib").mkdirs()
            File(rootfs, "usr/sbin").mkdirs()

            val issues = validateRootfsLayout(rootfs)

            assertTrue(issues.any { it.contains("/bin") })
            assertTrue(issues.any { it.contains("/lib") })
            assertTrue(issues.any { it.contains("/sbin") })
            assertTrue(issues.any { it.contains("usr/bin/env") })
            assertTrue(issues.any { it.contains("usr/bin/bash") })
            assertTrue(issues.any { it.contains("ld-linux-aarch64.so.1") })
            // Validation must be pure and never create symlinks as a side effect.
            assertFalse(Files.isSymbolicLink(File(rootfs, "bin").toPath()))
            assertFalse(Files.isSymbolicLink(File(rootfs, "lib").toPath()))
            assertFalse(Files.isSymbolicLink(File(rootfs, "sbin").toPath()))
        } finally {
            rootfs.deleteRecursively()
        }
    }
}
