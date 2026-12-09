package com.clonetheapp.adapters

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.keys.CloneKeyStore
import java.io.File
import java.io.InputStream

/**
 * B4/A9: the staging cap is the CORE format ceiling, so a 9-16 MiB backup is
 * rejected at the first copy chunk with the same typed code instead of after a
 * full copy into cache. One source of truth: no app-local duplicate.
 */
internal val MAX_KEY_BACKUP_BYTES: Long = CloneKeyStore.MAX_BACKUP_BYTES.toLong()

private const val COPY_BUFFER_BYTES = 64 * 1024

/**
 * B4: stages [source] into [staged] with a hard byte cap, deleting the partial
 * file on ANY failure. [overLimit] is the caller's typed code for a cap breach
 * (ARCHIVE_LIMIT_EXCEEDED for container picks, INPUT_UNREADABLE for a key backup).
 * The source stream is always closed.
 */
internal fun stageBounded(
    source: InputStream,
    staged: File,
    limit: Long,
    member: String,
    overLimit: ErrorCode,
    bufferBytes: Int = COPY_BUFFER_BYTES,
) {
    try {
        staged.outputStream().use { out ->
            var total = 0L
            val buffer = ByteArray(bufferBytes)
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) {
                    throw CloneException(overLimit, member, "staged input exceeds the $limit-byte cap")
                }
                out.write(buffer, 0, read)
            }
        }
    } catch (e: Throwable) {
        staged.delete()
        throw e
    } finally {
        runCatching { source.close() }
    }
}
