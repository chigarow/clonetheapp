package com.clonetheapp.ui

import com.clonetheapp.core.container.MemberFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B5 (bug hunt): the preflight probe must map every platform surprise to the
 * null probe (typed INPUT_UNREADABLE in the adapter) instead of killing the
 * probe thread; an empty signing-certificate history is "unknown", not a crash.
 */
class PreflightProbeMappingTest {

    private fun base(signer: String? = "aa") = MemberFacts(
        fileName = "base.apk",
        packageName = "com.clone",
        versionCode = 5,
        versionMajor = null,
        splitName = null,
        isFeatureSplit = false,
        configForSplit = null,
        minSdk = 24,
        hasUsesSdk = true,
        targetSdk = 33,
        revisionCode = null,
        requiredSplitTypes = emptyList(),
        signerCertSha256 = signer,
    )

    @Test
    fun `missing base facts map to the null probe`() {
        assertNull(probeFrom(base = null, deviceApi = 33, freeBytes = 100, installed = null))
    }

    @Test
    fun `unknown installed signer maps to an unknown match, not a crash`() {
        val probe = probeFrom(base(), 33, 100, InstalledFacts(versionCode = 5, signerKeyId = null, hasMultipleSigners = false))
        assertNotNull(probe)
        assertNull("an empty signing history is 'unknown', never a crash", probe!!.installedSignerMatches)
    }

    @Test
    fun `installed signer identity compares against the base signer`() {
        assertEquals(true, probeFrom(base(), 33, 100, InstalledFacts(5, "aa", false))!!.installedSignerMatches)
        assertEquals(false, probeFrom(base(), 33, 100, InstalledFacts(5, "bb", false))!!.installedSignerMatches)
        assertNull("multiple signers cannot be compared to a single base signer",
            probeFrom(base(), 33, 100, InstalledFacts(5, "aa", true))!!.installedSignerMatches)
    }
}
