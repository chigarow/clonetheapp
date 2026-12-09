package com.clonetheapp.core.output

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.EXPORT_ZIP32_LIMIT_EXCEEDED
import com.clonetheapp.core.zip.ZIP32_OUTPUT_CEILING

/**
 * Exact budget for UTF-8 STORED records with no extras, comments or data descriptors:
 * local header 30 + name + payload, central record 46 + name, EOCD 22 bytes.
 * ZIP64 sentinel values are excluded. Injected ceilings are exclusive, like Task 5.
 * [maxOutputOffset] bounds the end of the central directory (start of EOCD), with
 * the shared 64 KiB margin reserving space for EOCD and preventing ZIP64 output.
 */
class Zip32Budget(
    private val maxOutputOffset: Long = ZIP32_OUTPUT_CEILING,
    private val maxLocalOffset: Long = 0xFFFFFFFFL,
    private val maxCentralDirectorySize: Long = 0xFFFFFFFFL,
    private val maxCentralDirectoryOffset: Long = 0xFFFFFFFFL,
    private val maxEntrySize: Long = 0xFFFFFFFFL,
) {
    fun check(memberSizes: List<Long>, names: List<String>) {
        if (memberSizes.size != names.size) breach(null, "size/name count mismatch")
        if (names.size >= 0xFFFF) breach(null, "entry count requires ZIP64")
        var local = 0L
        var centralSize = 0L
        for (index in names.indices) {
            val name = names[index]
            val size = memberSizes[index]
            val nameBytes = name.toByteArray(Charsets.UTF_8).size
            if (nameBytes > 0xFFFF) breach(name, "UTF-8 name exceeds ZIP header field")
            if (size < 0 || size >= minOf(maxEntrySize, 0xFFFFFFFFL)) breach(name, "entry size requires ZIP64")
            if (local >= minOf(maxLocalOffset, 0xFFFFFFFFL)) breach(name, "local header offset requires ZIP64")
            local += 30L + nameBytes + size
            centralSize += 46L + nameBytes
            if (centralSize >= minOf(maxCentralDirectorySize, 0xFFFFFFFFL)) breach(name, "central directory size requires ZIP64")
        }
        if (local >= minOf(maxCentralDirectoryOffset, 0xFFFFFFFFL)) breach(null, "central directory offset requires ZIP64")
        if (local + centralSize >= minOf(maxOutputOffset, ZIP32_OUTPUT_CEILING)) breach(null, "central directory end exceeds output ceiling")
    }

    private fun breach(member: String?, detail: String): Nothing =
        throw CloneException(EXPORT_ZIP32_LIMIT_EXCEEDED, member, detail)
}
