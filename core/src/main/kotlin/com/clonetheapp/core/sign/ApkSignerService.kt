package com.clonetheapp.core.sign

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INVALID_APK
import com.clonetheapp.core.error.ErrorCode.SIGNATURE_VERIFICATION_FAILED
import com.clonetheapp.core.keys.CloneKeyHandle
import java.io.File
import java.util.zip.ZipFile

/** Outcome of signature verification: schemes that verified and the signer cert fingerprint. */
data class VerifiedInfo(val schemes: Set<Int>, val signerCertSha256: String)

/**
 * Signs rebuilt APKs (v2+v3, optional v1) with preserved T5 alignment, and verifies
 * outputs, reporting which schemes carried a valid signature. Verification failure of
 * any kind is SIGNATURE_VERIFICATION_FAILED. Failures attribute to the caller's source
 * [member] when given, else to the working file's name.
 */
class ApkSignerService {
    /** Signs [input] into [output]; [member] names the source member in a failure. */
    fun sign(input: File, output: File, key: CloneKeyHandle, includeV1: Boolean, member: String? = null) {
        val signer = ApkSigner.SignerConfig.Builder(
            "CLONE", key.privateKey, listOf(key.certificate),
        ).build()
        try {
            ApkSigner.Builder(listOf(signer))
                .setInputApk(input)
                .setOutputApk(output)
                .setMinSdkVersion(SIGN_MIN_SDK)
                .setV1SigningEnabled(includeV1)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                .setV4SigningEnabled(false)
                .setAlignmentPreserved(true)
                .setLibraryPageAlignmentBytes(16384)
                .build()
                .sign()
        } catch (e: CloneException) {
            throw e
        } catch (e: Exception) {
            throw CloneException(INVALID_APK, member ?: input.name, "cannot sign APK: ${e.message}")
        }
    }

    /** Verifies [file]; [member] names the source member in a failure. */
    fun verify(file: File, member: String? = null): VerifiedInfo {
        val result = try {
            // v1 is only checked by the verifier below API 24, so derive the checked
            // floor from whether the APK actually carries a JAR signature.
            val v1Carried = ZipFile(file).use { zip -> zip.getEntry(V1_MANIFEST_ENTRY) != null }
            ApkVerifier.Builder(file)
                .setMinCheckedPlatformVersion(if (v1Carried) V1_FLOOR else V2_FLOOR)
                .setMaxCheckedPlatformVersion(MAX_CHECKED_PLATFORM)
                .build()
                .verify()
        } catch (e: CloneException) {
            throw e
        } catch (e: Exception) {
            throw CloneException(SIGNATURE_VERIFICATION_FAILED, member ?: file.name, "verification could not run: ${e.message}")
        }
        if (!result.isVerified)
            throw CloneException(
                SIGNATURE_VERIFICATION_FAILED, member ?: file.name,
                result.errors.joinToString("; ") { issue -> issue.toString() },
            )
        val cert = result.signerCertificates.firstOrNull()
            ?: throw CloneException(SIGNATURE_VERIFICATION_FAILED, member ?: file.name, "no signer certificate found")
        val schemes = buildSet {
            if (result.isVerifiedUsingV1Scheme) add(1)
            if (result.isVerifiedUsingV2Scheme) add(2)
            if (result.isVerifiedUsingV3Scheme) add(3)
        }
        return VerifiedInfo(schemes, CloneKeyHandle.keyId(cert))
    }

    /**
     * Spec §5 v1 floor: platforms below 24 verify JAR signatures only, so a member whose
     * manifest lacks uses-sdk (minSdk unknown) requires v1. Callers pass each member's
     * manifest-derived minSdk (MemberFacts.minSdk) and apply the answer to ALL members.
     */
    fun requiresV1(minSdk: Int?): Boolean = minSdk == null || minSdk < SIGN_MIN_SDK

    fun signerMatches(a: CloneKeyHandle, b: CloneKeyHandle): Boolean = a.certificate == b.certificate

    private companion object {
        const val SIGN_MIN_SDK = 24
        const val V1_FLOOR = 23
        const val V2_FLOOR = 24
        const val MAX_CHECKED_PLATFORM = 35
        const val V1_MANIFEST_ENTRY = "META-INF/MANIFEST.MF"
    }
}
