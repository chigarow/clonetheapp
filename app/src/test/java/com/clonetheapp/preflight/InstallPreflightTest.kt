package com.clonetheapp.preflight

import com.clonetheapp.adapters.InstallIntent
import com.clonetheapp.core.container.MemberFacts
import com.clonetheapp.core.error.ErrorCode
import com.clonetheapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import com.clonetheapp.core.error.ErrorCode.TARGET_SDK_INSTALL_BLOCKED
import com.clonetheapp.core.error.ErrorCode.UPDATE_SIGNER_MISMATCH
import com.clonetheapp.core.error.ErrorCode.VERSION_OR_REVISION_DOWNGRADE
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * InstallPreflight policy table (plan Task 12 Step 1 RED). Floors are platform-doc
 * verified at execution time (2026-12-08), quotes recorded in task-12-report.md:
 *  - Android 14 / API 34: targetSdkVersion < 23 cannot be installed.
 *  - Android 15 / API 35 and later: targetSdkVersion < 24 cannot be installed.
 */
class InstallPreflightTest {

    private val preflight = InstallPreflight()

    private fun facts(targetSdk: Int?, minSdk: Int? = 24) = MemberFacts(
        fileName = "base.apk",
        packageName = "com.clone",
        versionCode = 5,
        versionMajor = null,
        splitName = null,
        isFeatureSplit = false,
        configForSplit = null,
        minSdk = minSdk,
        hasUsesSdk = true,
        targetSdk = targetSdk,
        revisionCode = null,
        requiredSplitTypes = emptyList(),
        signerCertSha256 = "aa",
    )

    private fun check(
        intent: InstallIntent = InstallIntent.FreshInstall,
        f: MemberFacts = facts(30),
        api: Int = 33,
        required: Long = 10,
        free: Long = 100,
        signer: Boolean? = null,
        installedVc: Long? = null,
        newVc: Long? = 5,
        rev: Pair<Int, Int>? = null,
    ): List<ErrorCode> = preflight.check(intent, f, api, required, free, signer, installedVc, newVc, rev)

    // --- targetSdk floors (boundary matrix api 33/34/35/36 x targetSdk 22/23/24) ---

    @Test
    fun `api 33 has no target sdk floor`() {
        assertEquals(emptyList<ErrorCode>(), check(api = 33, f = facts(22)))
        assertEquals(emptyList<ErrorCode>(), check(api = 33, f = facts(23)))
    }

    @Test
    fun `api 34 blocks target sdk 22 and allows 23`() {
        assertEquals(listOf(TARGET_SDK_INSTALL_BLOCKED), check(api = 34, f = facts(22)))
        assertEquals(emptyList<ErrorCode>(), check(api = 34, f = facts(23)))
    }

    @Test
    fun `api 35 blocks target sdk 23 and allows 24`() {
        assertEquals(listOf(TARGET_SDK_INSTALL_BLOCKED), check(api = 35, f = facts(23)))
        assertEquals(emptyList<ErrorCode>(), check(api = 35, f = facts(24)))
    }

    @Test
    fun `api 36 keeps the api 35 floor`() {
        assertEquals(listOf(TARGET_SDK_INSTALL_BLOCKED), check(api = 36, f = facts(23)))
        assertEquals(emptyList<ErrorCode>(), check(api = 36, f = facts(24)))
    }

    // --- storage ---

    @Test
    fun `storage shortfall blocks`() {
        assertEquals(listOf(INSUFFICIENT_STORAGE), check(required = 200, free = 100))
    }

    @Test
    fun `exact free space does not block`() {
        assertEquals(emptyList<ErrorCode>(), check(required = 100, free = 100))
    }

    @Test
    fun `table order places sdk floor before storage`() {
        assertEquals(
            listOf(TARGET_SDK_INSTALL_BLOCKED, INSUFFICIENT_STORAGE),
            check(api = 34, f = facts(22), required = 200, free = 100),
        )
    }

    // --- signer mismatch is an Update-scoped check ---

    @Test
    fun `update with differing signer blocks`() {
        assertEquals(listOf(UPDATE_SIGNER_MISMATCH), check(intent = InstallIntent.Update, signer = false))
    }

    @Test
    fun `update with matching or unknown signer does not block`() {
        assertEquals(emptyList<ErrorCode>(), check(intent = InstallIntent.Update, signer = true))
        assertEquals(emptyList<ErrorCode>(), check(intent = InstallIntent.Update, signer = null))
    }

