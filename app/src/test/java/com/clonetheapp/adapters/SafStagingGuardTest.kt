package com.clonetheapp.adapters

import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A8 (round 2): a provider that throws SecurityException from openInputStream
 * must become a typed INPUT_UNREADABLE, never escape the pick's IO coroutine.
 * A12 (round 2): staging checks free space BEFORE copying (cap or known size
 * plus a margin), typed OUTPUT_WRITE_FAILED when the device cannot hold it.
 */
class SafStagingGuardTest {

    private val staged: File = File(Files.createTempDirectory("saf-guard").toFile(), "staged.apk")

    @Test
    fun `provider security exception is a typed input failure`() {
        val failure = openAndStagePicked(
            open = { throw SecurityException("no read grant") },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 0,
            freeBytes = { Long.MAX_VALUE },
        )
        assertEquals("a provider throw must be typed, never escape", INPUT_UNREADABLE, failure?.code)
        assertFalse(staged.exists())
    }

    @Test
    fun `null stream is a typed input failure`() {
        val failure = openAndStagePicked(
            open = { null },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 0,
            freeBytes = { Long.MAX_VALUE },
        )
        assertEquals(INPUT_UNREADABLE, failure?.code)
    }

    @Test
    fun `free space below the requirement fails before the provider is opened`() {
        var opened = false
        val failure = openAndStagePicked(
            open = { opened = true; ByteArrayInputStream(ByteArray(8)) },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 500,
            freeBytes = { 499 },
        )
        assertEquals("R3-11: a full volume is INSUFFICIENT_STORAGE, not a generic write failure", INSUFFICIENT_STORAGE, failure?.code)
        assertFalse("nothing may be opened when staging cannot fit", opened)
        assertFalse(staged.exists())
    }

    @Test
    fun `mid copy ENOSPC is a typed storage failure`() {
        val enospc = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("write failed: No space left on device")
        }
        val failure = openAndStagePicked(
            open = { enospc },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 0,
            freeBytes = { Long.MAX_VALUE },
        )
        assertEquals("R3-11: a copy that hits ENOSPC must not read as INPUT_UNREADABLE", INSUFFICIENT_STORAGE, failure?.code)
        assertFalse("the partial staged file is deleted", staged.exists())
    }

    @Test
    fun `mid copy ordinary io failure stays an input failure`() {
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("Input/output error")
        }
        val failure = openAndStagePicked(
            open = { broken },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 0,
            freeBytes = { Long.MAX_VALUE },
        )
        assertEquals(INPUT_UNREADABLE, failure?.code)
    }

    @Test
    fun `a path containing space is not a storage exhaustion`() {
        val misleading = object : java.io.InputStream() {
            override fun read(): Int = throw java.io.IOException("/storage/emulated/0/My space photos/pick.apk: read failed")
        }
        val failure = openAndStagePicked(
            open = { misleading },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 0,
            freeBytes = { Long.MAX_VALUE },
        )
        assertEquals("L5: a path substring must not read as INSUFFICIENT_STORAGE", INPUT_UNREADABLE, failure?.code)
    }

    @Test
    fun `enough free space stages the pick`() {
        val failure = openAndStagePicked(
            open = { ByteArrayInputStream(ByteArray(8)) },
            staged = staged,
            capBytes = 1024,
            name = "pick.apk",
            requiredFreeBytes = 500,
            freeBytes = { 500 },
        )
        assertNull(failure)
        assertEquals(8, staged.length())
    }

    @Test
    fun `requirement uses the known size capped by the pick cap plus margin`() {
        assertEquals(
            "a known 4 KiB pick needs its own bytes plus margin",
            4096 + 64,
            stagingRequiredBytes(capBytes = 8192, knownBytes = 4096, marginBytes = 64),
        )
        assertEquals(
            "an unknown size falls back to the full pick cap plus margin",
            8192 + 64,
            stagingRequiredBytes(capBytes = 8192, knownBytes = null, marginBytes = 64),
        )
        assertEquals(
            "an oversized known size cannot exceed the pick cap",
            8192 + 64,
            stagingRequiredBytes(capBytes = 8192, knownBytes = 12 * 1024, marginBytes = 64),
        )
        assertTrue("the margin is always additive", stagingRequiredBytes(1, 1, 1) == 2L)
    }
}
