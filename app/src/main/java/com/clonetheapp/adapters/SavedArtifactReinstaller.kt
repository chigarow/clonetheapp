package com.clonetheapp.adapters

import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.container.ContainerReader
import com.clonetheapp.core.container.DeviceProfile
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.MISSING_BASE
import com.clonetheapp.core.sign.ApkSignerService
import java.io.File

/**
 * Saved-artifact reinstall (plan Task 12): opens a saved .apks/.apk, verifies
 * EVERY member against the ORIGINAL bytes with T6's signer, then streams the
 * original members through [InstallAdapter] unchanged. No patching, no
 * re-signing; identity is the base member's manifest, never clone_meta.json.
 * The outcome arrives asynchronously through the adapter's callback.
 */
class SavedArtifactReinstaller(
    private val installAdapter: InstallAdapter,
    private val reader: ContainerReader = ContainerReader(),
    private val signer: ApkSignerService = ApkSignerService(),
) {
    fun reinstall(
        apksOrApk: File,
        scratch: File,
        device: DeviceProfile,
        onResult: (InstallOutcome) -> Unit,
    ) {
        try {
            val set = reader.open(ApkSource.FileSource(apksOrApk), scratch, device)
            set.members.forEach { signer.verify(it) }
            val base = set.facts.firstOrNull { it.splitName == null }
                ?: throw CloneException(MISSING_BASE, member = apksOrApk.name, detail = "no base member to reinstall")
            installAdapter.install(set.members, base.packageName, InstallIntent.FreshInstall, onResult)
        } catch (e: CloneException) {
            onResult(InstallOutcome.Failed(e.code))
        }
    }
}
