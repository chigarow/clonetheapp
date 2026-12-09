package com.clonetheapp.core.container

import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.StreamLimiter
import java.io.File
import java.util.zip.ZipFile

/**
 * .apks extraction over the names [planLayout] resolved (council F1, round 2:
 * selection lives in the shared dispatch; this class only extracts bounded).
 */
internal class ApksReader(private val limits: RebuildLimits = RebuildLimits()) {
    fun flat(zip: ZipFile, names: List<String>, workDir: File): List<File> {
        val dir = File(workDir, "flat")
        val limiter = StreamLimiter(limits)
        return names.map { name -> extractEntry(zip, name, File(dir, name), limiter) }
    }

    fun bundletool(zip: ZipFile, names: List<String>, workDir: File): List<File> {
        val dir = File(workDir, "bundletool")
        val limiter = StreamLimiter(limits)
        return names.map { path -> extractEntry(zip, path, File(dir, path), limiter) }
    }
}