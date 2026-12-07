package com.clonemyapp.core.container

import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.zip.RebuildLimits
import com.clonemyapp.core.zip.StreamLimiter
import java.io.File
import java.util.zip.ZipFile

/**
 * Schema-pinned APKM: info.json must carry `splitApks` (objects with a `file`
 * string); those names are the members. Encryption is decided by the container's
 * central-directory flags before any entry is read.
 */
internal class ApkmReader(private val limits: RebuildLimits = RebuildLimits()) {
    fun members(zip: ZipFile, entries: List<CdEntry>, workDir: File): List<File> {
        val names = memberNames(readEntry(zip, "info.json"))
        val dir = File(workDir, "apkm")
        val limiter = StreamLimiter(limits)
        return names.map { name -> extractEntry(zip, name, File(dir, name), limiter) }
    }

    private fun memberNames(json: ByteArray): List<String> {
        fun schema(detail: String): Nothing =
            throw CloneException(ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA, member = "info.json", detail = detail)
        val root = try {
            MiniJson.parse(String(json, Charsets.UTF_8))
        } catch (e: MiniJson.Malformed) {
            schema(e.message ?: "malformed json")
        }
        val obj = root as? Map<*, *> ?: schema("info.json is not an object")
        val splitApks = obj["splitApks"] as? List<*> ?: schema("splitApks missing")
        if (splitApks.isEmpty()) schema("splitApks empty")
        return splitApks.map { entry ->
            val apk = entry as? Map<*, *> ?: schema("splitApks entries must be objects")
            apk["file"] as? String ?: schema("splitApks entry missing file")
        }
    }
}
