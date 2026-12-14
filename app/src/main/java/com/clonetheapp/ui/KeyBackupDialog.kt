package com.clonetheapp.ui

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Context
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import com.clonetheapp.R
import com.clonetheapp.adapters.CANCELED_PICK_DETAIL

/**
 * B8/A13 (round 3): read a field's characters straight into a CharArray with no
 * intermediate String for the manager to outlive. Works on any CharSequence, so
 * the dialog hands an Editable directly to the manager, which zeroes the array.
 * Residual: the IME and the Editable's own backing storage are framework-owned
 * and may retain their own copies; this removes only the app-built String.
 */
internal fun CharSequence.toSecretChars(): CharArray = CharArray(length) { this[it] }

/**
 * Reachable key-backup entry point (spec section 5 v1 UI): export with a
 * passphrase or import from a previously exported file. Task 7: the dialog
 * reads and drives the retained [CloneViewModel] (busy state via
 * [keyBackupControls]); it owns no pending operation state of its own.
 * B6/B8: the triggering control is disabled while its request is in flight,
 * both fields are cleared when an action completes and on dismiss, and a
 * canceled SAF pick re-enables silently (no error toast).
 */
object KeyBackupDialog {
    fun show(context: Context, vm: CloneViewModel) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_key_backup, null)
        val exportPass = view.findViewById<EditText>(R.id.edt_export_passphrase)
        val importPass = view.findViewById<EditText>(R.id.edt_import_passphrase)
        val exportButton = view.findViewById<Button>(R.id.btn_export_key)
        val importButton = view.findViewById<Button>(R.id.btn_import_key)

        fun report(result: Result<Unit>, verb: Int) {
            if (result.exceptionOrNull()?.message == CANCELED_PICK_DETAIL) return // canceled: no toast
            Toast.makeText(
                context,
                if (result.isSuccess) verb else R.string.key_backup_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }

        // Task 7: enablement always derives from the retained VM busy flag,
        // so a dialog shown after a recreation reflects the in-flight state.
        fun syncControls() {
            val controls = keyBackupControls(vm.keyBackupBusy)
            exportButton.isEnabled = controls.exportEnabled
            importButton.isEnabled = controls.importEnabled
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.key_backup_title)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .create()

        exportButton.setOnClickListener {
            vm.startKeyBackupExport(exportPass.text.toSecretChars()) { result ->
                exportPass.text?.clear()
                importPass.text?.clear()
                syncControls()
                report(result, R.string.key_exported)
            }
            syncControls() // no superseding request while one is in flight
        }
        importButton.setOnClickListener {
            vm.startKeyBackupImport(importPass.text.toSecretChars()) { result ->
                exportPass.text?.clear()
                importPass.text?.clear()
                syncControls()
                report(result, R.string.key_imported)
            }
            syncControls()
        }
        // B8: the fields never outlive the action, whatever closes the dialog.
        // Only the EditTexts are cleared here; the VM pending passphrase is a
        // separate copy and survives a rotation dismiss (Task 7).
        dialog.setOnDismissListener {
            exportPass.text?.clear()
            importPass.text?.clear()
        }
        syncControls()
        dialog.show()
    }
}
