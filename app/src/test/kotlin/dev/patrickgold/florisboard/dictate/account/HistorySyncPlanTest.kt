/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.account

import dev.patrickgold.florisboard.dictate.account.HistorySyncPlan.Origin
import dev.patrickgold.florisboard.dictate.account.HistorySyncPlan.Remote
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HistorySyncPlanTest {
    private val t1 = "2026-12-19T10:00:00.000Z"
    private val t2 = "2026-12-19T11:00:00.000Z"
    private val t3 = "2026-12-19T12:00:00.000Z"

    private fun plan(
        local: Map<String, String> = emptyMap(),
        known: Map<String, String> = emptyMap(),
        remote: Map<String, Remote> = emptyMap(),
        deletedHere: Set<String> = emptySet(),
    ) = HistorySyncPlan.plan(local, known, remote, deletedHere)

    @Test
    fun `versions are written like JavaScript's toISOString`() {
        assertEquals("1970-01-01T00:00:00.000Z", HistorySyncPlan.iso(0))
        assertEquals("2026-12-19T01:40:36.120Z", HistorySyncPlan.normIso("2026-12-19T01:40:36.12+00:00"))
        assertEquals("2026-12-19T00:40:36.000Z", HistorySyncPlan.normIso("2026-12-19T01:40:36+01:00"))
        assertNull(HistorySyncPlan.normIso("kaputt"))
        assertEquals(HistorySyncPlan.iso(5), HistorySyncPlan.version(at = 5, editedAt = 0))
        assertEquals(HistorySyncPlan.iso(9), HistorySyncPlan.version(at = 5, editedAt = 9))
    }

    @Test
    fun `new entries travel both ways`() {
        val p = plan(local = mapOf("a" to t1), remote = mapOf("b" to Remote(t2, false)))
        assertEquals(listOf("a"), p.upload)
        assertEquals(listOf("b"), p.applyLocal)
        assertEquals(mapOf("a" to t1, "b" to t2), p.known)
    }

    @Test
    fun `an echo of our own upload changes nothing`() {
        val p = plan(local = mapOf("a" to t1), known = mapOf("a" to t1), remote = mapOf("a" to Remote(t1, false)))
        assertTrue(p.upload.isEmpty() && p.applyLocal.isEmpty() && p.removeLocal.isEmpty())
        assertEquals(mapOf("a" to t1), p.known)
    }

    @Test
    fun `an edit on one side goes to the other`() {
        val here = plan(local = mapOf("a" to t2), known = mapOf("a" to t1))
        assertEquals(listOf("a"), here.upload)
        val there = plan(local = mapOf("a" to t1), known = mapOf("a" to t1), remote = mapOf("a" to Remote(t2, false)))
        assertEquals(listOf("a"), there.applyLocal)
        assertEquals(t2, there.known["a"])
    }

    @Test
    fun `edited on both sides, the newer one wins`() {
        val remoteNewer = plan(local = mapOf("a" to t2), known = mapOf("a" to t1), remote = mapOf("a" to Remote(t3, false)))
        assertEquals(listOf("a"), remoteNewer.applyLocal)
        assertTrue(remoteNewer.upload.isEmpty())
        val localNewer = plan(local = mapOf("a" to t3), known = mapOf("a" to t1), remote = mapOf("a" to Remote(t2, false)))
        assertEquals(listOf("a"), localNewer.upload)
        assertTrue(localNewer.applyLocal.isEmpty())
    }

    @Test
    fun `only what the user deleted is deleted in the account`() {
        val deleted = plan(known = mapOf("a" to t1, "b" to t1), deletedHere = setOf("a"))
        assertEquals(listOf("a"), deleted.uploadDeletes)
        // "b" fell out of the history limits: forgotten, but it stays in the account.
        assertFalse("b" in deleted.uploadDeletes)
        assertTrue(deleted.known.isEmpty())
    }

    @Test
    fun `a deletion in the account removes the entry here`() {
        val p = plan(local = mapOf("a" to t1), known = mapOf("a" to t1), remote = mapOf("a" to Remote(t2, true)))
        assertEquals(listOf("a"), p.removeLocal)
        assertTrue(p.known.isEmpty())
    }

    @Test
    fun `an edit here survives a deletion there, and an edit there survives a deletion here`() {
        val editedHere = plan(local = mapOf("a" to t2), known = mapOf("a" to t1), remote = mapOf("a" to Remote(t3, true)))
        assertEquals(listOf("a"), editedHere.upload)
        assertTrue(editedHere.removeLocal.isEmpty())
        val editedThere = plan(known = mapOf("a" to t1), remote = mapOf("a" to Remote(t2, false)), deletedHere = setOf("a"))
        assertEquals(listOf("a"), editedThere.applyLocal)
        assertTrue(editedThere.uploadDeletes.isEmpty())
    }

    @Test
    fun `a deletion there of something never seen here is ignored`() {
        val p = plan(remote = mapOf("x" to Remote(t1, true)))
        assertTrue(p.applyLocal.isEmpty() && p.removeLocal.isEmpty() && p.known.isEmpty())
    }

    @Test
    fun `a new dictation from here gets Unisono's fields and the device`() {
        val e = HistorySyncPlan.dictationToCloud("d-1", at = 1000, editedAt = 0, text = "Sauber.", raw = "äh sauber", seconds = 4, source = null)
        assertEquals("d-1", e.str("id"))
        assertEquals("diktat", e.str("style"))
        assertEquals("dictation", e.str("kind"))
        assertEquals("android", e.str("device"))
        assertEquals("äh sauber", e.str("raw"))
        assertEquals(1000L, e["at"]!!.jsonPrimitive.long)
        assertFalse("editedAt" in e)
        val plain = HistorySyncPlan.dictationToCloud("d-2", 1000, 0, "Text", "", 1, null)
        assertEquals("raw", plain.str("style"))
        assertEquals("Text", plain.str("raw"))
    }

    @Test
    fun `an edit keeps the fields of the other apps`() {
        val source = obj("""{"id":"w-1","at":1000,"text":"alt","raw":"alt roh","style":"email","styleName":"E-Mail","kind":"dictation","instruction":"","seconds":3,"device":"r1"}""")
        val d = HistorySyncPlan.dictationFromCloud(source)!!
        assertEquals(Origin.R1, d.origin)
        assertEquals("alt roh", d.raw)
        val e = HistorySyncPlan.dictationToCloud(d.id, d.at, editedAt = 2000, text = "neu", raw = d.raw, seconds = d.seconds, source = d.source)
        assertEquals("email", e.str("style"))
        assertEquals("r1", e.str("device"))
        assertEquals("neu", e.str("text"))
        assertEquals(2000L, e["editedAt"]!!.jsonPrimitive.long)
    }

    @Test
    fun `dictations from the account`() {
        assertEquals(Origin.WEB, HistorySyncPlan.dictationFromCloud(obj("""{"id":"a","text":"x","at":1}"""))!!.origin)
        assertEquals("", HistorySyncPlan.dictationFromCloud(obj("""{"id":"a","text":"x","raw":"x"}"""))!!.raw)
        assertNull(HistorySyncPlan.dictationFromCloud(obj("""{"id":"a","text":"  "}""")))
        assertNull(HistorySyncPlan.dictationFromCloud(obj("""{"text":"x"}""")))
        assertNull(HistorySyncPlan.dictationFromCloud(null))
    }

    @Test
    fun `transcripts read as speaker paragraphs`() {
        val row = obj(
            """{"title":"R1 Gespräch","createdAt":"2026-12-19T10:00:00.000Z",
               "segments":[{"speaker":"A","text":"Hallo.","end":2.5},{"speaker":"A","text":"Wie geht's?","end":4},
                           {"speaker":"B","text":"Gut.","end":61.2},{"speaker":"C","text":" ","end":62}],
               "speakers":[{"id":"A","name":"Lukas"},{"id":"B","name":"Bauleiter"}]}""",
        )
        val t = HistorySyncPlan.transcriptFromCloud("t-1", row)!!
        assertEquals("Lukas: Hallo. Wie geht's?\n\nBauleiter: Gut.", t.text)
        assertEquals(62L, t.seconds)
        assertEquals(HistorySyncPlan.millis("2026-12-19T10:00:00.000Z"), t.createdAt)
        assertNull(HistorySyncPlan.transcriptFromCloud("t-2", obj("""{"segments":[]}""")))
        assertEquals("Sprecher X: a", HistorySyncPlan.transcriptText(listOf("X" to "a"), emptyMap()))
        assertEquals("a b", HistorySyncPlan.transcriptText(listOf(null to "a", null to "b"), emptyMap()))
    }

    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
    private fun JsonObject.str(k: String) = this[k]?.jsonPrimitive?.content
}
