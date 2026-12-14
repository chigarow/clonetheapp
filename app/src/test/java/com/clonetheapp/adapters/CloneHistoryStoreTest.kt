package com.clonetheapp.adapters

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

/**
 * Task 2 contract: file-backed clone history, shared monitor across instances,
 * unique temp + atomic rename, corrupt read = empty, quote-aware JSON.
 */
class CloneHistoryStoreTest {
    private lateinit var dir: File
    private lateinit var file: File

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("clone-history").toFile()
        file = CloneHistoryStore.fileFor(dir)
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun entry(
        clone: String,
        updated: Long = 1,
        created: Long = updated,
        original: String = "com.original",
        label: String? = "Original",
        lastInstall: String = "none",
        versionCode: Long? = 7L,
    ) = HistoryEntry(
        clonePackage = clone,
        originalPackage = original,
        originalLabel = "Original",
        labelLiteral = label,
        keepOriginalLabel = false,
        sourceKind = "installed",
        sourceVersionCode = versionCode,
        createdAtMs = created,
        updatedAtMs = updated,
        lastInstall = lastInstall,
    )

    @Test
    fun `fileFor puts clone-history json under files dir`() {
        assertEquals("clone-history.json", file.name)
        assertEquals(dir, file.parentFile)
    }

    @Test
    fun `list is newest first with verbatim timestamps and insertion-order ties`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", updated = 100, created = 10))
        store.upsert(entry("b", updated = 300, created = 30))
        store.upsert(entry("c", updated = 200, created = 20))
        store.upsert(entry("d", updated = 300, created = 40))

