package com.clonemyapp.adapters

import android.content.pm.PackageInstaller
import android.content.IntentSender
import com.clonemyapp.core.error.ErrorCode
import com.clonemyapp.core.error.ErrorCode.INSTALL_POLICY_BLOCKED
import com.clonemyapp.core.error.ErrorCode.INSTALL_SESSION_FAILED
import com.clonemyapp.core.error.ErrorCode.INSUFFICIENT_STORAGE
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * PackageInstaller session protocol against fakes (plan Task 12 Step 2 RED):
 * openWrite -> complete streaming -> fsync -> close -> single commit; unique
 * member names; cancel mid-stream abandons; failure abandons; PendingUserAction
 * preserves; restart reconciliation; policy status -> INSTALL_POLICY_BLOCKED
 * (this code's pinned throw site).
 */
class InstallProtocolTest {

    @get:Rule val tmp = TemporaryFolder()

    private lateinit var provider: FakeSessions
    private lateinit var journal: SessionJournal
    private lateinit var coordinator: InstallSessionCoordinator
    private val outcomes = mutableListOf<InstallOutcome>()

    private fun newCoordinator() {
        provider = FakeSessions()
        journal = SessionJournal(File(tmp.root, "install-sessions.json"))
        coordinator = InstallSessionCoordinator(provider, journal)
    }

    private var memberCounter = 0

    private fun member(name: String, vararg bytes: Byte): File {
        // Unique parent per member: two members may share a basename (the dedupe case).
        val dir = File(tmp.root, "m${memberCounter++}")
        dir.mkdirs()
        return File(dir, name).apply { writeBytes(bytes) }
    }

    private fun start(vararg members: File) {
        newCoordinator()
        coordinator.start(members.toList(), "com.clone") { outcomes += it }
    }

    private fun journalEntries() = journal.read()

    // --- pinned write protocol ---

    @Test
    fun `protocol order unique names single commit`() {
        val a = member("base.apk", 1, 2)
        val b = member("base.apk", 3) // duplicate basename -> must be renamed
        val c = member("split_x.apk", 4, 5, 6)
        start(a, b, c)
        val session = provider.sessions.getValue(1)
        assertEquals(
            listOf(
                "openWrite:base.apk", "write:base.apk", "fsync:base.apk", "close:base.apk",
                "openWrite:base-1.apk", "write:base-1.apk", "fsync:base-1.apk", "close:base-1.apk",
                "openWrite:split_x.apk", "write:split_x.apk", "fsync:split_x.apk", "close:split_x.apk",
                "commit", "closeSession",
            ),
            session.ops,
        )
        assertEquals("exactly one commit per install", 1, session.ops.count { it == "commit" })
        assertArrayEquals("streamed bytes are the original bytes", a.readBytes(), session.written.getValue("base.apk"))
        assertArrayEquals(c.readBytes(), session.written.getValue("split_x.apk"))
    }

    @Test
    fun `pending user action preserves the session and journal`() {
        start(member("base.apk", 1))
        coordinator.onStatus(PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirmSender = null)
        assertEquals(InstallOutcome.PendingUserAction(null), outcomes.single())
        assertEquals("awaiting user action keeps the session alive", emptyList<Int>(), provider.abandoned)
        assertEquals(1, journalEntries().single().sessionId)
        coordinator.onStatus(PackageInstaller.STATUS_PENDING_USER_ACTION, null, confirmSender = null)
        assertEquals("user action status is delivered once per session", 1, outcomes.size)
    }

    @Test
    fun `success completes and clears the journal`() {
        start(member("base.apk", 1))
        coordinator.onStatus(PackageInstaller.STATUS_SUCCESS, null, confirmSender = null)
        assertEquals(InstallOutcome.Success, outcomes.single())
        assertEquals(emptyList<Int>(), provider.abandoned)
        assertEquals(emptyList<SessionJournal.Entry>(), journalEntries())
    }

    @Test
    fun `policy rejection status maps to INSTALL_POLICY_BLOCKED`() {
        start(member("base.apk", 1))
        coordinator.onStatus(PackageInstaller.STATUS_FAILURE_BLOCKED, "INSTALL_FAILED_POLICY_BLOCKED_BY_ADMIN", null)
        assertEquals(InstallOutcome.Failed(INSTALL_POLICY_BLOCKED), outcomes.single())
        assertEquals(listOf(1), provider.abandoned)
        assertEquals(emptyList<SessionJournal.Entry>(), journalEntries())
    }

    @Test
    fun `policy rejection message on generic failure maps to INSTALL_POLICY_BLOCKED`() {
        start(member("base.apk", 1))
        coordinator.onStatus(PackageInstaller.STATUS_FAILURE, "INSTALL_FAILED_POLICY_DISALLOWED_INSTALL", null)
        assertEquals(InstallOutcome.Failed(INSTALL_POLICY_BLOCKED), outcomes.single())
    }

    @Test
    fun `aborted status maps to INSTALL_SESSION_FAILED`() {
        start(member("base.apk", 1))
        coordinator.onStatus(PackageInstaller.STATUS_FAILURE_ABORTED, "User cancelled", null)
        assertEquals(InstallOutcome.Failed(INSTALL_SESSION_FAILED), outcomes.single())
        assertEquals(listOf(1), provider.abandoned)
    }

    @Test
    fun `storage status maps to INSUFFICIENT_STORAGE`() {
        start(member("base.apk", 1))
        coordinator.onStatus(PackageInstaller.STATUS_FAILURE_STORAGE, null, null)
        assertEquals(InstallOutcome.Failed(INSUFFICIENT_STORAGE), outcomes.single())
    }

    @Test
    fun `failure codes are typed without android construction`() {
        assertEquals(INSTALL_POLICY_BLOCKED, installFailureCode(PackageInstaller.STATUS_FAILURE_BLOCKED, null))
        assertEquals(INSTALL_POLICY_BLOCKED, installFailureCode(PackageInstaller.STATUS_FAILURE, "x INSTALL_FAILED_POLICY_y"))
        assertEquals(INSUFFICIENT_STORAGE, installFailureCode(PackageInstaller.STATUS_FAILURE_STORAGE, null))
        assertEquals(INSTALL_SESSION_FAILED, installFailureCode(PackageInstaller.STATUS_FAILURE_ABORTED, null))
        assertEquals(INSTALL_SESSION_FAILED, installFailureCode(PackageInstaller.STATUS_FAILURE_INCOMPATIBLE, null))
    }

    // --- cancel mid-stream ---

    @Test
    fun `cancel mid stream abandons the session and never commits`() {
        newCoordinator()
        val a = member("base.apk", 1)
        val b = member("split_x.apk", 2)
        var opsAtCancel: List<String> = emptyList()
        provider.cancelOnOpenWrite = "split_x.apk"
        provider.cancelHook = {
            opsAtCancel = (provider.sessions[1] as? FakeSession)?.ops?.toList() ?: opsAtCancel
            coordinator.cancelActive()
        }
        coordinator.start(listOf(a, b), "com.clone") { outcomes += it }
        assertEquals(listOf(1), provider.abandoned)
        assertTrue("cancel commits nothing", "commit" !in opsAtCancel)
        assertEquals("cancel delivers no terminal outcome", emptyList<InstallOutcome>(), outcomes)
        assertEquals(emptyList<SessionJournal.Entry>(), journalEntries())
    }

    // --- stream failure ---

    @Test
    fun `write failure abandons and reports session failed`() {
        newCoordinator()
        val a = member("base.apk", 1)
        val b = member("split_x.apk", 2)
        provider.failWriteOn = "split_x.apk"
        coordinator.start(listOf(a, b), "com.clone") { outcomes += it }
        assertEquals(InstallOutcome.Failed(INSTALL_SESSION_FAILED), outcomes.single())
        assertEquals(listOf(1), provider.abandoned)
        assertEquals(emptyList<SessionJournal.Entry>(), journalEntries())
    }

    // --- restart reconciliation ---

    @Test
    fun `reconciliation keeps pending abandons stale and failed`() {
        newCoordinator()
        val now = 42L
        journal.upsert(SessionJournal.Entry(5, "com.pending", SessionJournal.State.ACTIVE, now))
        journal.upsert(SessionJournal.Entry(7, "com.stale", SessionJournal.State.ACTIVE, now))
        journal.upsert(SessionJournal.Entry(9, "com.failed", SessionJournal.State.FAILED, now))
        provider.sessions[5] = FakeSession(5) // still alive on the installer
        provider.sessions[9] = FakeSession(9) // failed leftover still alive
        coordinator.reconcile()
        assertEquals("session awaiting user action is PRESERVED", listOf(5), journalEntries().map { it.sessionId })
        assertEquals("failed leftover is abandoned", listOf(9), provider.abandoned)
    }

    @Test
    fun `reconciliation drops stale sessions the installer no longer lists`() {
        newCoordinator()
        journal.upsert(SessionJournal.Entry(7, "com.gone", SessionJournal.State.ACTIVE, 1L))
        coordinator.reconcile()
        assertEquals(emptyList<SessionJournal.Entry>(), journalEntries())
        assertEquals("a gone session needs no abandon call", emptyList<Int>(), provider.abandoned)
    }

    // --- journal round trip ---

    @Test
    fun `journal survives a reload`() {
        val file = File(tmp.root, "install-sessions.json")
        val write = SessionJournal(file)
        write.upsert(SessionJournal.Entry(3, "com.a", SessionJournal.State.ACTIVE, 7L))
        assertEquals(listOf(SessionJournal.Entry(3, "com.a", SessionJournal.State.ACTIVE, 7L)), SessionJournal(file).read())
    }
}

/** Fake session sink recording the pinned operation order and written bytes. */
class FakeSession(val id: Int) : InstallSessionHandle {
    val ops = mutableListOf<String>()
    val written = mutableMapOf<String, ByteArray>()
    var commitSender: IntentSender? = null
    var failWriteOn: String? = null
    var cancelOn: String? = null
    var onCancel: (() -> Unit)? = null
    private var lastName: String? = null

    override fun openWrite(name: String, lengthBytes: Long): OutputStream {
        ops += "openWrite:$name"
        lastName = name
        if (name == failWriteOn) throw IOException("disk full")
        if (name == cancelOn) onCancel?.invoke()
        return object : OutputStream() {
            val buffer = ByteArrayOutputStream()
            override fun write(b: Int) = buffer.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) { buffer.write(b, off, len); ops += "write:$name" }
            override fun close() { ops += "close:$name"; written[name] = buffer.toByteArray() }
        }
    }

    override fun fsync(stream: OutputStream) {
        ops += "fsync:$lastName"
    }

    override fun commit(intentSender: IntentSender?) {
        ops += "commit"
        commitSender = intentSender
    }

    override fun close() { ops += "closeSession" }
}

/** Fake PackageInstaller surface: create/open/abandon/active-set/status receivers. */
class FakeSessions : InstallSessionProvider {
    val sessions = LinkedHashMap<Int, FakeSession>()
    val abandoned = mutableListOf<Int>()
    var cancelOnOpenWrite: String? = null
    var failWriteOn: String? = null
    var cancelHook: (() -> Unit)? = null
    private var nextId = 1

    override fun create(): Int {
        val id = nextId++
        val session = FakeSession(id)
        session.failWriteOn = failWriteOn
        session.cancelOn = cancelOnOpenWrite
        session.onCancel = cancelHook
        sessions[id] = session
        return id
    }

    override fun open(id: Int): InstallSessionHandle = sessions.getValue(id)

    override fun abandon(id: Int) {
        abandoned += id
        sessions.remove(id)
    }

    override fun activeSessionIds(): Set<Int> = sessions.keys

    override fun statusReceiverFor(sessionId: Int): IntentSender? = null
}
