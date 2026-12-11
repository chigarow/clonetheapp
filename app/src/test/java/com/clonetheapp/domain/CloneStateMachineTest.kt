package com.clonetheapp.domain

import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Plan Steps 2-3 RED: transitions, keepScreenOn Running-ONLY, label defaults. */
class CloneStateMachineTest {

    private val machine = CloneStateMachine()
    private val summary = SourceSummary("com.foo", "Photos", resolvedLabel = "Photos")
    private val artifact = CloneArtifact.SingleApk(File("/tmp/photos-clone.apk"))

    private fun pick() = machine.dispatch(CloneEvent.FilePicked(summary, setOf("com.foo")))

    private fun confirm(pkg: String = "com.foo2") =
        machine.dispatch(CloneEvent.FormSubmitted(pkg, "Photos 2", keepOriginalLabel = false))

    // --- Step 2: happy path ---

    @Test fun `starts idle without keep screen on`() {
        assertEquals(CloneState.Idle, machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `happy path idle to done`() {
        pick()
        val ready = machine.state as CloneState.SourceReady
        assertEquals("com.foo2", ready.suggestedPackage)
        assertEquals("Photos 2", ready.suggestedLabel)
        confirm()
        assertEquals(CloneSpec("com.foo", "com.foo2", "Photos 2", false), (machine.state as CloneState.FormConfirmed).spec)
        machine.dispatch(CloneEvent.Progress("mining", 25))
        assertTrue(machine.state is CloneState.Running)
        assertTrue(machine.keepScreenOn)
        machine.dispatch(CloneEvent.Succeeded(artifact))
        assertEquals(CloneState.Done(artifact, null), machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `failure path from running`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("mining", 10))
        machine.dispatch(CloneEvent.Failure(ErrorCode.CORRUPT_ARCHIVE, "base.apk"))
        assertEquals(CloneState.Failed(ErrorCode.CORRUPT_ARCHIVE, "base.apk"), machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `cancel from running releases keep screen on`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("mining", 10))
        assertTrue(machine.keepScreenOn)
        machine.dispatch(CloneEvent.Canceled)
        assertEquals(CloneState.Idle, machine.state)
        assertFalse(machine.keepScreenOn)
    }

    // --- Step 2: keepScreenOn is true EXACTLY in Running (R5 binding) ---

    @Test fun `install pending does not hold keep screen on`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        assertEquals(CloneState.InstallPending(), machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `every non running state releases keep screen on`() {
        pick()
        assertFalse(machine.keepScreenOn)
        confirm()
        assertFalse(machine.keepScreenOn)
        machine.dispatch(CloneEvent.Progress("run", 10))
        assertTrue(machine.keepScreenOn)
        machine.dispatch(CloneEvent.Succeeded(artifact))
        assertFalse(machine.keepScreenOn)
    }

    // --- Step 2: install round trip from Done ---

    @Test fun `install requested then completed returns to done with same artifact`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        assertEquals(CloneState.InstallPending(), machine.state)
        machine.dispatch(CloneEvent.InstallCompleted())
        assertEquals(CloneState.Done(artifact, null), machine.state)
    }

    @Test fun `install user action ready stays in install pending`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        machine.dispatch(CloneEvent.InstallUserActionReady(intentSender = null))
        assertEquals(CloneState.InstallPending(), machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `blocked install lands in done with block and keeps keep export available`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        machine.dispatch(CloneEvent.InstallCompleted(ErrorCode.TARGET_SDK_INSTALL_BLOCKED))
        val done = machine.state as CloneState.Done
        assertSame(artifact, done.artifact)
        assertEquals(ErrorCode.TARGET_SDK_INSTALL_BLOCKED, done.installBlockedBy)
        assertTrue(machine.canKeep)
        assertTrue(machine.canExport)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `install rejection detail rides into done`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        machine.dispatch(
            CloneEvent.InstallCompleted(
                ErrorCode.INSTALL_SESSION_FAILED,
                detail = "INSTALL_FAILED_DUPLICATE_PERMISSION: redeclared com.nuvio.reshaped.permission.MIGRATE",
            ),
        )
        val done = machine.state as CloneState.Done
        assertSame(artifact, done.artifact)
        assertEquals(ErrorCode.INSTALL_SESSION_FAILED, done.installBlockedBy)
        assertFalse(done.installReconciled)
        assertEquals(
            "INSTALL_FAILED_DUPLICATE_PERMISSION: redeclared com.nuvio.reshaped.permission.MIGRATE",
            done.installBlockDetail,
        )
    }

    @Test fun `run failure detail lands on failed`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 10))
        machine.dispatch(CloneEvent.Failure(ErrorCode.CORRUPT_ARCHIVE, "base.apk", "bad central directory"))
        assertEquals(
            CloneState.Failed(ErrorCode.CORRUPT_ARCHIVE, "base.apk", "bad central directory"),
            machine.state,
        )
    }

    @Test fun `failed install session from install pending`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        machine.dispatch(CloneEvent.Failure(ErrorCode.INSTALL_SESSION_FAILED))
        assertEquals(CloneState.Failed(ErrorCode.INSTALL_SESSION_FAILED, null), machine.state)
    }

    @Test fun `done offers keep and export and cancel restarts`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        assertTrue(machine.canKeep)
        assertTrue(machine.canExport)
        machine.dispatch(CloneEvent.Canceled)
        assertEquals(CloneState.Idle, machine.state)
    }

    // --- Step 2: ignored events ---

    @Test fun `progress outside form confirmed or running is ignored`() {
        machine.dispatch(CloneEvent.Progress("run", 10))
        assertEquals(CloneState.Idle, machine.state)
        pick()
        machine.dispatch(CloneEvent.Progress("run", 10))
        assertTrue(machine.state is CloneState.SourceReady)
    }

    @Test fun `install requested outside done is ignored`() {
        machine.dispatch(CloneEvent.InstallRequested)
        assertEquals(CloneState.Idle, machine.state)
    }

    @Test fun `succeeded outside running is ignored`() {
        pick()
        machine.dispatch(CloneEvent.Succeeded(artifact))
        assertTrue(machine.state is CloneState.SourceReady)
    }

    @Test fun `file picked from source ready re targets the summary`() {
        pick()
        val other = SourceSummary("com.bar", "Notes", resolvedLabel = "Notes")
        machine.dispatch(CloneEvent.FilePicked(other, setOf("com.bar", "com.bar2")))
        val ready = machine.state as CloneState.SourceReady
        assertSame(other, ready.summary)
        assertEquals("com.bar3", ready.suggestedPackage)
    }

    // --- Step 3: label defaults ---

    @Test fun `resolved label with suffix matching package`() {
        pick()
        val ready = machine.state as CloneState.SourceReady
        assertEquals("Photos 2", ready.suggestedLabel)
    }

    @Test fun `saf filename fallback when unresolvable`() {
        machine.dispatch(CloneEvent.FilePicked(SourceSummary("com.foo", "HolidayPics", resolvedLabel = null), setOf("com.foo")))
        val ready = machine.state as CloneState.SourceReady
        assertEquals("com.foo2", ready.suggestedPackage)
        assertEquals("HolidayPics 2", ready.suggestedLabel)
    }

    @Test fun `suffix number matches skipped collisions`() {
        machine.dispatch(
            CloneEvent.FilePicked(summary, setOf("com.foo", "com.foo2", "com.foo3")),
        )
        val ready = machine.state as CloneState.SourceReady
        assertEquals("com.foo4", ready.suggestedPackage)
        assertEquals("Photos 4", ready.suggestedLabel)
    }

    @Test fun `installed app chosen builds source ready from entry`() {
        machine.dispatch(
            CloneEvent.InstalledAppChosen(
                SourceSummary("com.example.gallery", "Gallery", resolvedLabel = "Gallery"),
                setOf("com.example.gallery", "com.example.gallery2"),
            ),
        )
        val ready = machine.state as CloneState.SourceReady
        assertEquals("com.example.gallery3", ready.suggestedPackage)
        assertEquals("Gallery 3", ready.suggestedLabel)
    }

    @Test fun `keep original label submits null literal`() {
        pick()
        machine.dispatch(CloneEvent.FormSubmitted("com.foo2", labelLiteral = null, keepOriginalLabel = true))
        val spec = (machine.state as CloneState.FormConfirmed).spec
        assertNull(spec.labelLiteral)
        assertTrue(spec.keepOriginalLabel)
        assertEquals("com.foo", spec.originalPackage)
    }

    @Test fun `edited label submits literal`() {
        pick()
        machine.dispatch(CloneEvent.FormSubmitted("com.foo2", labelLiteral = "My Photos", keepOriginalLabel = false))
        val spec = (machine.state as CloneState.FormConfirmed).spec
        assertEquals("My Photos", spec.labelLiteral)
        assertFalse(spec.keepOriginalLabel)
    }

    @Test fun `invalid submission stays in source ready`() {
        pick()
        machine.dispatch(CloneEvent.FormSubmitted("Com.Foo", "x", keepOriginalLabel = false))
        assertTrue(machine.state is CloneState.SourceReady)
        machine.dispatch(CloneEvent.FormSubmitted("one", "x", keepOriginalLabel = false))
        assertTrue(machine.state is CloneState.SourceReady)
    }

    @Test fun `android namespace clone package is rejected on submit`() {
        pick()
        machine.dispatch(CloneEvent.FormSubmitted("android.foo", "x", keepOriginalLabel = false))
        assertTrue(machine.state is CloneState.SourceReady)
    }

    @Test fun `com android clone package is accepted on submit`() {
        pick()
        machine.dispatch(CloneEvent.FormSubmitted("com.android.chrome2", "x", keepOriginalLabel = false))
        assertEquals("com.android.chrome2", (machine.state as CloneState.FormConfirmed).spec.clonePackage)
    }

    // --- Fix round 1, FIX 2: early terminals from FormConfirmed ---

    @Test fun `failure before first progress from form confirmed`() {
        pick(); confirm()
        machine.dispatch(CloneEvent.Failure(ErrorCode.INVALID_APK, "base.apk"))
        assertEquals(CloneState.Failed(ErrorCode.INVALID_APK, "base.apk"), machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `succeeded before first progress from form confirmed`() {
        pick(); confirm()
        machine.dispatch(CloneEvent.Succeeded(artifact))
        assertEquals(CloneState.Done(artifact, null), machine.state)
    }

    // --- Fix round 1, FIX 1: pending install user action ---

    @Test fun `install user action ready from install pending stores sender in state`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        machine.dispatch(CloneEvent.InstallUserActionReady(null))
        assertEquals(CloneState.InstallPending(intentSender = null), machine.state)
        assertFalse(machine.keepScreenOn)
    }

    @Test fun `install user action ready from running is accepted and stored for the next request`() {
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.InstallUserActionReady(null))
        assertTrue("sender while still running must not disturb the run", machine.state is CloneState.Running)
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        assertEquals(CloneState.InstallPending(intentSender = null), machine.state)
    }

    // --- Fix round 2: outcome-driven install completion only ---

    // --- Task 3: one-touch update entry ---

    @Test fun `update started from idle enters form confirmed with the stored spec`() {
        val spec = CloneSpec("com.foo", "com.foo2", "Photos 2", false)
        machine.dispatch(CloneEvent.UpdateStarted(spec))
        assertEquals(CloneState.FormConfirmed(spec), machine.state)
    }

    @Test fun `update started outside idle leaves the state unchanged`() {
        val spec = CloneSpec("com.bar", "com.bar2", null, true)
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 10))
        val running = machine.state
        machine.dispatch(CloneEvent.UpdateStarted(spec))
        assertSame("a running clone must not be replaced by an update", running, machine.state)
        machine.dispatch(CloneEvent.Succeeded(artifact))
        val done = machine.state
        machine.dispatch(CloneEvent.UpdateStarted(spec))
        assertSame("a done result must not be replaced by an update", done, machine.state)
    }

    @Test fun `install user action ready from null sender install pending before the outcome`() {
        // Transient pre-outcome render: InstallPending(sender=null) exists between
        // InstallRequested and the adapter outcome; the UI must not treat it as final.
        pick(); confirm(); machine.dispatch(CloneEvent.Progress("run", 40))
        machine.dispatch(CloneEvent.Succeeded(artifact))
        machine.dispatch(CloneEvent.InstallRequested)
        assertEquals(CloneState.InstallPending(intentSender = null), machine.state)
        machine.dispatch(CloneEvent.InstallUserActionReady(null))
        assertEquals(CloneState.InstallPending(intentSender = null), machine.state)
        machine.dispatch(CloneEvent.InstallCompleted())
        assertEquals(CloneState.Done(artifact, null), machine.state)
    }
}
