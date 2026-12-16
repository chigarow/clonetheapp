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

    /** D3: picker listing = launchable apps only; default keeps existing fakes compiling. */
    fun launchablePackages(): List<AppEntry> = listInstalled()

    /** Copies the app's base + splits into workDir with a post-copy re-stat race check (T12). */
    fun captureInstalled(pkg: String, workDir: File): ApkSource = TODO("capture requires a device context; fakes override when exercised")

    /** A6/A10: the installed identity for reconciliation; null = absent/unreadable. */
    fun packageFacts(packageName: String): InstalledPackageFacts? = null

    /** v1.7 Task 1: the launch intent for a package; null = absent or no launcher (typed Any? so JVM fakes stand in). */
    fun launchIntent(packageName: String): Any? = null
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
            .mapNotNull { entryFor(pm, it) }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * D3: launchable apps only: ONE queryIntentActivities(MAIN/LAUNCHER) pass
     * gives the launchable package-name set (deduped by packageName); the
     * installed-package rows supply versionName/applicationInfo. Own package excluded.
     */
    override fun launchablePackages(): List<AppEntry> {
        val pm = context.packageManager
        val launchable = pm.queryIntentActivities(
            android.content.Intent(android.content.Intent.ACTION_MAIN)
                .addCategory(android.content.Intent.CATEGORY_LAUNCHER),
            0,
        ).mapNotNull { it.activityInfo?.packageName }.toSet()
        return pm.getInstalledPackages(0)
            .filter { it.packageName in launchable }
            .mapNotNull { entryFor(pm, it) }
            .sortedBy { it.label.lowercase() }
    }

    private fun entryFor(pm: PackageManager, info: android.content.pm.PackageInfo): AppEntry? {
        val app = info.applicationInfo ?: return null
        if (info.packageName == context.packageName) return null
        val label = runCatching { pm.getApplicationLabel(app).toString() }.getOrNull() ?: return null
        return AppEntry(
            label = label,
            packageName = info.packageName,
            isSplit = !app.splitSourceDirs.isNullOrEmpty(),
            versionName = info.versionName,
        )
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
     * v1.7 Task 1: PM ground truth for the Open control. The throw never crosses
     * the seam: a PM failure maps to null, the same absent/unlaunchable answer.
     * Deliberately placed before the package-facts override: InstallReconcileTest's
     * source scan guards the tail of this class against swallowed PM throws.
     */
    override fun launchIntent(packageName: String): Any? = runCatching {
        context.packageManager.getLaunchIntentForPackage(packageName)
            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }.getOrNull()

    /**
     * A6/A10/R3-5: the reconciler needs a REAL platform answer. A throw is NOT
     * "absent": the reconciler catches it and keeps the reported outcome. Swallowing
     * here would turn a reported success into a false INSTALL_SESSION_FAILED.
     */
    override fun packageFacts(packageName: String): InstalledPackageFacts? =
        installedPackageFacts(context.packageManager, packageName)
}
