package com.clonemyapp.core.container

import com.clonemyapp.core.axml.AxmlDocument
import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode.INPUT_UNREADABLE
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * True manifest package of a picked source file (council B1, task 14): the
 * ROOT manifest decides for a plain APK; a container falls back to its nested
 * top-level members (any member's manifest package is the set's package; the
 * validator pins one package per set). Reads are bounded; every failure is a
 * typed [INPUT_UNREADABLE] — callers must NOT fall back to the file name,
 * which stays a label-only fallback.
 */
fun containerManifestPackage(file: File): String = try {
    ZipFile(file).use { zip ->
        val root = zip.getEntry("AndroidManifest.xml")
        if (root != null) {
            zip.getInputStream(root).use { manifestPackage(it, file.name) }
        } else {
            nestedPackage(zip, file.name)
        }
    }
} catch (e: CloneException) {
    throw CloneException(INPUT_UNREADABLE, member = e.member ?: file.name, detail = "${e.code.name}: ${e.detail ?: e.message}")
} catch (e: IOException) {
    throw CloneException(INPUT_UNREADABLE, member = file.name, detail = "${e.javaClass.simpleName} reading ${file.name}: ${e.message}")
}

/** Package attribute of the manifest parsed from [input]; bounded, typed on garbage. */
private fun manifestPackage(input: InputStream, member: String): String =
    AxmlDocument.parse(readBounded(input, MANIFEST_LIMIT, member)).packageName

/** Walks the top-level apk members (sorted) and returns the first manifest package found. */
private fun nestedPackage(zip: ZipFile, outer: String): String {
    val candidates = zip.entries().asSequence()
        .filter { '/' !in it.name && it.name.endsWith(".apk") }
        .map { it.name }
        .sorted()
        .toList()
    for (name in candidates) {
        val entry = zip.getEntry(name) ?: continue
        try {
            zip.getInputStream(entry).use { outerStream ->
                ZipInputStream(outerStream).use { inner ->
                    var current = inner.nextEntry
                    while (current != null) {
                        if (current.name == "AndroidManifest.xml") {
                            return manifestPackage(inner, name)
                        }
                        current = inner.nextEntry
                    }
                }
            }
        } catch (ignored: CloneException) {
            // A member without a usable manifest falls through to the next one.
        } catch (ignored: IOException) {
            // Ditto for a truncated member.
        }
    }
    throw CloneException(INPUT_UNREADABLE, member = outer, detail = "no AndroidManifest.xml in the archive or its members")
}