    @Test
    fun `fresh install ignores installed signer mismatch`() {
        assertEquals(emptyList<ErrorCode>(), check(intent = InstallIntent.FreshInstall, signer = false))
    }

    // --- downgrade: versionCode then revision ---

    @Test
    fun `update with lower version code blocks`() {
        assertEquals(listOf(VERSION_OR_REVISION_DOWNGRADE), check(intent = InstallIntent.Update, installedVc = 6, newVc = 5))
    }

    @Test
    fun `update same version with revision downgrade blocks`() {
        assertEquals(
            listOf(VERSION_OR_REVISION_DOWNGRADE),
            check(intent = InstallIntent.Update, installedVc = 5, newVc = 5, rev = 3 to 2),
        )
    }

    @Test
    fun `update same version with revision upgrade does not block`() {
        assertEquals(emptyList<ErrorCode>(), check(intent = InstallIntent.Update, installedVc = 5, newVc = 5, rev = 2 to 3))
    }

    @Test
    fun `update equal version without revisions does not block`() {
        assertEquals(emptyList<ErrorCode>(), check(intent = InstallIntent.Update, installedVc = 5, newVc = 5))
    }

    @Test
    fun `fresh install ignores downgrade`() {
        assertEquals(emptyList<ErrorCode>(), check(intent = InstallIntent.FreshInstall, installedVc = 6, newVc = 5))
    }

    // --- targetSdk fallback derivation pinned on the base MemberFacts (never a re-parse) ---

    @Test
    fun `explicit target sdk wins over minSdk`() {
        assertEquals(emptyList<ErrorCode>(), check(api = 34, f = facts(targetSdk = 30, minSdk = 22)))
    }

    @Test
    fun `absent target sdk falls back to minSdk`() {
        assertEquals(emptyList<ErrorCode>(), check(api = 34, f = facts(targetSdk = null, minSdk = 23)))
        assertEquals(listOf(TARGET_SDK_INSTALL_BLOCKED), check(api = 34, f = facts(targetSdk = null, minSdk = 22)))
    }

    @Test
    fun `absent target sdk and minSdk derive 1`() {
        assertEquals(listOf(TARGET_SDK_INSTALL_BLOCKED), check(api = 34, f = facts(targetSdk = null, minSdk = null)))
    }

    // --- blocked preflight NEVER creates a session (recording fake adapter) ---

