package com.clonetheapp.adapters

import com.clonetheapp.core.error.ErrorCode.INSTALL_SESSION_FAILED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9 (bug hunt): PackageInstaller status can disagree with PackageManager (device
 * gate T4A/T4B). The outcome is reconciled against the installed identity: a
 * reported failure whose package is present is a success only when the installed
 * signer and version match the artifact (A6: a same-name different-signer race
 * must not masquerade as the clone); a reported success whose package is absent
 * is a typed failure. Presence cannot prove that an UPDATE applied, so update
 * failures are never upgraded.
 */
class InstallReconcileTest {

    private val expected = ExpectedInstallFacts(versionCode = 7, signerKeyId = "signer-aa")

    private fun reconciler(
        present: Boolean = true,
        facts: InstalledPackageFacts? = InstalledPackageFacts(7, "signer-aa"),
        artifactFacts: ExpectedInstallFacts? = expected,
    ) = InstallReconciler(
        packageFacts = { if (present) facts else null },
        expectedFacts = { artifactFacts },
    )

    @Test
    fun `failed status with a matching installed identity reconciles to success`() {
        assertEquals(
            InstallOutcome.Success(reconciled = true),
            reconciler().reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `same name different signer does not reconcile`() {
        assertEquals(
            "A6: a foreign install with the same package name must never be reported as the clone",
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(facts = InstalledPackageFacts(7, "signer-evil"))
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `version mismatch does not reconcile`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(facts = InstalledPackageFacts(6, "signer-aa"))
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `unknown artifact signer never upgrades`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(facts = InstalledPackageFacts(7, null), artifactFacts = null)
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `same signer without the full identity does not upgrade`() {
        // Old preflight probe path: signers match but the expected version is unknown.
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(artifactFacts = null)
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `package manager throw keeps the reported outcome`() {
        val throwing = InstallReconciler(
            packageFacts = { throw IllegalStateException("PackageManager died") },
            expectedFacts = { expected },
        )
        assertEquals(
            "A6: a PM throw must fall back to the reported outcome, never invent a failure",
            InstallOutcome.Success(),
            throwing.reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            throwing.reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `the real adapter never swallows a package manager throw`() {
        val source = java.io.File("src/main/java/com/clonetheapp/adapters/InstalledAppsAdapter.kt")
        assertTrue("the adapter source must be on the test working dir", source.isFile)
        val body = source.readText().substringAfter("override fun packageFacts")
        assertFalse(
            "R3-5: swallowing a PM throw reads as ABSENT and turns a reported success into a false failure",
            body.contains("runCatching"),
        )
    }

    @Test
    fun `success status with the package absent is a typed failure`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(present = false).reconcile("com.gone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
    }

    // --- R3-4: a reported success must pass the same identity gate as a failure ---

    @Test
    fun `success status with a different signer is not a success`() {
        assertEquals(
            "R3-4: a foreign same-name package must never carry a reported success",
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(facts = InstalledPackageFacts(7, "signer-evil"))
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
    }

    @Test
    fun `success status with a different version is not a success`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(facts = InstalledPackageFacts(6, "signer-aa"))
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
    }

    @Test
    fun `success status with a matching identity keeps the reported outcome`() {
        assertEquals(
            "R3-4: a genuinely matching install stays a plain reported success (not an upgrade)",
            InstallOutcome.Success(),
            reconciler().reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
    }

    @Test
    fun `success status with an unknown expected identity keeps the reported outcome`() {
        assertEquals(
            "R3-4: an unprovable EXPECTED identity keeps the reported success, never invents a failure",
            InstallOutcome.Success(),
            reconciler(artifactFacts = null)
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
        assertEquals(
            "R3-4: a known expected identity that the installed facts cannot prove is fail-closed",
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(facts = InstalledPackageFacts(7, null))
                .reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
    }

    @Test
    fun `presence cannot prove an update applied`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler().reconcile("com.clone", InstallIntent.Update, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `failed detail passes through the reconciler untouched`() {
        val reported = InstallOutcome.Failed(INSTALL_SESSION_FAILED, "INSTALL_FAILED_DUPLICATE_PERMISSION: boom")
        assertEquals(
            reported,
            reconciler(facts = InstalledPackageFacts(7, "signer-evil"))
                .reconcile("com.clone", InstallIntent.FreshInstall, reported),
        )
    }

    @Test
    fun `pending user action passes through untouched`() {
        assertEquals(
            InstallOutcome.PendingUserAction(intentSender = null),
            reconciler().reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.PendingUserAction(intentSender = null)),
        )
    }
}
