package com.clonetheapp.adapters

import com.clonetheapp.core.error.ErrorCode

/**
 * B9: reconciles a PackageInstaller outcome with PackageManager. The device gate
 * saw status and package state disagree (T4A: installed but UI stuck; T4B:
 * INSTALL_SESSION_FAILED although the package was installed).
 *
 * A6: presence alone is NOT identity. A reported FRESH failure upgrades only when
 * the installed package's version and signer match the artifact's expected
 * identity (a same-name different-signer install race must not be reported as
 * the clone). A reported success whose package is absent stays a typed failure.
 * A PackageManager throw falls back to the reported outcome unchanged.
 */
class InstallReconciler(
    private val packageFacts: (String) -> InstalledPackageFacts?,
    private val expectedFacts: () -> ExpectedInstallFacts?,
) {
    fun reconcile(clonePackage: String, intent: InstallIntent, outcome: InstallOutcome): InstallOutcome {
        val facts = try {
            packageFacts(clonePackage)
        } catch (_: Exception) {
            return outcome // A6: PM throw keeps the reported outcome, never invents one
        }
        return when (outcome) {
            is InstallOutcome.Success ->
                if (facts != null) outcome else InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED)

            is InstallOutcome.Failed ->
                if (facts != null && intent == InstallIntent.FreshInstall && identityMatches(facts)) {
                    InstallOutcome.Success(reconciled = true)
                } else {
                    outcome
                }

            is InstallOutcome.PendingUserAction -> outcome
        }
    }

    /**
     * A6: both the version and the signer must be known AND equal; an unknown
     * signer (multiple signers, unreadable certificate) is never an upgrade proof.
     */
    private fun identityMatches(installed: InstalledPackageFacts): Boolean {
        val expected = expectedFacts() ?: return false
        val installedSigner = installed.signerKeyId ?: return false
        val expectedSigner = expected.signerKeyId ?: return false
        return installed.versionCode == expected.versionCode && installedSigner == expectedSigner
    }
}
