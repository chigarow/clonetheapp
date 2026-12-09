package com.clonetheapp.adapters

import com.clonetheapp.core.error.ErrorCode.INSTALL_SESSION_FAILED
import org.junit.Assert.assertEquals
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
    fun `success status with the package absent is a typed failure`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler(present = false).reconcile("com.gone", InstallIntent.FreshInstall, InstallOutcome.Success()),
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
    fun `pending user action passes through untouched`() {
        assertEquals(
            InstallOutcome.PendingUserAction(intentSender = null),
            reconciler().reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.PendingUserAction(intentSender = null)),
        )
    }
}
