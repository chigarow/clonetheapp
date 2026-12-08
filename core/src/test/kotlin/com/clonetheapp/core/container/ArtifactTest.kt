package com.clonetheapp.core.container

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ArtifactTest {
    @Test fun `install inputs are single apk or archive members never outer archive`() {
        val single: CloneArtifact = CloneArtifact.SingleApk(File("clone.apk"))
        val archive: CloneArtifact = CloneArtifact.ApksArchive(
            File("clone.apks"), listOf(File("base.apk"), File("config.arm64.apk")),
        )
        fun installInputs(artifact: CloneArtifact): List<File> = when (artifact) {
            is CloneArtifact.SingleApk -> listOf(artifact.file)
            is CloneArtifact.ApksArchive -> artifact.members
        }
        assertEquals(listOf(File("clone.apk")), installInputs(single))
        assertEquals(listOf(File("base.apk"), File("config.arm64.apk")), installInputs(archive))
        assertEquals(File("clone.apks"), (archive as CloneArtifact.ApksArchive).file)
        assertFalse(installInputs(archive).contains(archive.file))
    }
}
