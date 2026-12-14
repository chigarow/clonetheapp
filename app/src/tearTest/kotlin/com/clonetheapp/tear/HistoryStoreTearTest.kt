package com.clonetheapp.tear

import dev.tear.host.json.JsonArray
import dev.tear.host.json.JsonBool
import dev.tear.host.json.JsonLong
import dev.tear.host.json.JsonObject
import dev.tear.host.json.JsonParser
import dev.tear.host.json.JsonString
import dev.tear.host.json.JsonValue
import dev.tear.host.json.JsonWriter
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonBool
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.serveTestsOn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.ArrayDeque

/**
 * JUnit 4 driver inside the existing test task: scripted frames through serveTestsOn
 * (InstallEpisodeTearTest pattern), no tear binary and no second runner in :app.
 */
class HistoryStoreTearTest {

    @Test
    fun `describe lists the history store model`() {
        val frames = Frames()
        val describe = frames.describe()
        val replies = serve(frames)
        val info = ((replies.getValue(describe)["result"] as JsonObject)
            .entries["tests"] as JsonArray).items.first() as JsonObject
        assertEquals("history-store", (info.entries["id"] as JsonString).value)
        assertEquals(12L, ((info.entries["maxSteps"] as? JsonLong)?.value))
        assertEquals(2L, ((info.entries["concurrency"] as? JsonLong)?.value))
    }

    @Test
    fun `baseline history lifecycle passes every reply and check`() {
        val frames = Frames()
        frames.open()
        val boot = frames.check()
        step(frames, op("upsertA"))
        step(frames, op("upsertB"))
        // Pending survives the next upsert; created is preserved for the same original.
        val markPending = step(frames, op("markApending"))
        step(frames, op("upsertA"))
        // A stale terminal outcome resets to the incoming value on upsert.
        step(frames, op("markAinstalled"))
        val staleReset = step(frames, op("upsertA"))
        // Missing-key markInstall is a no-op.
        step(frames, op("markMissing"))
        // Entries survive a fresh instance over the same file.
        step(frames, op("restart"))
        // One malformed record is skipped; valid records survive.
        step(frames, op("corruptMalformed"))
        val afterMalformed = frames.check()
        // First write of a fresh instance sweeps stale temps only.
        step(frames, op("sweepTemps"))
        // A failed write deletes its temp file.
        step(frames, op("failWrite"))
        val afterFailWrite = frames.check()
        // An unterminated string voids the whole file.
        step(frames, op("corruptUnterminated"))
        val voided = frames.check()
        // Remove and clear empty the store.
        step(frames, op("upsertB"))
        step(frames, op("removeB"))
        step(frames, op("removeMissing"))
        step(frames, op("upsertA"))
        step(frames, op("clear"))
        val done = frames.check()
        frames.close()
        val replies = serve(frames)
        assertTrue("boot check: ${replies[boot]}", replies.getValue(boot).ok())
        assertTrue("afterMalformed check: ${replies[afterMalformed]}", replies.getValue(afterMalformed).ok())
        assertTrue("afterFailWrite check: ${replies[afterFailWrite]}", replies.getValue(afterFailWrite).ok())
        assertTrue("voided check: ${replies[voided]}", replies.getValue(voided).ok())
        assertTrue("done check: ${replies[done]}", replies.getValue(done).ok())
        assertTrue(
            "every frame reply ok: ${replies.values.filter { !it.ok() }}",
            replies.values.all { it.ok() },
        )
        // Direct snapshot pins: markInstall really landed, and the stale reset took effect.
        val markResult = resultOf(replies.getValue(markPending))
        assertEquals("pending", lastInstallOf(markResult, "a"))
        val resetResult = resultOf(replies.getValue(staleReset))
        assertEquals("none", lastInstallOf(resetResult, "a"))
    }

    @Test
    fun `invalid action is a defect`() {
        val frames = Frames()
        frames.open()
        val bad = frames.act(jsonObj("op" to jsonStr("bogus")))
        val replies = serve(frames)
        val reply = replies.getValue(bad)
        assertFalse(reply.ok())
        val error = reply.entries["error"] as JsonObject
        assertEquals("defect", (error.entries["kind"] as JsonString).value)
        assertEquals("invalid action", (error.entries["message"] as JsonString).value)
    }

    private fun resultOf(reply: JsonObject): JsonObject =
        (reply.entries["result"] as? JsonObject) ?: reply

    private fun lastInstallOf(result: JsonObject, key: String): String? {
        val keys = (result.entries["keys"] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value }
            ?: return null
        val installs = (result.entries["lastInstalls"] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value }
            ?: return null
        val idx = keys.indexOf(key)
        return if (idx >= 0) installs.getOrElse(idx) { "" } else null
    }

    private fun op(name: String): JsonObject = jsonObj("op" to jsonStr(name))

    private fun step(frames: Frames, action: JsonObject): Long {
        val actId = frames.act(action)
        frames.reply()
        return actId
    }

    private fun serve(frames: Frames): Map<Long, JsonObject> {
        val queue = ArrayDeque(frames.lines)
        val written = ArrayList<String>()
        serveTestsOn(HistoryStoreModel(), { queue.pollFirst() }, { line -> written.add(line) })
        return written.associate { line ->
            val reply = JsonParser.parse(line) as JsonObject
            (reply.entries["id"] as JsonLong).value to reply
        }
    }

    private fun JsonObject.ok(): Boolean = (entries["ok"] as? JsonBool)?.value == true

    private class Frames {
        private var nextId = 1L
        val lines = ArrayList<String>()

        fun describe(): Long = add("describe")

        fun open(): Long = add(
            "open",
            mapOf(
                "test" to jsonStr("history-store"),
                "seed" to jsonStr("7"),
                "nowNs" to jsonStr("1"),
                "nodes" to jsonArr(jsonStr("app")),
                "urls" to JsonObject.EMPTY,
                "dataDir" to jsonStr(""),
                "bug" to dev.tear.host.json.JsonNull,
                "restart" to jsonBool(false),
            ),
        )

        fun act(action: JsonValue): Long = add(
            "act",
            mapOf(
                "node" to jsonStr("app"),
                "nowNs" to jsonStr("1"),
                "action" to action,
                "schedules" to JsonObject.EMPTY,
            ),
        )

        fun reply(): Long = add(
            "reply",
            mapOf("node" to jsonStr("app"), "nowNs" to jsonStr("1"), "calls" to JsonArray.EMPTY),
        )

        fun check(): Long = add("check", mapOf("nowNs" to jsonStr("1"), "calls" to JsonArray.EMPTY))

        fun close(): Long = add("close")

        private fun add(opName: String, fields: Map<String, JsonValue> = emptyMap()): Long {
            val id = nextId++
            val entries = LinkedHashMap<String, JsonValue>()
            entries["v"] = dev.tear.host.json.jsonInt(4)
            entries["id"] = jsonLong(id)
            entries["op"] = jsonStr(opName)
            entries.putAll(fields)
            lines.add(JsonWriter.write(JsonObject(entries)))
            return id
        }
    }
}
