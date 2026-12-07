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

/**
 * SAF file-pick seam (round 3, A3): stateless for picks. [openApk] only
 * launches the picker; [onPicked] is the heavy delivery (staging + mining)
 * whose result lands through the callbacks the VM supplies AT DELIVERY TIME.
 * The adapter holds no pick state, so a stale cancellation can never clear a
 * newer pick's callbacks.
 */
interface SafAdapter {
    /** Launches the system pick (fix round 3, A3: launch only, no callbacks). */
    fun openApk()

    /**
     * Heavy delivery for the launcher result (fix round 2, F2): runs wherever
     * the shell schedules it; exactly one callback fires per call. The uri is
     * platform-opaque (`Any?`) so the seam stays unit-testable without
     * android.jar stubs; the real adapter casts.
     */
    fun onPicked(uri: Any?, onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit)
}

/**
 * Real SAF pick (round 3, A3): ACTION_OPEN_DOCUMENT; the chosen document is
 * staged into cacheDir/picks (the pipeline streams from it later), and the
 * summary carries the TRUE manifest package (council B1: the file name is only
 * the label fallback). Stateless between openApk and onPicked: callbacks are
 * supplied per delivery, so a stale cancellation cannot invalidate a newer
 * pick. Staging/mining failures are typed INPUT_UNREADABLE through the
 * delivery's onError — no filename-identity fallback.
 */
class SafSourceAdapter(
    private val activity: Activity,
    private val device: DeviceProfile,
    private val limits: RebuildLimits = RebuildLimits(),
) : SafAdapter {
    private val picksDir = File(activity.cacheDir, "picks")

    /** The staged pick the pipeline consumes; null until a file was picked this session. */
    var lastPicked: File? = null
        private set

    override fun openApk() {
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

    /** Heavy delivery (staging + mining) for the launcher result; callbacks fire on completion. */
    override fun onPicked(uri: Any?, onPicked: (SourceSummary) -> Unit, onError: (CloneException) -> Unit) {
        val picked = uri as? Uri
        if (picked == null) {
            onError(CloneException(INPUT_UNREADABLE, member = "pick", detail = "no document"))
            return
        }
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
            onError(CloneException(INPUT_UNREADABLE, member = name, detail = "${e.javaClass.simpleName} staging $name: ${e.message}"))
            return
        } catch (e: CloneException) {
            onError(e)
            return
        }
        lastPicked = staged
        val pkg = try {
            containerManifestPackage(staged, device, limits)
        } catch (e: CloneException) {
            onError(e)
            return
        }
        onPicked(SourceSummary(pkg, staged.nameWithoutExtension, resolvedLabel = null))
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
