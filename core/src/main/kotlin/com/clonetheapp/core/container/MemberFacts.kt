package com.clonetheapp.core.container

/**
 * Shared inspection record for one APK member.
 * MemberInspector derives targetSdk from explicit uses-sdk@targetSdkVersion,
 * falling back to minSdkVersion, or 1 when both are absent.
 */
data class MemberFacts(
    val fileName: String,
    val packageName: String,
    val versionCode: Long,
    val versionMajor: Int?,
    val splitName: String?,
    val isFeatureSplit: Boolean,
    val configForSplit: String?,
    val minSdk: Int?,
    val hasUsesSdk: Boolean,
    val targetSdk: Int?,
    val revisionCode: Int?,
    val requiredSplitTypes: List<String>,
    val signerCertSha256: String?,
    /** Modern targeted-splits: types this member carries (android:splitTypes). */
    val splitTypes: List<String> = emptyList(),
)
