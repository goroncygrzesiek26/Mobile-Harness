package com.jarves.mh

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Verifies that every localized `values-*` resource directory stays in sync with `values/`:
 * - No new translatable keys are missing (only documented legacy baseline keys are allowed).
 * - No orphan keys exist in `values-*` that were removed from `values/`.
 * - Format specifiers (`%1$s`, `%d`, etc.) match between default and translated strings.
 */
class TranslationCompletenessTest {
    private val formatSpecRegex = Regex("""%(?:\d+\$)?[-#+ 0,(]*(?:\d+)?(?:\.\d+)?[a-zA-Z]""")

    @Test
    fun allLocalesHaveCompleteAndConsistentTranslations() {
        val resDir = resolveResDir()
        val defaultDir = File(resDir, "values")
        assertTrue("Expected default values directory at ${defaultDir.absolutePath}", defaultDir.isDirectory)

        val defaultEntries = readResourceEntries(defaultDir)
        assertTrue("Expected translatable strings in values/", defaultEntries.isNotEmpty())

        val baseline = readBaselineKeys()
        val localeDirs = resDir.listFiles { file ->
            file.isDirectory && file.name.startsWith("values-") && file.listFiles { f ->
                f.isFile && f.name.startsWith("strings") && f.name.endsWith(".xml")
            }?.isNotEmpty() == true
        }.orEmpty().sortedBy { it.name }
        assertTrue("Expected at least one localized values-* directory", localeDirs.isNotEmpty())

        val failures = mutableListOf<String>()
        for (localeDir in localeDirs) {
            val localeEntries = readResourceEntries(localeDir)
            val missing = (defaultEntries.keys - localeEntries.keys - baseline).sorted()
            if (missing.isNotEmpty()) {
                failures += "${localeDir.name} is missing ${missing.size} new key(s): ${missing.take(15)}"
            }
            val extra = (localeEntries.keys - defaultEntries.keys).sorted()
            if (extra.isNotEmpty()) {
                failures += "${localeDir.name} has ${extra.size} orphan key(s) not in values/: ${extra.take(15)}"
            }
            for ((key, translatedValue) in localeEntries) {
                val defaultValue = defaultEntries[key] ?: continue
                val expectedSpecs = formatSpecRegex.findAll(defaultValue).map { it.value }.sorted().toList()
                val actualSpecs = formatSpecRegex.findAll(translatedValue).map { it.value }.sorted().toList()
                if (expectedSpecs != actualSpecs) {
                    failures += "${localeDir.name}/$key format specifiers $actualSpecs != default $expectedSpecs"
                }
            }
        }

        assertTrue(
            "Translation completeness checks failed:\n${failures.joinToString("\n")}",
            failures.isEmpty(),
        )
    }

    private fun resolveResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        return candidates.firstOrNull { File(it, "values").isDirectory }
            ?: error("Could not locate app/src/main/res from working dir ${File(".").absolutePath}")
    }

    private fun readBaselineKeys(): Set<String> {
        val stream = javaClass.classLoader?.getResourceAsStream("translation-baseline.txt") ?: return emptySet()
        return stream.bufferedReader().useLines { lines ->
            lines.map(String::trim)
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .toSet()
        }
    }

    private fun readResourceEntries(dir: File): Map<String, String> {
        val entries = mutableMapOf<String, String>()
        val factory = DocumentBuilderFactory.newInstance()
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("strings") && f.name.endsWith(".xml") }
            .orEmpty()
            .sortedBy { it.name }
        for (file in files) {
            val doc = factory.newDocumentBuilder().parse(file)
            val children = doc.documentElement.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i) as? Element ?: continue
                if (node.tagName !in setOf("string", "plurals", "string-array")) continue
                if (node.getAttribute("translatable") == "false") continue
                val name = node.getAttribute("name")
                if (name.isBlank()) continue
                entries[name] = if (node.tagName == "string") node.textContent.orEmpty() else ""
            }
        }
        return entries
    }
}
