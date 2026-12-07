package com.clonemyapp.adapters

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.clonemyapp.core.axml.AxmlDocument
import com.clonemyapp.core.container.ApkSource
import com.clonemyapp.domain.SourceSummary
import java.io.File
import java.util.zip.ZipFile

/** SAF file-pick seam: hands the shell a mined source summary. Implemented in Task 12. */
interface SafAdapter {
    fun openApk(onPicked: (SourceSummary) -> Unit)
}

/**
 * Real SAF pick: ACTION_OPEN_DOCUMENT, the chosen document is staged into
 * cacheDir/picks (the pipeline streams from it later), and the summary is mined
 * from the binary manifest (package) + display name (file base). A manifest that
 * will not parse stays lenient here: the pipeline types the real failure at run
 * time, so the interface needs no error channel.
 */
class SafSourceAdapter(private val activity: Activity) : SafAdapter {
    private val picksDir = File(activity.cacheDir, "picks")
    private var pending: ((SourceSummary) -> Unit)? = null

    /** The staged pick the pipeline consumes; null until a file was picked this session. */
    var lastPicked: File? = null
        private set

    override fun openApk(onPicked: (SourceSummary) -> Unit) {
        pending = onPicked
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/vnd.android.package-archive", "application/octet-stream", "application/zip"),
            )
        }
        activity.startActivityForResult(pick, REQUEST_PICK_APK)
    }

    /** Routes from MainActivity.onActivityResult (request code [REQUEST_PICK_APK]). */
    fun onPicked(uri: Uri?) {
        val callback = pending
        pending = null
        if (uri == null || callback == null) return // canceled pick: nothing changes
        val resolver = activity.contentResolver
        val name = queryDisplayName(uri) ?: "picked.apk"
        picksDir.mkdirs()
        val staged = File(picksDir, name)
        resolver.openInputStream(uri)!!.use { input ->
            staged.outputStream().use { input.copyTo(it, COPY_BUFFER_BYTES) }
        }
        lastPicked = staged
        val pkg = runCatching {
            ZipFile(staged).use { zip ->
                val entry = zip.getEntry(MANIFEST_ENTRY) ?: throw IllegalStateException("no manifest")
                zip.getInputStream(entry).use { AxmlDocument.parse(it.readBytes()).packageName }
            }
        }.getOrNull() ?: staged.nameWithoutExtension
        callback(SourceSummary(pkg, staged.nameWithoutExtension, resolvedLabel = null))
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    companion object {
        const val REQUEST_PICK_APK = 4005
        private const val MANIFEST_ENTRY = "AndroidManifest.xml"
        private const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
