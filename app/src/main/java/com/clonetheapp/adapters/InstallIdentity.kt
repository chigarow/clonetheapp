package com.clonetheapp.adapters

import android.content.pm.PackageManager
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.container.MemberInspector
import com.clonetheapp.core.keys.CloneKeyHandle
import java.io.ByteArrayInputStream
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * A6: the installed identity the reconciler compares against. [signerKeyId] is
 * the current APK signer's certificate SHA-256 (the same digest MemberFacts
 * carries); null/exact matching rules live in [InstallReconciler].
 */
data class InstalledPackageFacts(
    val versionCode: Long,
    val signerKeyId: String?,
    /** Multiple current signers: identity cannot be compared to a single certificate. */
    val hasMultipleSigners: Boolean = false,
)

/** A6: the artifact's own expected identity (base member version + source certificate). */
data class ExpectedInstallFacts(val versionCode: Long, val signerKeyId: String?)

/**
 * A6: the clone's expected installed identity is the BASE member's manifest
 * version and certificate digest. The artifact is already re-signed with the
 * clone keystore, so the inspected base carries the certificate the installed
 * package must match. Any unreadable artifact means identity cannot be proven,
 * so the reconciler must not upgrade.
 */
internal fun artifactInstallFacts(
    artifact: CloneArtifact,
    inspect: (File) -> MemberFacts = { MemberInspector().inspect(it) },
): ExpectedInstallFacts? {
    val files: List<File> = when (artifact) {
        is CloneArtifact.SingleApk -> listOf(artifact.file)
        is CloneArtifact.ApksArchive -> artifact.members
    }
    val base = runCatching { files.asSequence().map(inspect).firstOrNull { it.splitName == null } }
        .getOrNull() ?: return null
    return ExpectedInstallFacts(base.versionCode, base.signerCertSha256)
}

/**
 * A6/A10: installed identity via PackageManager, off the main thread at the call
 * site. Absent package -> null; multiple signers or an empty signing identity ->
 * unknown signer (never an upgrade proof).
 */
internal fun installedPackageFacts(pm: PackageManager, packageName: String): InstalledPackageFacts? {
    val info = try {
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }
    } catch (e: PackageManager.NameNotFoundException) {
        return null
    }
    if (android.os.Build.VERSION.SDK_INT >= 28) {
        val signing = info.signingInfo
            ?: return InstalledPackageFacts(info.longVersionCode, null)
        if (signing.hasMultipleSigners()) {
            return InstalledPackageFacts(info.longVersionCode, null, hasMultipleSigners = true)
        }
        val digest = signing.apkContentsSigners.firstOrNull()?.let(::certificateKeyId)
        return InstalledPackageFacts(info.longVersionCode, digest)
    }
    @Suppress("DEPRECATION")
    val digest = info.signatures?.firstOrNull()?.let(::certificateKeyId)
    @Suppress("DEPRECATION")
    return InstalledPackageFacts(info.versionCode.toLong(), digest)
}

/** Same digest as MemberFacts.signerCertSha256 (CloneKeyHandle.keyId over the cert DER). */
internal fun certificateKeyId(signature: android.content.pm.Signature): String? = try {
    CloneKeyHandle.keyId(
        CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(signature.toByteArray())) as X509Certificate,
    )
} catch (_: Exception) {
    null
}
