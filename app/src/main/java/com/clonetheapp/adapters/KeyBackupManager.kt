package com.clonetheapp.adapters

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE
import com.clonetheapp.core.keys.CloneKeyStore
import java.io.File

/**
 * Clone-key backup seam wiring the T6 key store export/import; implemented in
 * Task 12. The UI entry point (Sources overflow "Key backup") is reachable in
 * Task 11. ponytail: passphrase rides as String (EditText-backed); switch to
 * CharArray when the real crypto lands in T12 if it requires it.
 */
interface KeyBackupManager {
    fun export(passphrase: String, onResult: (Result<Unit>) -> Unit)
    fun import(passphrase: String, onResult: (Result<Unit>) -> Unit)
}

/**
 * Real manager over T6 CloneKeyStore. Export writes the encrypted backup into
 * the app's external files dir (grab it from a file manager). Import owns the
 * SAF file pick (T11 ledger minor): it launches ACTION_OPEN_DOCUMENT and the
 * picked document is imported in [onPicked] from MainActivity.onActivityResult.
 * Crypto runs off the main thread; results are marshaled back to it.
 */
class AndroidKeyBackupManager(private val activity: Activity) : KeyBackupManager {
    private val keysDir = File(activity.filesDir, "keys")
    private val backupFile = File(activity.getExternalFilesDir(null) ?: activity.filesDir, BACKUP_FILE)
    private val main = Handler(Looper.getMainLooper())
    private var pendingPassphrase: String? = null
    private var pendingImport: ((Result<Unit>) -> Unit)? = null

    override fun export(passphrase: String, onResult: (Result<Unit>) -> Unit) {
        Thread {
            val result = runCatching {
                val handle = CloneKeyStore.loadOrCreate(keysDir)
                CloneKeyStore.exportEncrypted(handle, passphrase.toCharArray(), backupFile)
            }
            main.post { onResult(result) }
        }.start()
    }

    override fun import(passphrase: String, onResult: (Result<Unit>) -> Unit) {
        pendingPassphrase = passphrase
        pendingImport = onResult
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        activity.startActivityForResult(pick, REQUEST_PICK_BACKUP)
    }

    /** Routes from MainActivity.onActivityResult (request code [REQUEST_PICK_BACKUP]). */
    fun onPicked(uri: Uri?) {
        val callback = pendingImport
        val passphrase = pendingPassphrase
        pendingImport = null
        pendingPassphrase = null
        if (uri == null || callback == null) return // canceled pick: drop silently
        Thread {
            val result = runCatching {
                val file = File.createTempFile("key-backup", ".bin", activity.cacheDir)
                try {
                    activity.contentResolver.openInputStream(uri)!!.use { input ->
                        file.outputStream().use { input.copyTo(it, COPY_BUFFER_BYTES) }
                    }
                    CloneKeyStore.importEncrypted(file, passphrase.orEmpty().toCharArray(), keysDir)
                } finally {
                    file.delete()
                }
                Unit
            }.recoverCatching { e ->
                throw e as? CloneException
                    ?: CloneException(INPUT_UNREADABLE, BACKUP_FILE, "cannot import key backup: ${e.message}")
            }
            main.post { callback(result) }
        }.start()
    }

    companion object {
        const val REQUEST_PICK_BACKUP = 4002
        private const val BACKUP_FILE = "clone-key-backup.bin"
        private const val COPY_BUFFER_BYTES = 64 * 1024
    }
}
