package com.clonetheapp.core.container

import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.StreamLimiter
import java.io.File
import java.util.zip.ZipFile

/**
 * APKM extraction over the names [planLayout] resolved from info.json
 * (council F1, round 2: selection lives in the shared dispatch).
 */
internal class ApkmReader(private val limits: RebuildLimits = RebuildLimits()) {
    fun members(zip: ZipFile, names: List<String>, workDir: File): List<File> {
        val dir = File(workDir, "apkm")
        val limiter = StreamLimiter(limits)
        return names.map { name -> extractEntry(zip, name, File(dir, name), limiter) }
    }
}