        val listed = CloneHistoryStore(file).list()
        assertEquals(listOf("b", "d", "c", "a"), listed.map { it.clonePackage })
        assertEquals(listOf(30L, 40L, 20L, 10L), listed.map { it.createdAtMs })
        assertEquals(listOf(300L, 300L, 200L, 100L), listed.map { it.updatedAtMs })
    }

    @Test
    fun `re-upsert updates in place and preserves createdAt`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", updated = 10, created = 10, label = "One"))
        store.upsert(entry("a", updated = 20, created = 999, label = "Two"))

        val only = store.list().single()
        assertEquals(10L, only.createdAtMs)
        assertEquals(20L, only.updatedAtMs)
        assertEquals("Two", only.labelLiteral)
    }

    @Test
    fun `createdAt resets when originalPackage changes`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", created = 10, original = "com.a"))
        store.upsert(entry("a", created = 50, original = "com.b"))

        val only = store.list().single()
        assertEquals("com.b", only.originalPackage)
        assertEquals(50L, only.createdAtMs)
    }

    @Test
    fun `new key takes incoming lastInstall`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", lastInstall = "pending"))
        assertEquals("pending", store.list().single().lastInstall)
    }

    @Test
    fun `existing key keeps pending but resets installed to the incoming value`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("pending", lastInstall = "pending"))
        store.upsert(entry("installed", lastInstall = "installed"))

        store.upsert(entry("pending", updated = 2, lastInstall = "none"))
        store.upsert(entry("installed", updated = 3, lastInstall = "none"))

        val byKey = store.list().associateBy { it.clonePackage }
        assertEquals("an in-flight episode survives", "pending", byKey.getValue("pending").lastInstall)
        assertEquals("a stale terminal outcome resets", "none", byKey.getValue("installed").lastInstall)
    }

    @Test
    fun `existing key resets stale failed to none`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", lastInstall = "failed"))
        store.upsert(entry("a", updated = 2, lastInstall = "none"))
        assertEquals("none", store.list().single().lastInstall)
    }

    @Test
    fun `markInstall updates only lastInstall`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", updated = 10, created = 5, label = "Keep Me"))
        store.markInstall("a", "installed")

        val only = CloneHistoryStore(file).list().single()
        assertEquals("installed", only.lastInstall)
        assertEquals(10L, only.updatedAtMs)
        assertEquals(5L, only.createdAtMs)
        assertEquals("Keep Me", only.labelLiteral)
    }

    @Test
    fun `markInstall on a missing key is a no-op`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a"))
        val before = file.readText()

        store.markInstall("missing", "failed")

        assertEquals(before, file.readText())
        assertEquals(listOf("a"), store.list().map { it.clonePackage })
    }

    @Test
    fun `remove drops one key and is a no-op when missing`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a"))
        store.upsert(entry("b"))
        store.remove("a")
        store.remove("missing")

        assertEquals(listOf("b"), CloneHistoryStore(file).list().map { it.clonePackage })
    }

    @Test
    fun `clear empties the store durably`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a"))
        store.clear()

        assertTrue(CloneHistoryStore(file).list().isEmpty())
    }

    @Test
    fun `corrupt file reads empty and the next upsert replaces it`() {
        file.writeText("[{\"clonePackage\":\"a\",\"originalPac")
        val store = CloneHistoryStore(file)

        assertTrue("partial JSON reads as empty", store.list().isEmpty())

        store.upsert(entry("fresh"))
        assertEquals(listOf("fresh"), CloneHistoryStore(file).list().map { it.clonePackage })
    }

    @Test
    fun `hostile label round-trips quoted commas braces and newlines`() {
        val hostile = "a,\"b\\c\nd},{e\r\tf"
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", label = hostile))

        val only = CloneHistoryStore(file).list().single()
        assertEquals(hostile, only.labelLiteral)
        assertEquals(only, store.list().single())
    }

    @Test
    fun `null labelLiteral and null sourceVersionCode round-trip`() {
        val store = CloneHistoryStore(file)
        store.upsert(
            entry("a", label = null, versionCode = null).copy(
                keepOriginalLabel = true,
                sourceKind = "file",
            ),
        )

        val only = CloneHistoryStore(file).list().single()
        assertNull(only.labelLiteral)
        assertNull(only.sourceVersionCode)
        assertTrue(only.keepOriginalLabel)
        assertEquals("file", only.sourceKind)
    }

    @Test
    fun `separate instances over one file see each other's writes`() {
        val first = CloneHistoryStore(file)
        val second = CloneHistoryStore(file)

        first.upsert(entry("a"))
        assertEquals(listOf("a"), second.list().map { it.clonePackage })

        second.upsert(entry("b", updated = 2))
        assertEquals(listOf("b", "a"), first.list().map { it.clonePackage })
    }

    @Test
    fun `concurrent writers through separate instances lose no entries`() {
        val stores = List(4) { CloneHistoryStore(file) }
        val failure = AtomicReference<Throwable?>(null)
        val threads = (0 until 8).map { t ->
            Thread {
                runCatching {
                    repeat(10) { i -> stores[t % stores.size].upsert(entry("pkg.$t.$i", updated = i.toLong())) }
                }.onFailure { failure.set(it) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        failure.get()?.let { throw AssertionError("writer failed", it) }
        assertEquals(80, CloneHistoryStore(file).list().size)
    }

    @Test
    fun `first write sweeps stale clone-history temp files`() {
        dir.mkdirs()
        val old = System.currentTimeMillis() - 11 * 60_000
        val staleA = File(dir, "clone-history-111.tmp").apply { writeText("x"); setLastModified(old) }
        val staleB = File(dir, "clone-history-222.tmp").apply { writeText("x"); setLastModified(old) }
        val unrelated = File(dir, "keep.tmp").apply { writeText("x"); setLastModified(old) }

        CloneHistoryStore(file).upsert(entry("a"))

        assertFalse(staleA.exists())
        assertFalse(staleB.exists())
        assertTrue(unrelated.exists())
        assertTrue(
            "no temp files survive a completed write",
            dir.listFiles().orEmpty().none { it.name.startsWith("clone-history-") && it.name.endsWith(".tmp") },
        )
    }

    @Test
    fun `first write keeps a fresh in-flight temp`() {
        dir.mkdirs()
        val fresh = File(dir, "clone-history-fresh.tmp").apply { writeText("x") }
        val stale = File(dir, "clone-history-old.tmp").apply {
            writeText("x")
            setLastModified(System.currentTimeMillis() - 11 * 60_000)
        }

        CloneHistoryStore(file).upsert(entry("a"))

        assertTrue("a fresh temp may belong to another instance's in-flight write", fresh.exists())
        assertFalse(stale.exists())
    }

    @Test
    fun `a malformed record is skipped and the valid records survive`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", label = "Keep"))
        val valid = file.readText()
        file.writeText(valid.dropLast(1) + """,{"clonePackage":null}]""")

        assertEquals(listOf("a"), store.list().map { it.clonePackage })
        store.upsert(entry("b", updated = 2))
        assertEquals(listOf("b", "a"), CloneHistoryStore(file).list().map { it.clonePackage })
    }

    @Test
    fun `a truncated string in a middle record voids the whole file`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", label = "First"))
        store.upsert(entry("b", updated = 2, label = "Second"))
        val text = file.readText()
        file.writeText(text.replace("\"labelLiteral\":\"Second\"", "\"labelLiteral\":\"Second"))

        assertTrue("a structurally broken record empties the whole store", store.list().isEmpty())

        store.upsert(entry("fresh"))
        assertEquals(listOf("fresh"), CloneHistoryStore(file).list().map { it.clonePackage })
    }

    @Test
    fun `an unsweepable stale temp does not fail the write`() {
        dir.mkdirs()
        val blocker = File(dir, "clone-history-blocked.tmp").apply {
            mkdirs()
            File(this, "keep").writeText("x")
            setLastModified(System.currentTimeMillis() - 11 * 60_000)
        }

        CloneHistoryStore(file).upsert(entry("a"))

        assertTrue("the sweep failure is ignored", blocker.exists())
        assertEquals(listOf("a"), CloneHistoryStore(file).list().map { it.clonePackage })
    }

    @Test
    fun `duplicate clonePackage keys resolve last-wins`() {
        val store = CloneHistoryStore(file)
        store.upsert(entry("a", label = "First"))
        store.upsert(entry("b", label = "Second"))
        file.writeText(file.readText().replace("\"clonePackage\":\"b\"", "\"clonePackage\":\"a\""))

        val only = store.list().single()
        assertEquals("a", only.clonePackage)
        assertEquals("the last record wins", "Second", only.labelLiteral)
    }

    @Test
    fun `raw control characters make only that record malformed`() {
        for (control in listOf('\n', '\u0000')) {
            file.delete()
            val store = CloneHistoryStore(file)
            store.upsert(entry("a"))
            val good = file.readText().removeSurrounding("[", "]")
            val bad = good.replace("\"clonePackage\":\"a\"", "\"clonePackage\":\"b\"")
                .replace("\"Original\"", "\"Ori${control}ginal\"")
            file.writeText("[$good,$bad]")

            assertEquals("control $control", listOf("a"), store.list().map { it.clonePackage })
        }
    }

    @Test
    fun `legacy json without artifactFile decodes with null artifactFile`() {
        file.writeText(
            """[{"clonePackage":"a","originalPackage":"com.original","originalLabel":"Original","labelLiteral":"Original","keepOriginalLabel":false,"sourceKind":"installed","sourceVersionCode":7,"createdAtMs":1,"updatedAtMs":1,"lastInstall":"none"}]""",
        )
        val only = CloneHistoryStore(file).list().single()
        assertNull(only.artifactFile)
    }

    @Test
    fun `artifactFile round-trips through save and list`() {
        CloneHistoryStore(file).upsert(entry("a").copy(artifactFile = "Nuvio RS 2.apks"))
        val only = CloneHistoryStore(file).list().single()
        assertEquals("Nuvio RS 2.apks", only.artifactFile)
    }
}
