package com.clonemyapp.adapters

import android.content.IntentSender
import com.clonemyapp.core.error.ErrorCode
import java.io.File

enum class InstallIntent { FreshInstall, Update }

sealed interface InstallOutcome {
    data class PendingUserAction(val intentSender: IntentSender) : InstallOutcome
    data class Failed(val code: ErrorCode) : InstallOutcome
    data object Success : InstallOutcome
}

/**
 * PackageInstaller session seam (Task 12 implements the pinned protocol:
 * unique member names, openWrite -> stream -> fsync -> close -> single commit).
 */
interface InstallAdapter {
    fun install(members: List<File>, clonePackage: String, intent: InstallIntent): InstallOutcome
}
