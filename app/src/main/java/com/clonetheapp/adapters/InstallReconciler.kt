package com.clonetheapp.adapters

import com.clonetheapp.core.error.ErrorCode

/**
 * B9: reconciles a PackageInstaller outcome with PackageManager. The device gate
 * saw status and package state disagree (T4A: installed but UI stuck; T4B:
 * INSTALL_SESSION_FAILED although the package was installed). The installed
 * package is authoritative. Presence can only prove a FRESH install (an update
 * may fail while the previous version stays installed), so update failures stay
 * failures.
 */
class InstallReconciler(private val packagePresent: (String) -> Boolean) {
    fun reconcile(clonePackage: String, intent: InstallIntent, outcome: InstallOutcome): InstallOutcome {
        // PackageManager is a best-effort cross-check: a throw must not crash the
        // outcome callback; an unknown state falls back to the reported outcome.
        val present = runCatching { packagePresent(clonePackage) }.getOrDefault(false)
        return when (outcome) {
            is InstallOutcome.Success ->
                if (present) outcome else InstallOutcome.Failed(ErrorCode.INSTALL_SESSION_FAILED)
            is InstallOutcome.Failed ->
                if (present && intent == InstallIntent.FreshInstall) {
                    InstallOutcome.Success(reconciled = true)
                } else {
                    outcome
                }
            is InstallOutcome.PendingUserAction -> outcome
        }
    }
}
