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
 * (HistoryStoreTearTest pattern), no tear binary and no second runner in :app.
 */
class CloneViewModelTearTest {

    @Test
    fun `describe lists the vm single flight model`() {
        val frames = Frames()
        val describe = frames.describe()
        val replies = serve(frames)
        val info = ((replies.getValue(describe)["result"] as JsonObject)
            .entries["tests"] as JsonArray).items.first() as JsonObject
        assertEquals("vm-single-flight", (info.entries["id"] as JsonString).value)
        assertEquals(12L, ((info.entries["maxSteps"] as? JsonLong)?.value))
    }

    @Test
    fun `baseline single flight lifecycle passes every reply and check`() {
        val frames = Frames()
        frames.open()
        val boot = frames.check()
        // Export is single-flight until its held callback clears it.
        val export1 = step(frames, op("export"))
        val export2 = step(frames, op("export"))
        val exportDone = step(frames, op("export-done"))
        val staleExportDone = step(frames, op("export-done"))
        // Key-backup export: busy survives a rebind, then done clears it.
        step(frames, op("key-backup-export"))
        val rebindBusy = step(frames, op("rebind"))
        step(frames, op("key-backup-done"))
        // Key-backup import: busy and pending survive a rebind; the picked uri
        // lands through the rebound manager; fail clears busy.
        step(frames, op("key-backup-import"))
        step(frames, op("rebind"))
        step(frames, op("key-backup-picked"))
        val importFail = step(frames, op("key-backup-fail"))
        // A canceled pick re-enables the controls.
        step(frames, op("key-backup-import"))
        val cancelPick = step(frames, op("cancel-pick"))
        val afterCancel = frames.check()
        // A stale picked uri after the cancel is ignored.
        val stalePicked = step(frames, op("key-backup-picked"))
        // Export is single-flight again from the cleared state.
        step(frames, op("export"))
        step(frames, op("export-done"))
        val done = frames.check()
        frames.close()
        val replies = serve(frames)
        assertTrue("boot check: ${replies[boot]}", replies.getValue(boot).ok())
        assertTrue("afterCancel check: ${replies[afterCancel]}", replies.getValue(afterCancel).ok())
        assertTrue("done check: ${replies[done]}", replies.getValue(done).ok())
        assertTrue(
            "every frame reply ok: ${replies.values.filter { !it.ok() }}",
            replies.values.all { it.ok() },
        )
        // Direct snapshot pins.
        assertTrue(boolOf(resultOf(replies.getValue(export1)), "exportInFlight"))
        assertEquals(1L, longOf(resultOf(replies.getValue(export1)), "exportCalls"))
        assertEquals(1L, longOf(resultOf(replies.getValue(export2)), "exportCalls"))
        assertFalse(boolOf(resultOf(replies.getValue(exportDone)), "exportInFlight"))
        assertFalse(boolOf(resultOf(replies.getValue(staleExportDone)), "exportInFlight"))
        assertEquals(1L, longOf(resultOf(replies.getValue(staleExportDone)), "exportCalls"))
        assertTrue(boolOf(resultOf(replies.getValue(rebindBusy)), "keyBackupBusy"))
        val failResult = resultOf(replies.getValue(importFail))
        assertFalse(boolOf(failResult, "keyBackupBusy"))
        assertEquals(listOf("failure:boom"), stringsOf(failResult, "results").takeLast(1))
        val cancelResult = resultOf(replies.getValue(cancelPick))
        assertFalse(boolOf(cancelResult, "keyBackupBusy"))
        assertTrue(boolOf(cancelResult, "controlsExport") && boolOf(cancelResult, "controlsImport"))
        val staleResult = resultOf(replies.getValue(stalePicked))
        assertEquals(
            stringsOf(cancelResult, "importUris"),
            stringsOf(staleResult, "importUris"),
        )
        assertEquals(stringsOf(cancelResult, "results"), stringsOf(staleResult, "results"))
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

    private fun boolOf(result: JsonObject, key: String): Boolean =
        (result.entries[key] as? JsonBool)?.value == true

    private fun longOf(result: JsonObject, key: String): Long =
        (result.entries[key] as? JsonLong)?.value ?: -1L

    private fun stringsOf(result: JsonObject, key: String): List<String> =
        (result.entries[key] as? JsonArray)?.items?.mapNotNull { (it as? JsonString)?.value } ?: emptyList()

    private fun op(name: String): JsonObject = jsonObj("op" to jsonStr(name))

    private fun step(frames: Frames, action: JsonObject): Long {
        val actId = frames.act(action)
        frames.reply()
        return actId
    }

    private fun serve(frames: Frames): Map<Long, JsonObject> {
        val queue = ArrayDeque(frames.lines)
        val written = ArrayList<String>()
        serveTestsOn(CloneViewModelModel(), { queue.pollFirst() }, { line -> written.add(line) })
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
                "test" to jsonStr("vm-single-flight"),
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
