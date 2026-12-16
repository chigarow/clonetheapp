package com.clonetheapp.ui

import android.view.View
import com.clonetheapp.core.container.CloneArtifact
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.pipeline.CloneSpec
import com.clonetheapp.domain.CloneState
import com.clonetheapp.domain.SourceSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import com.google.android.material.R as MaterialR

/** Task 5 pure render policy: install spinner visibility + result banner color mapping. */
class ResultRenderPolicyTest {

    private val done = CloneState.Done(CloneArtifact.SingleApk(File("/fake/clone.apk")), installBlockedBy = null)
    private val failed = CloneState.Failed(ErrorCode.INPUT_UNREADABLE)
    private val installPending = CloneState.InstallPending(intentSender = null)
    private val otherStates = listOf(
        CloneState.Idle,
        CloneState.SourceReady(
            SourceSummary("com.foo", "foo.apk", resolvedLabel = null),
            suggestedPackage = "com.foo2",
            suggestedLabel = "Foo 2",
        ),
        CloneState.FormConfirmed(CloneSpec("com.foo", "com.foo2", labelLiteral = null, keepOriginalLabel = false)),
        CloneState.Running(stage = "cloning", progressPct = 50),
    )

    @Test fun `install spinner shows only while install pending`() {
        assertTrue("spinner must show during InstallPending", installProgressVisible(installPending))
        for (state in otherStates + done + failed) {
            assertFalse("spinner must stay hidden for $state", installProgressVisible(state))
        }
    }

    // Task 2: Open CTA render policy (Done branch only; council beta blockedBy dim).
    @Test fun `launchable clean shows open only`() {
        assertEquals(OpenActionViews(View.VISIBLE, View.GONE, View.GONE), openActionViews(CloneLaunchState.LAUNCHABLE))
    }

    @Test fun `launchable with a blocker keeps both open and install`() {
        assertEquals(
            OpenActionViews(View.VISIBLE, View.VISIBLE, View.GONE),
            openActionViews(CloneLaunchState.LAUNCHABLE, ErrorCode.UPDATE_SIGNER_MISMATCH),
        )
    }

    @Test fun `installed unlaunchable hides open and shows install with hint`() {
        assertEquals(
            OpenActionViews(View.GONE, View.VISIBLE, View.VISIBLE),
            openActionViews(CloneLaunchState.INSTALLED_UNLAUNCHABLE),
        )
    }

    @Test fun `absent hides open and shows install without hint`() {
        assertEquals(OpenActionViews(View.GONE, View.VISIBLE, View.GONE), openActionViews(CloneLaunchState.ABSENT))
    }

    @Test fun `unknown hides open and shows install without hint`() {
        assertEquals(OpenActionViews(View.GONE, View.VISIBLE, View.GONE), openActionViews(CloneLaunchState.UNKNOWN))
    }

    @Test fun `result banner color maps done and failed containers and nothing else`() {
        assertEquals(MaterialR.attr.colorPrimaryContainer, resultBannerColor(done))
        assertEquals(MaterialR.attr.colorErrorContainer, resultBannerColor(failed))
        for (state in otherStates + installPending) {
            assertEquals("banner must be transparent for $state", 0, resultBannerColor(state))
        }
    }
}
