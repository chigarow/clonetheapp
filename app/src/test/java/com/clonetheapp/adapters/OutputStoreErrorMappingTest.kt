package com.clonetheapp.adapters

import com.clonetheapp.adapters.CloneHistoryStore
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import com.clonetheapp.core.error.ErrorCode.OUTPUT_WRITE_FAILED
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.SourceSummary
import com.clonetheapp.ui.CloneViewModel
import java.io.File
import java.io.IOException
import java.nio.file.FileSystemException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FIX 5: storage failures are typed (ENOSPC/EDQUOT -> INSUFFICIENT_STORAGE,
 * T9 rules); round 2 (A7) keeps Done for a storage failure so the artifact
 * stays reachable, and a canceled pick is not a state transition.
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

    @Test
    fun `errno ENOSPC text maps to insufficient storage`() {
        val e = storageFailure(java.io.FileNotFoundException("/data/x.apk: open failed: ENOSPC (No space left on device)"), "x.apk")
        assertEquals(INSUFFICIENT_STORAGE, e.code)
    }

    // --- L3 (round-3 council lows): a canceled export cannot clear a still-true Keep failure ---

    private class FailingKeepExporting(private val outcome: ExportOutcome) : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> =
            throw CloneException(OUTPUT_WRITE_FAILED, outerArtifactName(artifact), "disk gone")

        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(outcome)
    }

    @Test
    fun `canceled export keeps a still true keep failure`() {
        val vm = doneVm(FailingKeepExporting(ExportOutcome.Canceled))
        vm.keep()
        assertEquals(OUTPUT_WRITE_FAILED, vm.storageError)
        vm.export()
        assertEquals(
            "L3: a backed-out pick cannot clear a Keep failure that is still true",
            OUTPUT_WRITE_FAILED,
            vm.storageError,
        )
        assertFalse(vm.exportInFlight)
    }

    @Test
    fun `export success clears the keep failure`() {
        val vm = doneVm(FailingKeepExporting(ExportOutcome.Exported))
        vm.keep()
        assertEquals(OUTPUT_WRITE_FAILED, vm.storageError)
        vm.export()
        assertNull("L3: a completed export proves the store works", vm.storageError)
        assertFalse(vm.exportInFlight)
    }

    // --- VM surfacing (Failed state from Done) ---

    private class ThrowingKeep : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> =
            throw CloneException(OUTPUT_WRITE_FAILED, outerArtifactName(artifact), "disk gone")

        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Exported)
    }

    private class FailingExport : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(outerArtifactFile(artifact))
        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) {
            onResult(ExportOutcome.Failed(OUTPUT_WRITE_FAILED))
        }
    }

    private class CanceledExport : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(outerArtifactFile(artifact))
        override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Canceled)
    }

    private fun doneVm(output: OutputStore): CloneViewModel {
        val vm = vm(output)
        vm.pickApkFile()
        vm.onPickDelivered("content://setup")
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue(vm.state is CloneState.Done)
        return vm
    }

    @Test
    fun `keep failure stays on done and surfaces the typed error`() {
        val vm = doneVm(ThrowingKeep())
        vm.keep()
        assertTrue("A7: a storage failure must never make the artifact unreachable", vm.state is CloneState.Done)
        assertEquals(OUTPUT_WRITE_FAILED, vm.storageError)
        assertTrue("the artifact stays reachable for retry", vm.artifact != null)
    }

    @Test
    fun `saf export failure stays on done and surfaces the typed error`() {
        val vm = doneVm(FailingExport())
        vm.export()
        assertTrue("A7: an export failure must never leave Done", vm.state is CloneState.Done)
        assertEquals(OUTPUT_WRITE_FAILED, vm.storageError)
        assertFalse("the control is re-enabled for retry", vm.exportInFlight)
    }

    @Test
    fun `canceled export keeps done and changes nothing`() {
        val vm = doneVm(CanceledExport())
        val before = vm.state
        vm.export()
        assertEquals("A7: a canceled pick is not a state transition", before, vm.state)
        assertNull("a canceled pick surfaces no error", vm.storageError)
        assertFalse(vm.exportInFlight)
    }

    // --- B7 (bug hunt): a refused persistable grant is typed, never a main-thread crash ---

    @Test
    fun `refused tree grant fires the typed revoke callback and persists nothing`() {
        var persisted: String? = null
        val failures = mutableListOf<CloneException>()
        persistTreeGrant(
            uri = "content://tree/x",
            takePermission = { throw SecurityException("no persistable grant") },
            persist = { persisted = it },
            onFailure = { failures += it },
        )
        assertNull("a refused grant must not persist the tree", persisted)
        assertEquals(OUTPUT_WRITE_FAILED, failures.single().code)
    }

    @Test
    fun `granted tree persists the uri`() {
        var persisted: String? = null
        persistTreeGrant(
            uri = "content://tree/x",
            takePermission = { },
            persist = { persisted = it },
            onFailure = { error("unexpected failure") },
        )
        assertEquals("content://tree/x", persisted)
    }

    // --- FIX (round 2): the tree-revoke callback must be marshaled to main ---

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `tree revoked callback is marshaled to the main dispatcher`() {
        val mainExec = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "test-main") }
        val ioExec = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "test-io") }
        try {
            val main = mainExec.asCoroutineDispatcher()
            val io = ioExec.asCoroutineDispatcher()

            // The store fires the revoke callback from INSIDE keep (i.e. from the
            // io dispatcher thread, exactly like mirrorToTree in production).
            val revokeDuringKeep = object : OutputStore {
                var revokeCallback: ((CloneException) -> Unit)? = null
                override fun setOnTreeRevoked(callback: ((CloneException) -> Unit)?) {
                    revokeCallback = callback
                }

                override fun keep(artifact: CloneArtifact): List<File> {
                    revokeCallback?.invoke(CloneException(OUTPUT_WRITE_FAILED, outerArtifactName(artifact), "tree revoked"))
                    return listOf(outerArtifactFile(artifact))
                }

                override fun export(artifact: CloneArtifact, onResult: (ExportOutcome) -> Unit) = onResult(ExportOutcome.Exported)
            }

            val vm = CloneViewModel(
                saf = object : SafAdapter {
                    override fun openApk() = Unit

                    override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) =
                        onPicked(PickDelivery(SourceSummary("com.foo", "Photos", resolvedLabel = "Photos"), File("/fake/photos.apk"), displayName = "Photos"))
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
                    ) = onResult(InstallOutcome.Success())
                },
                output = revokeDuringKeep,
                runPipeline = { spec, _, _, _ -> CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk")) },
                ioDispatcher = io,
                scope = CoroutineScope(main),
            )
            var revokedOn: String? = null
            val revoked = java.util.concurrent.CountDownLatch(1)
            vm.onOutputRevoked = { _ ->
                revokedOn = Thread.currentThread().name
                revoked.countDown()
            }
            vm.pickApkFile()
            vm.onPickDelivered("content://setup")
            awaitUntil(5000) { vm.state is CloneState.SourceReady }
            vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
            awaitUntil(5000) { vm.state is CloneState.Done }
            vm.keep() // runs on io; the store fires the callback from the io thread
            assertTrue("revoke callback must arrive", revoked.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(
                "the revoke callback must be dispatched to the main dispatcher, not the io thread (was on '$revokedOn')",
                revokedOn!!.startsWith("test-main"),
            )
        } finally {
            mainExec.shutdownNow()
            ioExec.shutdownNow()
        }
    }

    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition() && System.currentTimeMillis() < deadline) Thread.sleep(10)
    }
}

private fun vm(output: OutputStore): CloneViewModel = CloneViewModel(
    saf = object : SafAdapter {
        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) =
            onPicked(PickDelivery(SourceSummary("com.foo", "Photos", resolvedLabel = "Photos"), File("/fake/photos.apk"), displayName = "Photos"))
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
        ) = onResult(InstallOutcome.Success())
    },
    output = output,
    runPipeline = { spec, _, _, _ -> CloneArtifact.SingleApk(File("/fake/clones/${spec.clonePackage}.apk")) },
    ioDispatcher = Dispatchers.Unconfined,
    scope = CoroutineScope(Dispatchers.Unconfined),
    history = CloneHistoryStore(File.createTempFile("clone-history", ".json")),
)

private fun outerArtifactName(artifact: CloneArtifact): String = when (artifact) {
    is CloneArtifact.SingleApk -> artifact.file.name
    is CloneArtifact.ApksArchive -> artifact.file.name
}

private fun outerArtifactFile(artifact: CloneArtifact): File = when (artifact) {
    is CloneArtifact.SingleApk -> artifact.file
    is CloneArtifact.ApksArchive -> artifact.file
}
