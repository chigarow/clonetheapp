package com.clonetheapp

import android.app.Instrumentation
import android.content.Context
import com.clonetheapp.core.keys.CloneKeyStore
import java.io.File

/**
 * Device test FILE (executed in T13; Android provider compatibility is a
 * device concern). Bare framework pattern (see InstallAdapterDeviceTest):
 * T13's CloneInstrumentationRunner invokes each `run*` method.
 */
class KeyProviderDeviceTest {

    private fun check(name: String, ok: Boolean) {
        if (!ok) throw AssertionError("FAILED: $name")
    }

    /**
     * T6 key store on a real Android provider-backed filesystem: generate,
     * export encrypted, import into a fresh dir, assert the same key material
     * identity via keyId.
     */
    fun runKeyRoundTrip(instrumentation: Instrumentation, context: Context) {
        // Idempotent across runs: hermetic throwaway dirs (never the app's live
        // keys dir), wiped at entry so every invocation starts clean.
        val keysDir = File(context.filesDir, "device-keys").apply { deleteRecursively() }
        val outDir = File(context.cacheDir, "device-keys-backup").apply { deleteRecursively(); mkdirs() }
        val backup = File(outDir, "clone-key-backup.bin")

        val original = CloneKeyStore.loadOrCreate(keysDir)
        CloneKeyStore.exportEncrypted(original, "correct horse".toCharArray(), backup)
        check("export writes a non-empty backup", backup.length() > 0)

        val imported = CloneKeyStore.importEncrypted(backup, "correct horse".toCharArray(), File(outDir, "restored"))
        check("imported key has the same identity", original.keyId == imported.keyId)

        val wrongPass = try {
            CloneKeyStore.importEncrypted(backup, "wrong".toCharArray(), File(outDir, "wrong"))
            false
        } catch (expected: Exception) {
            true
        }
        check("wrong passphrase is rejected", wrongPass)
    }
}
