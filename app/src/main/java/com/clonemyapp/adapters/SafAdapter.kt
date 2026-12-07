package com.clonemyapp.adapters

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.clonemyapp.core.container.ApkSource
import com.clonemyapp.core.container.DeviceProfile
import com.clonemyapp.core.container.containerManifestPackage
import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonemyapp.core.zip.RebuildLimits
import com.clonemyapp.domain.SourceSummary
import java.io.File
import java.io.IOException

/** SAF file-pick seam: hands the shell a mined source summary. Implemented in Task 12. */
interface SafAdapter {
    /**
     * Launches the pick; [onPicked] fires later (fix round 2, F2: heavy staging
     * + mining run on the VM's io dispatcher via the delivery entry point, not
     * inside the launcher callback).
     */
    fun openApk(onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit = {})

    /**
     * Delivery entry point for the launcher result (fix round 2, F2): routes
     * the picked uri into the adapter, whose heavy work then runs wherever the
     * shell schedules it. The uri stays platform-opaque (`Any?`) so the VM seam
     * is unit-testable without android.jar stubs; the real adapter casts.
     * Default no-op for fakes that deliver synchronously.
     */
    fun onPicked(uri: Any?) {}
}

/**
 * Real SAF pick: ACTION_OPEN_DOCUMENT, the chosen document is staged into
 * cacheDir/picks (the pipeline streams from it later), and the summary carries
 * the TRUE manifest package (council B1: the file name is only the label
 * fallback). Identity mining and staging failures are typed INPUT_UNREADABLE
 * through [SafAdapter.onError] — no filename-identity fallback.
 */
class SafSourceAdapter(
    private val activity: Activity,
    private val device: DeviceProfile,
    private val limits: RebuildLimits = RebuildLimits(),
) : SafAdapter {
    private val picksDir = File(activity.cacheDir, "picks")
    private var pending: ((SourceSummary) -> Unit)? = null
    private var pendingError: ((CloneException) -> Unit)? = null

    /** The staged pick the pipeline consumes; null until a file was picked this session. */
    var lastPicked: File? = null
        private set

    override fun openApk(onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit) {
        pending = onPicked
        pendingError = onError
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

    /** Routes from MainActivity.onActivityResult through the VM's io dispatcher. */
    override fun onPicked(uri: Any?) {
        val picked = uri as? Uri
        val callback = pending
        val onError = pendingError
        pending = null
        pendingError = null
        if (picked == null || callback == null) return // canceled pick: nothing changes
        val resolver = activity.contentResolver
        val name = queryDisplayName(picked) ?: "picked.apk"
        picksDir.mkdirs()
        val staged = File(picksDir, name)
        try {
            // B4: a null stream (or a throw) is a typed failure, never `!!`.
            val input = resolver.openInputStream(picked)
                ?: throw CloneException(INPUT_UNREADABLE, member = name, detail = "SAF stream unavailable")
            input.use { source ->
                staged.outputStream().use { source.copyTo(it, COPY_BUFFER_BYTES) }
            }
        } catch (e: IOException) {
            onError?.invoke(CloneException(INPUT_UNREADABLE, member = name, detail = "${e.javaClass.simpleName} staging $name: ${e.message}"))
            return
        } catch (e: CloneException) {
            onError?.invoke(e)
            return
        }
        lastPicked = staged
        val pkg = try {
            containerManifestPackage(staged, device, limits)
        } catch (e: CloneException) {
            onError?.invoke(e)
            return
        }
        callback(SourceSummary(pkg, staged.nameWithoutExtension, resolvedLabel = null))
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    companion object {
        const val REQUEST_PICK_APK = 4005
        private const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
