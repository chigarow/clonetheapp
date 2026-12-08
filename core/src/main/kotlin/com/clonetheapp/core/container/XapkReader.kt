package com.clonetheapp.core.container

import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.StreamLimiter
import java.io.File
import java.util.zip.ZipFile

/**
 * XAPK extraction over the names [planLayout] resolved from manifest.json
 * (council F1, round 2: selection and the obb refusal live in the shared dispatch).
 */
internal class XapkReader(private val limits: RebuildLimits = RebuildLimits()) {
    fun members(zip: ZipFile, names: List<String>, workDir: File): List<File> {
        val dir = File(workDir, "xapk")
        val limiter = StreamLimiter(limits)
        return names.map { name -> extractEntry(zip, name, File(dir, name), limiter) }
    }
}