    @Test
    fun `blocked preflight never reaches the adapter`() {
        val delegate = RecordingInstall()
        val probe = PreflightProbe(facts(22), deviceApi = 34, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> probe }, delegate)
        var outcome: com.clonetheapp.adapters.InstallOutcome? = null
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.Update) { outcome = it }
        assertEquals("a blocked preflight must not create a session", 0, delegate.calls)
        assertEquals(
            com.clonetheapp.adapters.InstallOutcome.Failed(TARGET_SDK_INSTALL_BLOCKED),
            outcome,
        )
    }

    @Test
    fun `clean preflight delegates exactly once`() {
        val delegate = RecordingInstall()
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> probe }, delegate)
        var outcome: com.clonetheapp.adapters.InstallOutcome? = null
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall) { outcome = it }
        assertEquals(1, delegate.calls)
        assertEquals(com.clonetheapp.adapters.InstallOutcome.Success(), outcome)
    }

    // --- FIX 4: preflight fail-closed ---

    @Test
    fun `null probe fails closed with a typed blocker`() {
        val delegate = RecordingInstall()
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> null }, delegate)
        var outcome: com.clonetheapp.adapters.InstallOutcome? = null
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.Update) { outcome = it }
        assertEquals("an unreadable probe must not pass silently", 0, delegate.calls)
        assertEquals(
            com.clonetheapp.adapters.InstallOutcome.Failed(com.clonetheapp.core.error.ErrorCode.INPUT_UNREADABLE),
            outcome,
        )
    }

    // --- FIX 1: cancel during preflight never creates a session ---

    @Test
    fun `cancel during preflight never creates a session`() {
        val delegate = RecordingInstall()
        lateinit var adapter: PreflightInstallAdapter
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ ->
            adapter.cancelActiveSession() // user cancels while the probe runs
            probe
        }, delegate)
        var delivered = 0
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall) { delivered += 1 }
        assertEquals("the dead episode must not create a session", 0, delegate.calls)
        assertEquals("a canceled episode delivers no outcome", 0, delivered)
    }

    @Test
    fun `install after an idle cancel proceeds normally`() {
        val delegate = RecordingInstall()
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> probe }, delegate)
        adapter.cancelActiveSession() // cancel while nothing is in flight
        var outcome: com.clonetheapp.adapters.InstallOutcome? = null
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall) { outcome = it }
        assertEquals("a fresh episode after an idle cancel must install", 1, delegate.calls)
        assertEquals(com.clonetheapp.adapters.InstallOutcome.Success(), outcome)
    }

    // --- F1 (final low): the caller's episode token is re-checked before the claim ---

    @Test
    fun `a stale episode token never claims a session`() {
        val delegate = RecordingInstall()
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> probe }, delegate)
        var delivered = 0
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall, { false }) { delivered += 1 }
        assertEquals("a stale episode must not create a session", 0, delegate.calls)
        assertEquals("a stale episode delivers no outcome", 0, delivered)
    }

    @Test
    fun `a current episode token claims normally`() {
        val delegate = RecordingInstall()
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> probe }, delegate)
        var outcome: com.clonetheapp.adapters.InstallOutcome? = null
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall, { true }) { outcome = it }
        assertEquals(1, delegate.calls)
        assertEquals(com.clonetheapp.adapters.InstallOutcome.Success(), outcome)
    }

    // --- alpha fix: cancel landing between the pendingCancel read and delegate.install ---

    @Test
    fun `cancel during the policy check never creates a session`() {
        val delegate = RecordingInstall()
        lateinit var adapter: PreflightInstallAdapter
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        // The cancel fires INSIDE check(): after the composite's pendingCancel
        // read, right before the delegate's fresh claim (alpha's window).
        val cancelingPreflight = object : InstallPreflight() {
            override fun check(
                intent: InstallIntent,
                facts: MemberFacts,
                deviceApi: Int,
                requiredBytes: Long,
                freeBytes: Long,
                installedSignerMatches: Boolean?,
                installedVersionCode: Long?,
                newVersionCode: Long?,
                revisions: Pair<Int, Int>?,
            ): List<ErrorCode> {
                adapter.cancelActiveSession()
                return emptyList()
            }
        }
        adapter = PreflightInstallAdapter(cancelingPreflight, { _, _ -> probe }, delegate)
        adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall) { }
        assertEquals("a cancel in the read->install window must not mint a fresh claim", 0, delegate.calls)
    }

    // B2 (bug hunt): the last re-check and the delegate call must be atomic with cancel.
    // A cancel landing after the re-check but before the delegate's fresh episode claim
    // still minted an install session on the old code.

    @Test
    fun `cancel cannot complete between the final re-check and the delegate install`() {
        val delegate = BlockingInstall()
        val probe = PreflightProbe(facts(30), deviceApi = 33, freeBytes = 100,
            installedSignerMatches = null, installedVersionCode = null, newVersionCode = 5, revisions = null)
        val adapter = PreflightInstallAdapter(InstallPreflight(), { _, _ -> probe }, delegate)
        val worker = Thread {
            adapter.install(listOf(File("base.apk")), "com.clone", InstallIntent.FreshInstall) { }
        }
        worker.start()
        assertTrue("the delegate install must be entered", delegate.entered.await(5, TimeUnit.SECONDS))

        val cancelDone = CountDownLatch(1)
        val canceler = Thread {
            adapter.cancelActiveSession()
            cancelDone.countDown()
        }
        canceler.start()
        // The old code let cancel return while the delegate was still claiming the
        // episode, so the claim landed AFTER the cancel: a live session for a dead
        // episode. The monitor must hold cancel until the delegate has been called.
        val returnedWhileInstalling = cancelDone.await(250, TimeUnit.MILLISECONDS)
        delegate.release.countDown()
        canceler.join(5000)
        worker.join(5000)
        assertFalse(
            "cancel must not complete between the last re-check and the delegate's episode claim",
            returnedWhileInstalling,
        )
    }

    private class BlockingInstall : com.clonetheapp.adapters.InstallAdapter {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            onResult: (com.clonetheapp.adapters.InstallOutcome) -> Unit,
        ) {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
    }

    private class RecordingInstall : com.clonetheapp.adapters.InstallAdapter {
        var calls = 0
        override fun install(
            members: List<File>,
            clonePackage: String,
            intent: InstallIntent,
            onResult: (com.clonetheapp.adapters.InstallOutcome) -> Unit,
        ) {
            calls++
            onResult(com.clonetheapp.adapters.InstallOutcome.Success())
        }
    }
}
