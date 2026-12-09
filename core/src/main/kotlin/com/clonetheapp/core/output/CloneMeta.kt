package com.clonetheapp.core.output

import java.io.File

/**
 * clone_meta.json is a UTF-8 object with exactly these five camelCase fields.
 * Version and creation time are JSON integers; packages and key id are strings.
 * It is informational only, never an install input or a source of member names.
 */
data class CloneMeta(
    val originalPackage: String,
    val originalVersionCode: Long,
    val clonePackage: String,
    val keyId: String,
    val createdAtEpochMs: Long,
) {
    internal fun jsonBytes(): ByteArray {
        fun quote(value: String) = buildString {
            append('"')
            for (char in value) when {
                char == '"' || char == '\\' -> { append('\\'); append(char) }
                char.code < 32 || char.isSurrogate() -> {
                    append("\\u")
                    append(char.code.toString(16).padStart(4, '0'))
                }
                else -> append(char)
            }
            append('"')
        }
        return ("{\"originalPackage\":" + quote(originalPackage) +
            ",\"originalVersionCode\":" + originalVersionCode +
            ",\"clonePackage\":" + quote(clonePackage) +
            ",\"keyId\":" + quote(keyId) +
            ",\"createdAtEpochMs\":" + createdAtEpochMs + "}").toByteArray(Charsets.UTF_8)
    }
}

/** Already signed APK, with a name derived from its parsed manifest, not its source filename. */
data class ApksMember(val file: File, val name: String, val splitName: String?)
