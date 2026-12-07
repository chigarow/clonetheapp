package com.clonemyapp.core.container

import com.clonemyapp.core.error.ErrorCode
import java.io.File
import java.util.zip.ZipFile

/**
 * .apks handling: flat archives list top-level `*.apk` entries; bundletool
 * archives carry toc.pb, whose variant selection decides the members.
 */
internal class ApksReader {
    fun flat(zip: ZipFile, entries: List<CdEntry>, workDir: File): List<File> {
        val dir = File(workDir, "flat")
        return entries
            .filter { '/' !in it.name && it.name.endsWith(".apk") }
            .map { extractEntry(zip, it.name, File(dir, it.name)) }
    }

    fun bundletool(zip: ZipFile, workDir: File, device: DeviceProfile): List<File> {
        val paths = TocMiner.selectVariant(readEntry(zip, "toc.pb", TOC_LIMIT, ErrorCode.INVALID_TOC), device)
        val dir = File(workDir, "bundletool")
        return paths.map { path -> extractEntry(zip, path, File(dir, path)) }
    }
}
