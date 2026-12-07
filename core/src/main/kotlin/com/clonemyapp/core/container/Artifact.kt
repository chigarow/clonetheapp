package com.clonemyapp.core.container

import java.io.File

/**
 * Typed clone output. Install inputs are SingleApk or ApksArchive.members,
 * never the outer archive: an .apks archive is not an installable APK.
 */
sealed interface CloneArtifact {
    data class SingleApk(val file: File) : CloneArtifact
    data class ApksArchive(val file: File, val members: List<File>) : CloneArtifact
}
