package com.clonetheapp.adapters

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FINAL-2: the 4-arg [InstallAdapter.install] is compat-only: its one production
 * caller is InstallPreflight's delegate hop, which sits behind the caller's
 * episode check. A saved-artifact path (deleted) bypassed that check once.
 * This source scan is a tripwire, not a static proof: it catches the normal
 * call shape (receiver-named install/4-arg), not renamed receivers, method
 * references, or reformatted calls.
 */
class InstallCallerGuardTest {

    private val mainDir = sequenceOf(File("src/main"), File("app/src/main")).first { it.isDirectory }

    private val sources = mainDir.walk().filter { it.isFile && it.extension == "kt" }.toList()

    private fun hits(regex: Regex): List<String> = sources.flatMap { f ->
        f.readLines().mapIndexedNotNull { i, line ->
            if (regex.containsMatchIn(line)) "${f.name}:${i + 1}: ${line.trim()}" else null
        }
    }

    @Test fun `only preflight and the view model call install on an adapter`() {
        // The compat delegate and the ViewModel's tokened 5-arg call; anything else is a bypass.
        val offenders = hits(Regex("""\b(installAdapter|delegate)\.install\("""))
            .filterNot { it.startsWith("InstallPreflight.kt:") || it.startsWith("CloneViewModel.kt:") }
        assertTrue("install call outside the two tolerated sites:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }

    @Test fun `the 4-arg install signature has no caller outside preflight`() {
        val offenders = hits(Regex("""\b(installAdapter|delegate)\.install\([^)]*\bonResult\s*\)"""))
            .filterNot { it.startsWith("InstallPreflight.kt:") }
        assertTrue("4-arg install bypass:\n${offenders.joinToString("\n")}", offenders.isEmpty())
    }
}
