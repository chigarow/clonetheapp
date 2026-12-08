package com.clonetheapp.core.container

import com.clonetheapp.core.error.ErrorCode
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SetValidatorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val device = DeviceProfile(listOf("arm64-v8a"), 35, 420)

    private fun facts(
        fileName: String = "base.apk",
        packageName: String = "com.clonetheapp.fixture",
        versionCode: Long = 1,
        versionMajor: Int? = null,
        splitName: String? = null,
        isFeatureSplit: Boolean = false,
        configForSplit: String? = null,
        minSdk: Int? = 26,
        signer: String? = "fixture-signer",
        requiredSplitTypes: List<String> = emptyList(),
        splitTypes: List<String> = emptyList(),
    ) = MemberFacts(
        fileName = fileName,
        packageName = packageName,
        versionCode = versionCode,
        versionMajor = versionMajor,
        splitName = splitName,
        isFeatureSplit = isFeatureSplit,
        configForSplit = configForSplit,
        minSdk = minSdk,
        hasUsesSdk = minSdk != null,
        targetSdk = 35,
        revisionCode = null,
        requiredSplitTypes = requiredSplitTypes,
        signerCertSha256 = signer,
        splitTypes = splitTypes,
    )

    private fun validate(vararg members: MemberFacts) = SetValidator.validate(members.toList(), device)

    @Test
    fun compatibleSetPasses() {
        validate(
            facts(),
            facts(fileName = "config.arm64_v8a.apk", splitName = "config.arm64_v8a"),
        )
    }

    @Test
    fun missingBaseIsTyped() {
        expectClone(ErrorCode.MISSING_BASE) {
            validate(facts(fileName = "config.en.apk", splitName = "config.en"))
        }
    }

    @Test
    fun multipleBasesIsTyped() {
        expectClone(ErrorCode.MULTIPLE_BASES, "second-base.apk") {
            validate(facts(), facts(fileName = "second-base.apk"))
        }
    }

    @Test
    fun duplicateSplitIsTyped() {
        expectClone(ErrorCode.DUPLICATE_SPLIT, "config.en.apk") {
            validate(
                facts(),
                facts(fileName = "config.en.apk", splitName = "config.en"),
                facts(fileName = "config.en.apk", splitName = "config.en"),
            )
        }
    }

    @Test
    fun packageMismatchIsTyped() {
        expectClone(ErrorCode.PACKAGE_MISMATCH, "config.en.apk") {
            validate(facts(), facts(fileName = "config.en.apk", splitName = "config.en", packageName = "com.other"))
        }
    }

    @Test
    fun versionCodeMismatchIsTyped() {
        expectClone(ErrorCode.VERSION_CODE_MISMATCH, "config.en.apk") {
            validate(facts(), facts(fileName = "config.en.apk", splitName = "config.en", versionCode = 2))
        }
    }

    @Test
    fun versionMajorMismatchIsTyped() {
        expectClone(ErrorCode.VERSION_CODE_MISMATCH, "config.en.apk") {
            validate(facts(), facts(fileName = "config.en.apk", splitName = "config.en", versionMajor = 1))
        }
    }

    @Test
    fun signerMismatchIsTyped() {
        expectClone(ErrorCode.SOURCE_SIGNER_MISMATCH, "config.en.apk") {
            validate(facts(), facts(fileName = "config.en.apk", splitName = "config.en", signer = "other-signer"))
        }
    }

    @Test
    fun missingConfigTargetIsMissingSplitDependency() {
        expectClone(ErrorCode.MISSING_SPLIT_DEPENDENCY, "config.feature.en.apk") {
            validate(
                facts(),
                facts(fileName = "config.feature.en.apk", splitName = "config.feature.en", configForSplit = "featureMissing"),
            )
        }
    }

    @Test
    fun configTargetOnBaseIsInvalidSplitGraph() {
        expectClone(ErrorCode.INVALID_SPLIT_GRAPH, "base.apk") {
            validate(facts(configForSplit = "config.en"))
        }
    }

    @Test
    fun selfReferencingSplitIsInvalidSplitGraph() {
        expectClone(ErrorCode.INVALID_SPLIT_GRAPH, "config.en.apk") {
            validate(
                facts(),
                facts(fileName = "config.en.apk", splitName = "config.en", configForSplit = "config.en"),
            )
        }
    }

    @Test
    fun featureSplitDependencyResolves() {
        validate(
            facts(),
            facts(fileName = "featureX.apk", splitName = "featureX", isFeatureSplit = true),
            facts(
                fileName = "config.featureX.en.apk",
                splitName = "config.featureX.en",
                configForSplit = "featureX",
            ),
        )
    }

    @Test
    fun requiredSplitTypeMustBePresent() {
        expectClone(ErrorCode.MISSING_REQUIRED_SPLIT_TYPE, "base.apk") {
            validate(facts(requiredSplitTypes = listOf("config.en")))
        }
    }

    @Test
    fun requiredSplitTypePresentPasses() {
        validate(
            facts(requiredSplitTypes = listOf("config.en")),
            facts(fileName = "config.en.apk", splitName = "config.en"),
        )
    }

    @Test
    fun requiredSplitTypeSatisfiedByMemberSplitTypes() {
        // Modern targeted-splits set (real-world shape, Tailscale 1.106): base
        // requires TYPES; config splits carry them via android:splitTypes.
        validate(
            facts(requiredSplitTypes = listOf("base__abi", "base__density")),
            facts(fileName = "config.arm64_v8a.apk", splitName = "config.arm64_v8a", splitTypes = listOf("base__abi")),
            facts(fileName = "config.xxhdpi.apk", splitName = "config.xxhdpi", splitTypes = listOf("base__density")),
        )
    }

    @Test
    fun requiredSplitTypeWithoutAnyCarrierIsTyped() {
        expectClone(ErrorCode.MISSING_REQUIRED_SPLIT_TYPE, "base.apk") {
            validate(
                facts(requiredSplitTypes = listOf("base__abi")),
                facts(fileName = "config.en.apk", splitName = "config.en", splitTypes = listOf("base__density")),
            )
        }
    }

    @Test
    fun minSdkAboveDeviceIsDeviceIncompatible() {
        expectClone(ErrorCode.DEVICE_INCOMPATIBLE, "base.apk") {
            validate(facts(minSdk = 40))
        }
    }

    @Test
    fun splitMinSdkAboveDeviceIsDeviceIncompatible() {
        expectClone(ErrorCode.DEVICE_INCOMPATIBLE, "config.en.apk") {
            validate(facts(), facts(fileName = "config.en.apk", splitName = "config.en", minSdk = 40))
        }
    }
}
