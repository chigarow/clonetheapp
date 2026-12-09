package com.clonetheapp.adapters

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.clonetheapp.core.container.ApkSource
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.SOURCE_CHANGED_DURING_CAPTURE
import java.io.File

/** One installed launcher app offered as a clone source. */
data class AppEntry(
    val label: String,
    val packageName: String,
    val isSplit: Boolean,
    val versionName: String?,
)

/** Installed-app source seam (QUERY_ALL_PACKAGES list + capture live in Task 12). */
interface InstalledAppsAdapter {
    fun listInstalled(): List<AppEntry>

    /** Copies the app's base + splits into workDir with a post-copy re-stat race check (T12). */
    fun captureInstalled(pkg: String, workDir: File): ApkSource = TODO("capture requires a device context; fakes override when exercised")

    /** A6/A10: the installed identity for reconciliation; null = absent/unreadable. */
    fun packageFacts(packageName: String): InstalledPackageFacts? = null
}

/** Deterministic collision suffixing for equal basenames: a.apk, a-1.apk, ... */
internal fun uniqueNames(names: List<String>): List<String> {
    val taken = mutableSetOf<String>()
    return names.map { name ->
        var candidate = name
        var n = 1
        while (candidate in taken) {
            val dot = name.lastIndexOf('.')
            candidate = if (dot <= 0) "$name-$n" else "${name.substring(0, dot)}-$n${name.substring(dot)}"
            n++
        }
        taken += candidate
        candidate
    }
}

/**
 * Installed-app picker filter: literal, case-insensitive substring over the
 * label and package name. A blank or whitespace-only query restores the full
 * list unchanged (order preserved); the query is never regex-compiled.
 */
internal fun filterAppEntries(entries: List<AppEntry>, query: String): List<AppEntry> =
    if (query.isBlank()) {
        entries
    } else {
        entries.filter {
            it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true)
        }
    }

/**
 * Typed capture fix (plan Task 3 Step 5): a package that vanished between the
 * picker listing and the run is SOURCE_CHANGED_DURING_CAPTURE, never a raw
 * NameNotFoundException. [lookup] is injectable for the JVM test.
 */
internal fun capturePaths(pkg: String, lookup: (String) -> ApplicationInfo?): List<File> {
    val app = lookup(pkg)
        ?: throw CloneException(SOURCE_CHANGED_DURING_CAPTURE, member = pkg, detail = "package not installed")
    val paths = listOfNotNull(app.sourceDir, *app.splitSourceDirs.orEmpty())
    if (paths.isEmpty()) throw CloneException(SOURCE_CHANGED_DURING_CAPTURE, member = pkg, detail = "no source paths")
    return paths.map(::File)
}

/** One captured source file's identity for the post-copy re-stat. */
data class FileStat(val path: String, val lengthBytes: Long, val modifiedMs: Long)

/**
 * Installed-app capture: stat before, copy flat into workDir (collision-suffixed
 * basenames), re-stat after. Any drift in path set, size or mtime between the
 * two stats is SOURCE_CHANGED_DURING_CAPTURE. [stat] is injectable for the JVM
 * race test (CaptureRaceTest); production uses [statAll].
 */
object InstalledAppCapture {
    fun capture(
        pkg: String,
        sourcePaths: List<File>,
        workDir: File,
        stat: (List<File>) -> List<FileStat> = ::statAll,
    ): ApkSource {
        require(sourcePaths.isNotEmpty()) { "capture needs at least the base APK" }
        val before = stat(sourcePaths)
        workDir.mkdirs()
        val copied = uniqueNames(sourcePaths.map { it.name }).mapIndexed { index, name ->
            val target = File(workDir, name)
            File(workDir, ".$name.tmp").let { tmp ->
                tmp.outputStream().use { out -> sourcePaths[index].inputStream().use { it.copyTo(out, COPY_BUFFER_BYTES) } }
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    throw CloneException(SOURCE_CHANGED_DURING_CAPTURE, member = pkg, detail = "cannot stage $name")
                }
            }
            target
        }
        // Re-stat after the copy: any drift in path set, size or mtime is the race.
        if (stat(sourcePaths) != before) {
            copied.forEach { it.delete() }
            throw CloneException(SOURCE_CHANGED_DURING_CAPTURE, member = pkg, detail = "source files changed during capture")
        }
        return ApkSource.InstalledAppSource(copied, pkg)
    }

    fun statAll(files: List<File>): List<FileStat> =
        files.map { FileStat(it.path, it.length(), it.lastModified()) }

    private const val COPY_BUFFER_BYTES = 64 * 1024
}

/** Real seam over QUERY_ALL_PACKAGES + application source paths (thin). */
class PackageInstalledAppsAdapter(private val context: Context) : InstalledAppsAdapter {
    override fun listInstalled(): List<AppEntry> {
        val pm = context.packageManager
        return pm.getInstalledPackages(0)
            .mapNotNull { info ->
                val app = info.applicationInfo ?: return@mapNotNull null
                if (info.packageName == context.packageName) return@mapNotNull null
                val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrNull()
                    ?: return@mapNotNull null
                AppEntry(
                    label = label,
                    packageName = info.packageName,
                    isSplit = !app.splitSourceDirs.isNullOrEmpty(),
                    versionName = info.versionName,
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    override fun captureInstalled(pkg: String, workDir: File): ApkSource {
        val pm = context.packageManager
        val paths = capturePaths(pkg) { name ->
            try {
                pm.getApplicationInfo(name, 0)
            } catch (e: PackageManager.NameNotFoundException) {
                null // typed by capturePaths, never leaked raw
            }
        }
        return InstalledAppCapture.capture(pkg, paths, workDir)
    }

    /**
     * A6/A10/R3-5: the reconciler needs a REAL platform answer. A throw is NOT
     * "absent": the reconciler catches it and keeps the reported outcome. Swallowing
     * here would turn a reported success into a false INSTALL_SESSION_FAILED.
     */
    override fun packageFacts(packageName: String): InstalledPackageFacts? =
        installedPackageFacts(context.packageManager, packageName)
}
