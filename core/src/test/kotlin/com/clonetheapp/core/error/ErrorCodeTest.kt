package com.clonetheapp.core.error

import org.junit.Assert.*
import org.junit.Test

class ErrorCodeTest {
    @Test fun `stable taxonomy contains exactly the 42 specified ids`() {
        val expected = """
            INPUT_UNREADABLE UNKNOWN_CONTAINER_LAYOUT UNSUPPORTED_CONTAINER_SCHEMA
            CORRUPT_ARCHIVE UNSAFE_ARCHIVE_PATH DUPLICATE_ARCHIVE_ENTRY ARCHIVE_LIMIT_EXCEEDED
            ENCRYPTED_APKM_UNSUPPORTED ENCRYPTED_ARCHIVE_UNSUPPORTED OBB_UNSUPPORTED
            INVALID_APK MALFORMED_AXML INVALID_SOURCE_SIGNATURE MISSING_BASE MULTIPLE_BASES
            DUPLICATE_SPLIT PACKAGE_MISMATCH VERSION_CODE_MISMATCH SOURCE_SIGNER_MISMATCH
            MISSING_SPLIT_DEPENDENCY INVALID_SPLIT_GRAPH MISSING_REQUIRED_SPLIT_TYPE
            SOURCE_CHANGED_DURING_CAPTURE INVALID_TOC NO_COMPATIBLE_VARIANT
            UNSUPPORTED_TARGETING_OR_DELIVERY DEVICE_INCOMPATIBLE SHARED_USER_ID_UNSUPPORTED
            PERMISSION_TREE_UNSUPPORTED UNRESOLVABLE_MANIFEST_VALUE
            UNSUPPORTED_REQUIRED_MANIFEST_REWRITE REWRITE_NAME_COLLISION
            REBUILD_VALIDATION_FAILED SIGNATURE_VERIFICATION_FAILED EXPORT_ZIP32_LIMIT_EXCEEDED
            OUTPUT_WRITE_FAILED
            INSUFFICIENT_STORAGE TARGET_SDK_INSTALL_BLOCKED UPDATE_SIGNER_MISMATCH
            VERSION_OR_REVISION_DOWNGRADE INSTALL_POLICY_BLOCKED INSTALL_SESSION_FAILED
        """.trimIndent().split(Regex("\\s+"))
        assertEquals(42, ErrorCode.entries.size)
        assertEquals(expected.toSet(), ErrorCode.entries.map { it.id }.toSet())
        assertTrue(ErrorCode.entries.all { it.message.isNotBlank() })
    }

    @Test fun `errors retain stable codes and named offending members`() {
        val codes = listOf(
            ErrorCode.OBB_UNSUPPORTED to "OBB_UNSUPPORTED",
            ErrorCode.SHARED_USER_ID_UNSUPPORTED to "SHARED_USER_ID_UNSUPPORTED",
            ErrorCode.NO_COMPATIBLE_VARIANT to "NO_COMPATIBLE_VARIANT",
            ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED to "EXPORT_ZIP32_LIMIT_EXCEEDED",
            ErrorCode.TARGET_SDK_INSTALL_BLOCKED to "TARGET_SDK_INSTALL_BLOCKED",
        )
        for ((code, id) in codes) {
            val error: Exception = CloneException(code, "base.apk", "detail")
            assertEquals("$id: detail (base.apk)", error.toString())
            assertEquals(code, (error as CloneException).code)
            assertEquals("base.apk", error.member)
            assertEquals("detail", error.detail)
        }
    }

    @Test fun `rendering omits only null fields`() {
        val code = ErrorCode.INVALID_APK
        assertEquals("INVALID_APK", CloneException(code).toString())
        assertEquals("INVALID_APK: broken", CloneException(code, detail = "broken").toString())
        assertEquals("INVALID_APK (base.apk)", CloneException(code, member = "base.apk").toString())
        assertEquals("INVALID_APK:  ()", CloneException(code, "", "").toString())
    }
}
