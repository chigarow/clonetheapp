package com.clonemyapp.adapters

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
