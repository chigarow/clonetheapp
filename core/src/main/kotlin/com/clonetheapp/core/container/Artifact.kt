package com.clonetheapp.core.container

import java.io.File

/**
 * Typed clone output. Install inputs are SingleApk or ApksArchive.members,
 * never the outer archive: an .apks archive is not an installable APK.
 * SingleApk is a self-contained copy in the output directory; a set's members
 * live under the pipeline workDir and remain valid only until that directory
 * is deleted.
 */
sealed interface CloneArtifact {
    data class SingleApk(val file: File) : CloneArtifact
    data class ApksArchive(val file: File, val members: List<File>) : CloneArtifact
}
