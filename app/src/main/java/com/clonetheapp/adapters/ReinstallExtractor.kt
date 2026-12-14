package com.clonetheapp.adapters

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

object ReinstallExtractor {

    // ponytail: no extracted-bytes cap; artifact is an app-written private file
    // bounded at clone time by core RebuildLimits. Upgrade: total-bytes cap
    // derived from RebuildLimits if stored artifacts ever become untrusted.
    fun members(artifact: File, workDir: File): List<File>? = try {
        workDir.mkdirs()
        ZipFile(artifact).use { zip ->
            val out = mutableListOf<File>()
            for (entry in zip.entries()) {
                if (entry.isDirectory || !entry.name.endsWith(".apk")) continue
                val dest = File(workDir, "%03d-%s".format(out.size, entry.name.substringAfterLast('/')))
                zip.getInputStream(entry).use { it.copyTo(dest.outputStream()) }
                out.add(dest)
            }
            out
        }
    } catch (e: IOException) {
        null
    }
}
