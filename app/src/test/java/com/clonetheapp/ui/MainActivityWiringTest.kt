package com.clonetheapp.ui

import com.clonetheapp.adapters.AppEntry
import com.clonetheapp.adapters.InstallAdapter
import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.adapters.InstallOutcome
import com.clonetheapp.adapters.InstalledAppsAdapter
import com.clonetheapp.adapters.OutputStore
import com.clonetheapp.adapters.PickDelivery
import com.clonetheapp.adapters.SafAdapter
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.CloneException
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.SourceSummary
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 (bug hunt): a recreated Activity must retain the live ViewModel and rebind
 * every platform seam to the new Activity; each pipeline run gets its own
 * scratch directory so overlapping runs can never overwrite staged members.
 */
class MainActivityWiringTest {

    private companion object {
        val summary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")
        val firstRun = CloneArtifact.SingleApk(File("/fake/first.apk"))
        val secondRun = CloneArtifact.SingleApk(File("/fake/second.apk"))
    }

    private class FakeSaf : SafAdapter {
        override fun openApk() = Unit

        override fun onPicked(uri: Any?, onPicked: (PickDelivery) -> Unit, onError: (CloneException) -> Unit) =
            onPicked(PickDelivery(summary, File("/fake/photos.apk"), displayName = "Photos"))
    }

    private class FakeInstalled : InstalledAppsAdapter {
        override fun listInstalled() = listOf(AppEntry("Photos", "com.foo", isSplit = false, versionName = "1.0"))
    }

    private class FakeInstall : InstallAdapter {
        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            onResult: (InstallOutcome) -> Unit,
        ) = onResult(InstallOutcome.Success())
    }

    private val fakeOutput = object : OutputStore {
        override fun keep(artifact: CloneArtifact): List<File> = listOf(
            when (artifact) {
                is CloneArtifact.SingleApk -> artifact.file
                is CloneArtifact.ApksArchive -> artifact.file
            },
        )

        override fun export(artifact: CloneArtifact, onResult: (Result<Unit>) -> Unit) = onResult(Result.success(Unit))
    }

    private fun newVm(
        run: suspend (CloneSpec, (String, Int) -> Unit) -> CloneArtifact,
    ) = CloneViewModel(
        saf = FakeSaf(),
        installedApps = FakeInstalled(),
        installAdapter = FakeInstall(),
        output = fakeOutput,
        runPipeline = run,
        ioDispatcher = Dispatchers.Unconfined,
        scope = CoroutineScope(Dispatchers.Unconfined),
    )

    private fun CloneViewModel.pickSource() {
        pickApkFile()
        onPickDelivered("content://setup")
    }

    @Test
    fun `every run allocates its own scratch directory`() {
        val cache = Files.createTempDirectory("run-scratch").toFile()
        val first = newRunDir(cache)
        val second = newRunDir(cache)
        assertNotEquals("two runs must not share a scratch dir", first, second)
        assertTrue("scratch dirs live under the cache dir", first.path.startsWith(cache.path))
    }

    @Test
    fun `retained vm keeps the live run and rebinds to the new sink`() {
        val gate = CompletableDeferred<CloneArtifact>()
        var rebindRuns = 0
        val vm = newVm { _, _ -> gate.await() }
        var oldSinkCalls = 0
        vm.onUpdate = { oldSinkCalls++ }
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertTrue("the run must be live before the recreation", vm.state is CloneState.Running || vm.state is CloneState.FormConfirmed)
        val callsBeforeRecreate = oldSinkCalls

        // Simulated configuration change: the SAME VM instance is retained, and the
        // shell rebinds every seam to the new Activity's instances + new sinks.
        vm.rebind(FakeSaf(), fakeOutput) { _, _ ->
            rebindRuns++
            secondRun
        }
        val newSink = mutableListOf<CloneState>()
        vm.onUpdate = { newSink += vm.state }

        gate.complete(firstRun) // the pre-recreation run finishes after the rebind
        assertEquals("the live run survives the recreation", CloneState.Done(firstRun, null), vm.state)
        assertEquals(CloneState.Done(firstRun, null), newSink.last())
        assertEquals("the destroyed Activity's sink must stop receiving updates", callsBeforeRecreate, oldSinkCalls)

        vm.cancel()
        vm.pickSource()
        vm.submit("com.foo2", "Photos 2", keepOriginalLabel = false)
        assertEquals("a post-rebind run uses the new Activity's pipeline seam", CloneState.Done(secondRun, null), vm.state)
        assertEquals(1, rebindRuns)
    }
}
