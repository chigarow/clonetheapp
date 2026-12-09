package com.clonetheapp.core.container

import com.clonetheapp.core.axml.AxmlDocument
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.error.ErrorCode.ARCHIVE_LIMIT_EXCEEDED
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.zip.RebuildLimits
import com.clonetheapp.core.zip.StreamLimiter
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * True manifest package of a picked source file (council B1; hardened in fix
 * round 2, F1/F2). The layout dispatch is SHARED with [ContainerReader]
 * ([planLayout]), so the miner identifies exactly the layouts the reader
 * accepts — bundletool splits/, directory-prefixed flat sets, root-manifest
 * precedence included. The nested member scan runs under ONE shared limiter
 * (per-entry, aggregate and expansion-ratio caps abort mid-walk; F2a/A1).
 * Every failure is typed: reader refusal codes (encrypted, schema, layout, toc) propagate as-is;
 * anything else wraps as [INPUT_UNREADABLE]. Callers must NOT fall back to the
 * file name, which stays a label-only fallback.
 */
fun containerManifestPackage(
    file: File,
    device: DeviceProfile,
    limits: RebuildLimits = RebuildLimits(),
): String = try {
    when (val plan = planLayout(file, scanCentralDirectory(file), device, limits)) {
        is LayoutPlan.Plain -> ZipFile(file).use { zip ->
            val root = zip.getEntry("AndroidManifest.xml")
            zip.getInputStream(root).use { manifestPackage(it, file.name) }
        }

        is LayoutPlan.Members -> ZipFile(file).use { zip ->
            for (name in plan.names) {
                val entry = zip.getEntry(name) ?: continue
                try {
                    return memberManifestPackage(zip, entry, name, limits)
                } catch (ignored: CloneException) {
                    when (ignored.code) {
                        // Refusals with member attribution are container truth, propagate.
                        ErrorCode.ENCRYPTED_APKM_UNSUPPORTED,
                        ErrorCode.ENCRYPTED_ARCHIVE_UNSUPPORTED,
                        ErrorCode.UNSUPPORTED_CONTAINER_SCHEMA,
                        ErrorCode.OBB_UNSUPPORTED,
                        ErrorCode.UNKNOWN_CONTAINER_LAYOUT,
                        ErrorCode.INVALID_TOC,
                        ARCHIVE_LIMIT_EXCEEDED,
                        -> throw ignored

                        else -> Unit // a member without a usable manifest falls through
                    }
                } catch (ignored: IOException) {
                    // A truncated member falls through to the next one.
                }
            }
            throw CloneException(INPUT_UNREADABLE, member = file.name, detail = "no AndroidManifest.xml in the archive or its members")
        }
    }
} catch (e: CloneException) {
    throw if (e.member != null) e else CloneException(INPUT_UNREADABLE, member = file.name, detail = "${e.code.name}: ${e.detail ?: e.message}")
} catch (e: IOException) {
    throw CloneException(INPUT_UNREADABLE, member = file.name, detail = "${e.javaClass.simpleName} reading ${file.name}: ${e.message}")
}

/**
 * Scans the named member for its manifest WITHOUT extracting: streams the
 * member, skipping every preceding inner entry under ONE shared scan limiter,
 * so the per-entry, aggregate and expansion-ratio caps apply to the whole walk
 * (council A1, round 5). A huge entry, a crowd of cap-under entries or a
 * highly compressible skipped entry fails typed instead of draining unbounded.
 * The manifest bytes themselves stay bounded by MANIFEST_LIMIT.
 */
private fun memberManifestPackage(zip: ZipFile, entry: ZipEntry, member: String, limits: RebuildLimits): String {
    zip.getInputStream(entry).use { outer ->
        ZipInputStream(outer).use { inner ->
            val limiter = StreamLimiter(limits)
            var current = inner.nextEntry
            while (current != null) {
                if (current.name == "AndroidManifest.xml") {
                    return manifestPackage(inner, member)
                }
                drainBounded(inner, current, limiter, member)
                current = inner.nextEntry
            }
            throw CloneException(ErrorCode.INVALID_APK, member = member, detail = "no AndroidManifest.xml")
        }
    }
}

/**
 * Drains [input] through the scan's shared [limiter] and ends the entry with its
 * compressed size, so the expansion-ratio cap applies to skipped entries too
 * (A1/C1); per-entry and aggregate caps still abort mid-inflate.
 */
private fun drainBounded(input: InputStream, entry: ZipEntry, limiter: StreamLimiter, member: String) {
    limiter.beginEntry(member)
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        limiter.onBytes(count, member)
    }
    limiter.endEntry(entry.compressedSize, member)
}

/** Package attribute of the manifest parsed from [input]; bounded, typed on garbage. */
private fun manifestPackage(input: InputStream, member: String): String =
    AxmlDocument.parse(readBounded(input, MANIFEST_LIMIT, member)).packageName
