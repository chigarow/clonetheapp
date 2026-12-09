package com.clonetheapp.core.container

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode

/**
 * Cross-member validation of an inspected APK set, run before ApkSet is built so
 * every rejection is a typed source error with the offending member attached.
 *
 * Set-internal rules: one base, unique split names, one package / version /
 * signer identity, resolvable configForSplit dependencies, and every declared
 * required split type present. The device rule (pinned installability check):
 * a member whose minSdkVersion exceeds the device SDK cannot run there.
 * targetSdkVersion above the device SDK is legal on Android and never rejects.
 */
object SetValidator {
    fun validate(facts: List<MemberFacts>, device: DeviceProfile) {
        val bases = facts.filter { it.splitName == null }
        val base = bases.firstOrNull() ?: throw CloneException(ErrorCode.MISSING_BASE)
        if (bases.size > 1) {
            throw CloneException(ErrorCode.MULTIPLE_BASES, member = bases[1].fileName)
        }

        val splits = facts.filter { it.splitName != null }
        val duplicate = splits.groupingBy { it.splitName!! }.eachCount().entries.firstOrNull { it.value > 1 }
        if (duplicate != null) {
            throw CloneException(ErrorCode.DUPLICATE_SPLIT, member = splits.last { it.splitName == duplicate.key }.fileName)
        }

        for (member in facts) {
            if (member.packageName != base.packageName) {
                throw CloneException(ErrorCode.PACKAGE_MISMATCH, member = member.fileName)
            }
            if (member.versionCode != base.versionCode || member.versionMajor != base.versionMajor) {
                throw CloneException(ErrorCode.VERSION_CODE_MISMATCH, member = member.fileName)
            }
            if (member.signerCertSha256 != base.signerCertSha256) {
                throw CloneException(ErrorCode.SOURCE_SIGNER_MISMATCH, member = member.fileName)
            }
        }

        val splitNames = splits.mapNotNull { it.splitName }.toSet()
        for (split in splits) {
            val dependency = split.configForSplit
            // Absent or empty configForSplit means "configures the base".
            if (dependency.isNullOrEmpty()) continue
            if (dependency == split.splitName) {
                throw CloneException(ErrorCode.INVALID_SPLIT_GRAPH, member = split.fileName)
            }
            if (dependency !in splitNames) {
                throw CloneException(ErrorCode.MISSING_SPLIT_DEPENDENCY, member = split.fileName)
            }
        }
        if (!base.configForSplit.isNullOrEmpty()) {
            throw CloneException(ErrorCode.INVALID_SPLIT_GRAPH, member = base.fileName)
        }

        // A required split type is satisfied by a classic split NAME or by any
        // member carrying the type via modern targeted-splits splitTypes
        // (e.g. base requires "base__abi"; split_config.arm64_v8a declares it).
        val availableTypes = splitNames + facts.flatMapTo(mutableSetOf()) { it.splitTypes }
        for (member in facts) {
            for (type in member.requiredSplitTypes) {
                if (type !in availableTypes) {
                    throw CloneException(
                        ErrorCode.MISSING_REQUIRED_SPLIT_TYPE,
                        member = member.fileName,
                        detail = type,
                    )
                }
            }
        }

        for (member in facts) {
            val minSdk = member.minSdk ?: continue
            if (minSdk > device.sdk) {
                throw CloneException(
                    ErrorCode.DEVICE_INCOMPATIBLE,
                    member = member.fileName,
                    detail = "minSdk $minSdk exceeds device sdk ${device.sdk}",
                )
            }
        }
    }
}
