package com.clonemyapp.adapters

import com.clonemyapp.core.container.CloneArtifact
import com.clonemyapp.core.error.CloneException
import com.clonemyapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import com.clonemyapp.core.error.ErrorCode.OUTPUT_WRITE_FAILED
import com.clonemyapp.domain.CloneState
import com.clonemyapp.domain.SourceSummary
import com.clonemyapp.ui.CloneViewModel
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FIX 5: storage failures are typed (ENOSPC/EDQUOT -> INSUFFICIENT_STORAGE,
 * T9 rules) and surface as a Failed state; file work stays off the main thread.
 */
class OutputStoreErrorMappingTest {

    // --- typed storage mapping (mirrors ApksWriter.outputFailure) ---

    @Test
    fun `enospc message maps to insufficient storage`() {
        val e = storageFailure(IOException("write failed: No space left on device"), "x.apk")
        assertEquals(INSUFFICIENT_STORAGE, e.code)
    }

    @Test
    fun `edquot message maps to insufficient storage`() {
        val e = storageFailure(IOException("Disk quota exceeded"), "x.apk")
        assertEquals(INSUFFICIENT_STORAGE, e.code)
    }

    @Test
    fun `file system exception reason maps to insufficient storage`() {
        val e = storageFailure(FileSystemException("/data/x.apk", null, "No space left on device"), "x.apk")
        assertEquals(INSUFFICIENT_STORAGE, e.code)
    }

    @Test
    fun `ordinary io failure maps to output write failed`() {
        val e = storageFailure(IOException("Input/output error"), "x.apk")
        assertEquals(OUTPUT_WRITE_FAILED, e.code)
    }

    // --- VM surfacing (Failed state from Done) ---

    private class ThrowingKeep : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> =
            throw CloneException(OUTPUT_WRITE_FAILED, outerArtifactName(artifact), "disk gone")

        override fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit) = onResult(Result.success(Unit))
    }

    private class FailingExport : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(outerArtifactFile(artifact))
        override fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit) {
            onResult(Result.failure(CloneException(OUTPUT_WRITE_FAILED, outerArtifactName(artifact), "saf write failed")))
        }
    }

    private fun doneVm(output: OutputStore): CloneViewModel {
        val vm = vm(output)
        vm.pickApkFile()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue(vm.state is CloneState.Done)
        return vm
    }

    @Test
    fun `keep failure surfaces a failed state`() {
        val vm = doneVm(ThrowingKeep())
        vm.keep()
        val state = vm.state
        assertTrue("keep failure must surface Failed", state is CloneState.Failed)
        assertEquals(OUTPUT_WRITE_FAILED, (state as CloneState.Failed).code)
    }

    @Test
    fun `saf export failure surfaces a failed state`() {
        val vm = doneVm(FailingExport())
        vm.export()
        val state = vm.state
        assertTrue("export failure must surface Failed", state is CloneState.Failed)
        assertEquals(OUTPUT_WRITE_FAILED, (state as CloneState.Failed).code)
    }
}

private fun vm(output: OutputStore): CloneViewModel = CloneViewModel(
    saf = object : SafAdapter {
        override fun openApk(onPicked: (SourceSummary) -> Unit) =
            onPicked(SourceSummary("com.foo", "Photos", resolvedLabel = "Photos"))
    },
    installedApps = object : InstalledAppsAdapter {
        override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
    },
    installAdapter = object : InstallAdapter {
        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            onResult: (InstallOutcome) -> Unit,
        ) = onResult(InstallOutcome.Success)
    },
    output = output,
    runPipeline = { spec, _ -> CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk")) },
    ioDispatcher = Dispatchers.Unconfined,
    scope = CoroutineScope(Dispatchers.Unconfined),
)

private fun outerArtifactName(artifact: CloneArtifact): String = when (artifact) {
    is CloneArtifact.SingleApk -> artifact.file.name
    is CloneArtifact.ApksArchive -> artifact.file.name
}

private fun outerArtifactFile(artifact: CloneArtifact): File = when (artifact) {
    is CloneArtifact.SingleApk -> artifact.file
    is CloneArtifact.ApksArchive -> artifact.file
}
