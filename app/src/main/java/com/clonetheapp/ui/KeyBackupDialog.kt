package com.clonetheapp.ui

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Context
import android.view.LayoutInflater
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import com.clonetheapp.R
import com.clonetheapp.adapters.KeyBackupManager

/**
 * Reachable key-backup entry point (spec section 5 v1 UI): export with a
 * passphrase or import from a previously exported file. Wired to the
 * [KeyBackupManager] seam; the real manager lands in Task 12.
 */
object KeyBackupDialog {
    fun show(context: Context, manager: KeyBackupManager) {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_key_backup, null)
        val exportPass = view.findViewById<EditText>(R.id.edt_export_passphrase)
        val importPass = view.findViewById<EditText>(R.id.edt_import_passphrase)
        fun report(result: Result<Unit>, verb: Int) {
            Toast.makeText(
                context,
                if (result.isSuccess) verb else R.string.key_backup_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.key_backup_title)
            .setView(view)
            .setNegativeButton(R.string.cancel, null)
            .create()
        view.findViewById<Button>(R.id.btn_export_key).setOnClickListener {
            manager.export(exportPass.text.toString()) { report(it, R.string.key_exported) }
        }
        view.findViewById<Button>(R.id.btn_import_key).setOnClickListener {
            manager.import(importPass.text.toString()) { report(it, R.string.key_imported) }
        }
        dialog.show()
    }
}
