package com.clonetheapp.adapters

import com.clonetheapp.core.error.ErrorCode.INSTALL_SESSION_FAILED
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B9 (bug hunt): PackageInstaller status can disagree with PackageManager (device
 * gate T4A/T4B). The outcome is reconciled against the installed package: a
 * reported failure whose package is actually present is a success; a reported
 * success whose package is absent is a typed failure. Presence cannot prove that
 * an UPDATE applied, so update failures are never upgraded.
 */
class InstallReconcileTest {

    private val reconciler = InstallReconciler(packagePresent = { it == "com.clone" })

    @Test
    fun `failed status with the package present reconciles to success`() {
        assertEquals(
            InstallOutcome.Success(reconciled = true),
            reconciler.reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `success status with the package absent is a typed failure`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler.reconcile("com.gone", InstallIntent.FreshInstall, InstallOutcome.Success()),
        )
    }

    @Test
    fun `presence cannot prove an update applied`() {
        assertEquals(
            InstallOutcome.Failed(INSTALL_SESSION_FAILED),
            reconciler.reconcile("com.clone", InstallIntent.Update, InstallOutcome.Failed(INSTALL_SESSION_FAILED)),
        )
    }

    @Test
    fun `pending user action passes through untouched`() {
        assertEquals(
            InstallOutcome.PendingUserAction(intentSender = null),
            reconciler.reconcile("com.clone", InstallIntent.FreshInstall, InstallOutcome.PendingUserAction(intentSender = null)),
        )
    }
}
