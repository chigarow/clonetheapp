package com.clonemyapp.adapters

import com.clonemyapp.core.container.CloneArtifact
import java.io.File

/** Storage seam: Keep persists locally, Export goes through SAF. Implemented in Task 12. */
interface OutputStore {
    /** Persists the artifact for reinstall across process death; returns the stored files. */
    fun keep(artifact: CloneArtifact): List<File>

    /** Launches a SAF create-document flow for the artifact; reports the outcome. */
    fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit)
}
