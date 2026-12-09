package com.clonetheapp.adapters

import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.ARCHIVE_LIMIT_EXCEEDED
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.keys.CloneKeyStore
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 (bug hunt): SAF pickup staging is bounded by a byte cap and never leaves a
 * partial staged file behind; a key-backup import is capped by the format's
 * maximum and maps an overrun to the pinned INPUT_UNREADABLE.
 */
class BoundedStagingTest {

    private val staged: File = File(Files.createTempDirectory("bounded-staging").toFile(), "staged.bin")

    @Test
    fun `pick over the cap fails ARCHIVE_LIMIT_EXCEEDED and leaves no staged file`() {
        val thrown = runCatching {
            stageBounded(ByteArrayInputStream(ByteArray(65)), staged, 64, "pick.apk", ARCHIVE_LIMIT_EXCEEDED)
        }.exceptionOrNull()
        assertTrue("over-cap staging must be a typed failure, was $thrown", thrown is CloneException)
        assertEquals(ARCHIVE_LIMIT_EXCEEDED, (thrown as CloneException).code)
        assertFalse("failed staging must not leave a partial file", staged.exists())
    }

    @Test
    fun `pick at exactly the cap is accepted`() {
        stageBounded(ByteArrayInputStream(ByteArray(64)), staged, 64, "pick.apk", ARCHIVE_LIMIT_EXCEEDED)
        assertEquals(64, staged.length())
    }

    @Test
    fun `key backup staging cap matches the core format ceiling`() {
        assertEquals(
            "A9: the staging cap must be the core format ceiling, or a 9-16 MiB file copies fully before the typed reject",
            CloneKeyStore.MAX_BACKUP_BYTES.toLong(),
            MAX_KEY_BACKUP_BYTES,
        )
    }

    @Test
    fun `key backup over the cap maps INPUT_UNREADABLE and leaves no staged file`() {
        val thrown = runCatching {
            stageBounded(ByteArrayInputStream(ByteArray(9)), staged, 8, "clone-key-backup.bin", INPUT_UNREADABLE)
        }.exceptionOrNull()
        assertTrue("over-cap backup staging must be a typed failure, was $thrown", thrown is CloneException)
        assertEquals(INPUT_UNREADABLE, (thrown as CloneException).code)
        assertFalse(staged.exists())
    }
}
