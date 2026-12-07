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
 * SAF file-pick seam (round 3, A3; round 4, A3): stateless for picks — no
 * shared pending, no shared staged file. [openApk] only launches the picker;
 * [onPicked] is the heavy delivery (staging + mining) whose outcome carries
 * the summary AND the staged file together ([PickDelivery]), so overlapping
 * deliveries can never cross-bind. Exactly one callback fires per delivery.
 * The uri is platform-opaque (`Any?`) so the seam stays unit-testable; the
 * real adapter casts.
 */
interface SafAdapter {
    /** Launches the system pick (fix round 3, A3: launch only, no callbacks). */
    fun openApk()

    /**
     * Heavy delivery for the launcher result (staging + mining); runs wherever
     * the shell schedules it. [generation] is the VM's pick stamp (round 5,
     * critical): the staged file name embeds it (pick-<generation>-<name>), so
     * two picks with the same display name can never share one path and a
     * stale worker can never overwrite a newer delivery's bytes.
     */
    fun onPicked(uri: Any?, generation: Long, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit)
}

/** Outcome of one pick delivery: the mined summary and the file the pipeline consumes. */
data class PickDelivery(val summary: SourceSummary, val stagedFile: java.io.File)

/**
 * Real SAF pick (round 3, A3; round 4, A3): ACTION_OPEN_DOCUMENT; the chosen
 * document is staged into cacheDir/picks (the pipeline streams from it later),
 * and the summary carries the TRUE manifest package (council B1: the file name
 * is only the label fallback). Stateless between openApk and onPicked: no
 * pending callbacks, no shared staged-file field — the delivery result carries
 * its own file ([PickDelivery]), so overlapping deliveries never cross-bind.
 * Staging/mining failures are typed INPUT_UNREADABLE through the delivery's
 * onError — no filename-identity fallback.
 */
class SafSourceAdapter(
    private val activity: Activity,
    private val device: DeviceProfile,
    private val limits: RebuildLimits = RebuildLimits(),
) : SafAdapter {
    private val picksDir = File(activity.cacheDir, "picks")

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
    override fun onPicked(uri: Any?, generation: Long, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) {
        val picked = uri as? Uri
        if (picked == null) {
            onError(CloneException(INPUT_UNREADABLE, member = "pick", detail = "no document"))
            return
        }
        val resolver = activity.contentResolver
        val name = queryDisplayName(picked) ?: "picked.apk"
        picksDir.mkdirs()
        // Round 5 (critical): per-pick path — the pick generation disambiguates
        // same-name picks; the display name stays for traceability. '/' is the
        // only path-relevant character a provider-supplied name can carry.
        val staged = File(picksDir, "pick-$generation-${name.replace('/', '_')}")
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
        val pkg = try {
            containerManifestPackage(staged, device, limits)
        } catch (e: CloneException) {
            onError(e)
            return
        }
        onPicked(PickDelivery(SourceSummary(pkg, staged.nameWithoutExtension, resolvedLabel = null), staged))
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
