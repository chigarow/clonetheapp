package com.clonetheapp.adapters

import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.SOURCE_CHANGED_DURING_CAPTURE
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Installed-app capture race (plan Task 12 Step 3 RED): the post-copy re-stat
 * must reject any pre/post stat drift with SOURCE_CHANGED_DURING_CAPTURE.
 * The stat function is injectable, so the race is exercised on pure JVM.
 */
class CaptureRaceTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `capture copies base and splits into the work dir`() {
        val base = File(tmp.root, "src/base.apk").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2, 3)) }
        val split = File(tmp.root, "src/split_en.apk").apply { writeBytes(byteArrayOf(4, 5, 6, 7)) }
        val work = File(tmp.root, "work")
        val source = InstalledAppCapture.capture("com.src", listOf(base, split), work) as ApkSource.InstalledAppSource
        assertEquals("com.src", source.packageName)
        assertEquals(2, source.files.size)
        assertArrayEquals(base.readBytes(), source.files[0].readBytes())
        assertArrayEquals(split.readBytes(), source.files[1].readBytes())
    }

    @Test
    fun `source changed during copy fails typed`() {
        val base = File(tmp.root, "src/base.apk").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        var call = 0
        val shifting = { files: List<File> ->
            call++
            if (call == 1) InstalledAppCapture.statAll(files) // pre-copy: original
            else listOf(FileStat(files[0].path, lengthBytes = 999, modifiedMs = 5)) // post-copy: replaced
        }
        val error = captureError("com.src", listOf(base), File(tmp.root, "work"), shifting)
        assertEquals(SOURCE_CHANGED_DURING_CAPTURE, error.code)
    }

    @Test
    fun `source file list changing during copy fails typed`() {
        val base = File(tmp.root, "src/base.apk").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        val split = File(tmp.root, "src/split_en.apk").apply { writeBytes(byteArrayOf(2)) }
        var call = 0
        val losesSplit = { files: List<File> ->
            call++
            if (call == 1) InstalledAppCapture.statAll(files) else InstalledAppCapture.statAll(listOf(files[0]))
        }
        val error = captureError("com.src", listOf(base, split), File(tmp.root, "work"), losesSplit)
        assertEquals(SOURCE_CHANGED_DURING_CAPTURE, error.code)
    }

    @Test
    fun `stable source passes the re stat`() {
        val base = File(tmp.root, "src/base.apk").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1, 2)) }
        val source = InstalledAppCapture.capture("com.src", listOf(base), File(tmp.root, "work")) as ApkSource.InstalledAppSource
        assertEquals(1, source.files.size)
    }

    private fun captureError(
        pkg: String,
        files: List<File>,
        work: File,
        stat: (List<File>) -> List<FileStat>,
    ): CloneException {
        try {
            InstalledAppCapture.capture(pkg, files, work, stat)
        } catch (e: CloneException) {
            return e
        }
        throw AssertionError("expected SOURCE_CHANGED_DURING_CAPTURE")
    }
}
