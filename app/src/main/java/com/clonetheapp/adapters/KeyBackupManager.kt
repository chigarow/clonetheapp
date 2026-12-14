package com.clonetheapp.adapters

import android.content.Context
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

/** The exported backup file name; also the typed member for backup failures. */
internal const val KEY_BACKUP_FILE_NAME = "clone-key-backup.bin"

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
 * Clone-key backup seam wiring the T6 key store export/import. Task 7 split:
 * the manager is stateless (it holds NO pending import or passphrase), so
 * [launchImportPick] only fires the Activity-owned SAF pick and
 * [importPicked] runs the crypto for an already-picked uri. The pending
 * operation state lives in the retained CloneViewModel. B8: the passphrase
 * rides as CharArray and is zeroed by the manager after the crypto call, so
 * it never lingers as an interned String.
 */
interface KeyBackupManager {
    fun export(passphrase: CharArray, onResult: (Result<Unit>) -> Unit)

    /** Launches the SAF import pick through the Activity result contract. */
    fun launchImportPick()

    /** Imports an already-picked backup document ([uri] is a platform Uri). */
    fun importPicked(uri: Any?, passphrase: CharArray, onResult: (Result<Unit>) -> Unit)
}

/**
 * Safe VM constructor default so call sites that never touch key backup need
 * no manager: every operation zeroes its passphrase and fails typed.
 */
internal object UnavailableKeyBackupManager : KeyBackupManager {
    private fun unavailable(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        passphrase.fill('\u0000')
        onResult(Result.failure(CloneException(INPUT_UNREADABLE, KEY_BACKUP_FILE_NAME, "key backup unavailable")))
    }

    override fun export(passphrase: CharArray, onResult: (Result<Unit>) -> Unit) = unavailable(passphrase, onResult)

    override fun launchImportPick() = Unit

    override fun importPicked(uri: Any?, passphrase: CharArray, onResult: (Result<Unit>) -> Unit) =
        unavailable(passphrase, onResult)
}

/**
 * Real manager over T6 CloneKeyStore. Activity-free (Task 7): it takes the
 * application context plus a pick launcher bound by MainActivity, the only
 * place allowed to use the Activity result contract. Export writes the
 * encrypted backup into the app's external files dir (grab it from a file
 * manager). The SAF pick launches in [launchImportPick]; the picked document
 * is imported in [importPicked], routed there by the retained ViewModel from
 * MainActivity.onActivityResult. Crypto runs off the main thread; results
 * are marshaled back to it. The manager holds no pending state.
 *
 * B4: the picked document is staged with a hard [MAX_KEY_BACKUP_BYTES] cap
 * (INPUT_UNREADABLE on breach) and the partial file is always deleted.
 * B6/B8: a canceled pick zeroes the passphrase and still invokes the
 * callback (typed cancel), so the VM re-enables its controls.
 */
class AndroidKeyBackupManager(
    context: Context,
    private val pickLauncher: (Intent, Int) -> Unit,
) : KeyBackupManager {
    private val appContext = context.applicationContext
    private val keysDir = File(appContext.filesDir, "keys")
    private val backupFile = File(appContext.getExternalFilesDir(null) ?: appContext.filesDir, KEY_BACKUP_FILE_NAME)
    private val main = Handler(Looper.getMainLooper())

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

    override fun launchImportPick() {
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        pickLauncher(pick, REQUEST_PICK_BACKUP)
    }

    override fun importPicked(uri: Any?, passphrase: CharArray, onResult: (Result<Unit>) -> Unit) {
        val pickedUri = uri as? Uri
        if (pickedUri == null) {
            passphrase.fill('\u0000')
            // B6: the exit path must re-enable the control; typed as the pinned code.
            main.post {
                onResult(Result.failure(CloneException(INPUT_UNREADABLE, KEY_BACKUP_FILE_NAME, CANCELED_PICK_DETAIL)))
            }
            return
        }
        Thread {
            val result = withPassphraseZeroed(passphrase) { secret ->
                try {
                    val file = File.createTempFile("key-backup", ".bin", appContext.cacheDir)
                    try {
                        val input = appContext.contentResolver.openInputStream(pickedUri)
                            ?: throw CloneException(INPUT_UNREADABLE, KEY_BACKUP_FILE_NAME, "SAF stream unavailable")
                        stageBounded(input, file, MAX_KEY_BACKUP_BYTES, KEY_BACKUP_FILE_NAME, INPUT_UNREADABLE)
                        CloneKeyStore.importEncrypted(file, secret, keysDir)
                    } finally {
                        file.delete()
                    }
                    Unit
                } catch (e: CloneException) {
                    throw e
                } catch (e: Exception) {
                    throw CloneException(INPUT_UNREADABLE, KEY_BACKUP_FILE_NAME, "cannot import key backup: ${e.message}")
                }
            }
            main.post { onResult(result) }
        }.start()
    }

    companion object {
        const val REQUEST_PICK_BACKUP = 4002
    }
}
