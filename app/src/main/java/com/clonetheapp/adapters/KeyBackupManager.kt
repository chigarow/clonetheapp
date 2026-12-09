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

/** B6/B8: a canceled SAF pick is not a failure; the caller re-enables silently. */
internal const val CANCELED_PICK_DETAIL = "pick canceled"

/**
 * B8/A13: owns a passphrase for exactly ONE crypto call and zeroes the caller's
 * array afterwards, on success or failure. The array is never copied to a
 * String here; the manager seam gets the same instance the caller handed in.
 */
internal fun <T> withPassphraseZeroed(passphrase: CharArray, crypto: (CharArray) -> T): Result<T> =
    try {
        Result.success(crypto(passphrase))
    } catch (e: Throwable) {
        Result.failure(e)
    } finally {
        passphrase.fill('\u0000')
    }

/**
 * Clone-key backup seam wiring the T6 key store export/import; implemented in
 * Task 12. B8: the passphrase rides as CharArray and is zeroed by the manager
 * after the crypto call, so it never lingers as an interned String.
 */
interface KeyBackupManager {
    fun export(passphrase: CharArray, onResult: (Result<Unit>) -> Unit)
    fun import(passphrase: CharArray, onResult: (Result<Unit>) -> Unit)
}

/**
 * Real manager over T6 CloneKeyStore. Export writes the encrypted backup into
 * the app's external files dir (grab it from a file manager). Import owns the
 * SAF file pick (T11 ledger minor): it launches ACTION_OPEN_DOCUMENT and the
 * picked document is imported in [onPicked] from MainActivity.onActivityResult.
 * Crypto runs off the main thread; results are marshaled back to it.
 *
 * B4: the picked document is staged with a hard [MAX_KEY_BACKUP_BYTES] cap
 * (INPUT_UNREADABLE on breach) and the partial file is always deleted.
 * B6/B8: a canceled pick clears the passphrase slot and still invokes the
 * callback (typed cancel), so the dialog re-enables its control.
 */
class AndroidKeyBackupManager(private val activity: Activity) : KeyBackupManager {
    private val keysDir = File(activity.filesDir, "keys")
    private val backupFile = File(activity.getExternalFilesDir(null) ?: activity.filesDir, BACKUP_FILE)
    private val main = Handler(Looper.getMainLooper())
    private var pendingPassphrase: CharArray? = null
    private var pendingImport: ((Result<Unit>) -> Unit)? = null

    override fun export(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        Thread {
            // B8/A13: zero after the crypto call, whatever it does.
            val result = withPassphraseZeroed(passphrase) {
                val handle = CloneKeyStore.loadOrCreate(keysDir)
                CloneKeyStore.exportEncrypted(handle, passphrase, backupFile)
            }
            main.post { onResult(result) }
        }.start()
    }

    override fun import(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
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
        pendingPassphrase = null // B8: the slot never outlives the pick, canceled or not
        if (uri == null) {
            passphrase?.fill('\u0000')
            // B6: the exit path must re-enable the control; typed as the pinned code.
            main.post {
                callback?.invoke(Result.failure(CloneException(INPUT_UNREADABLE, BACKUP_FILE, CANCELED_PICK_DETAIL)))
            }
            return
        }
        if (callback == null) {
            passphrase?.fill('\u0000')
            return
        }
        Thread {
            val result = withPassphraseZeroed(passphrase ?: CharArray(0)) { secret ->
                try {
                    val file = File.createTempFile("key-backup", ".bin", activity.cacheDir)
                    try {
                        val input = activity.contentResolver.openInputStream(uri)
                            ?: throw CloneException(INPUT_UNREADABLE, BACKUP_FILE, "SAF stream unavailable")
                        stageBounded(input, file, MAX_KEY_BACKUP_BYTES, BACKUP_FILE, INPUT_UNREADABLE)
                        CloneKeyStore.importEncrypted(file, secret, keysDir)
                    } finally {
                        file.delete()
                    }
                    Unit
                } catch (e: CloneException) {
                    throw e
                } catch (e: Exception) {
                    throw CloneException(INPUT_UNREADABLE, BACKUP_FILE, "cannot import key backup: ${e.message}")
                }
            }
            main.post { callback(result) }
        }.start()
    }

    companion object {
        const val REQUEST_PICK_BACKUP = 4002
        private const val BACKUP_FILE = "clone-key-backup.bin"
    }
}
