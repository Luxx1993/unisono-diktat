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

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * The dictation history in the Unisono account (table `dictations`), free of Android and network so it can be
 * tested directly: how one comparison of the history here with the account turns out, and how an entry looks
 * on both sides. Same rules as Unisono Web (`planRecords` in `js/sync-core.js` of unisono-desktop):
 *
 *   - an entry changed on one side since the last comparison travels to the other;
 *   - changed on both sides, the newer version wins;
 *   - deleted on one side, it is deleted on the other, unless the other side changed it since.
 *
 * One difference: diktat drops old entries on its own (history limits). An entry that is gone here only
 * because of that is not deleted in the account, it is just no longer followed. Only what the user deleted
 * ([plan]'s `deletedHere`) is deleted there too.
 *
 * An entry's version is the time of its last change: the time it was made, or of its last edit (`editedAt`).
 */
object HistorySyncPlan {
    data class Remote(val version: String, val deleted: Boolean)

    data class Plan(
        /** Ids to upload (local entry → account). */
        val upload: List<String>,
        /** Ids the user deleted here, to delete in the account. */
        val uploadDeletes: List<String>,
        /** Ids to take over from the account (new or changed there). */
        val applyLocal: List<String>,
        /** Ids deleted in the account, to delete here. */
        val removeLocal: List<String>,
        /** Id → version in step after this comparison, if every upload succeeds. */
        val known: Map<String, String>,
    )

    /**
     * @param local      id → version of every entry here that belongs in the account
     * @param known      id → version in step after the last comparison
     * @param remote     what the account changed since the last comparison
     * @param deletedHere ids the user deleted here since the last comparison
     */
    fun plan(
        local: Map<String, String>,
        known: Map<String, String>,
        remote: Map<String, Remote>,
        deletedHere: Set<String>,
    ): Plan {
        val upload = ArrayList<String>()
        val uploadDeletes = ArrayList<String>()
        val applyLocal = ArrayList<String>()
        val removeLocal = ArrayList<String>()
        val next = known.toMutableMap()
        for (id in (local.keys + known.keys + remote.keys)) {
            val l = local[id]
            val k = known[id]
            val r = remote[id]
            val localChanged = if (l != null) l != k else k != null
            // An echo of our own upload is no change on the other side.
            val remoteChanged = r != null && (if (r.deleted) k != null || l != null else r.version != k)

            if (!remoteChanged) {
                if (!localChanged) continue
                if (l != null) {
                    upload += id; next[id] = l
                } else {
                    // Gone here: deleted by the user, or dropped by the history limits (then only forgotten).
                    if (id in deletedHere) uploadDeletes += id
                    next.remove(id)
                }
                continue
            }
            r!!
            if (r.deleted) {
                if (l != null && (k == null || localChanged)) {
                    // Edited here after it was deleted there, or never in step: this copy stays and goes up.
                    upload += id; next[id] = l
                } else {
                    if (l != null) removeLocal += id
                    next.remove(id)
                }
                continue
            }
            when {
                !localChanged || l == null -> {
                    // Changed there (a deletion here loses against an edit there: the entry comes back).
                    applyLocal += id; next[id] = r.version
                }
                l == r.version -> next[id] = l
                time(r.version) > time(l) -> { applyLocal += id; next[id] = r.version }
                else -> { upload += id; next[id] = l }
            }
        }
        return Plan(upload, uploadDeletes, applyLocal, removeLocal, next)
    }

    // --- Versions: ISO strings exactly as JavaScript's toISOString() writes them ------------------------

    private val ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC)

    fun iso(ms: Long): String = ISO.format(Instant.ofEpochMilli(ms))

    /** A time from the account (`2026-12-19T01:40:36.12+00:00`) in the form above; null when unreadable. */
    fun normIso(value: String?): String? = millis(value)?.let { iso(it) }

    fun millis(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            .recoverCatching { Instant.parse(value).toEpochMilli() }
            .getOrNull()
    }

    private fun time(value: String?): Long = millis(value) ?: 0L

    /** Unisono's `dictationVersion`: the last edit, else the time the dictation was made. */
    fun version(at: Long, editedAt: Long): String = iso(if (editedAt > 0) editedAt else at)

    // --- Entries -------------------------------------------------------------------------------------

    /** Where an entry of the account was made, from its `device` field. */
    enum class Origin(val id: String) {
        R1("r1"), ANDROID("android"), WEB("web");

        companion object {
            fun of(device: String?) = entries.firstOrNull { it.id == device } ?: WEB
        }
    }

    /** What diktat keeps of a dictation from the account. */
    data class Dictation(
        val id: String,
        val at: Long,
        val editedAt: Long,
        val text: String,
        /** The transcript before the AI tidied it up; empty when it equals [text]. */
        val raw: String,
        val seconds: Long,
        val origin: Origin,
        /** The entry as it came, so an edit here goes back up with every field the other apps put in. */
        val source: JsonObject,
    )

    fun dictationFromCloud(entry: JsonObject?): Dictation? {
        entry ?: return null
        val id = entry.str("id") ?: return null
        val text = entry.str("text")?.takeIf { it.isNotBlank() } ?: return null
        val raw = entry.str("raw").orEmpty()
        return Dictation(
            id = id,
            at = entry.num("at") ?: 0L,
            editedAt = entry.num("editedAt") ?: 0L,
            text = text,
            raw = if (raw == text) "" else raw,
            seconds = entry.num("seconds") ?: 0L,
            origin = Origin.of(entry.str("device")),
            source = entry,
        )
    }

    /**
     * An entry for the account in Unisono's format (`sanitizeHistory` in `js/dictation-core.js`). [source]
     * is the entry as it came from the account, for one that came from there; its other fields are kept.
     */
    fun dictationToCloud(
        id: String,
        at: Long,
        editedAt: Long,
        text: String,
        raw: String,
        seconds: Long,
        source: JsonObject?,
    ): JsonObject {
        val tidied = raw.isNotEmpty() && raw != text
        val fields = LinkedHashMap<String, JsonElement>()
        if (source == null) {
            fields["style"] = JsonPrimitive(if (tidied) STYLE_DIKTAT else STYLE_RAW)
            fields["styleName"] = JsonPrimitive(if (tidied) "diktat" else "")
            fields["kind"] = JsonPrimitive("dictation")
            fields["instruction"] = JsonPrimitive("")
            fields["device"] = JsonPrimitive(Origin.ANDROID.id)
        } else {
            fields.putAll(source)
        }
        fields["id"] = JsonPrimitive(id)
        fields["at"] = JsonPrimitive(at)
        fields["text"] = JsonPrimitive(text)
        fields["raw"] = JsonPrimitive(raw.ifEmpty { text })
        fields["seconds"] = JsonPrimitive(seconds)
        if (editedAt > 0) fields["editedAt"] = JsonPrimitive(editedAt) else fields.remove("editedAt")
        return JsonObject(fields)
    }

    private const val STYLE_RAW = "raw"
    private const val STYLE_DIKTAT = "diktat"

    // --- Transcripts (table `transcripts`, Unisono's archive): only read -----------------------------

    data class Transcript(
        val id: String,
        val title: String,
        val createdAt: Long,
        val seconds: Long,
        /** Speaker turns as text: "Name: what was said", one paragraph per turn. */
        val text: String,
    )

    /**
     * One row of the transcripts query in [HistorySync] (the fields of the archive entry it selects:
     * `title`, `createdAt`, `segments`, `speakers`). Null when it holds no text.
     */
    fun transcriptFromCloud(id: String, row: JsonObject): Transcript? {
        val segments = (row["segments"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        val names = (row["speakers"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            .mapNotNull { s -> s.str("id")?.let { it to (s.str("name") ?: it) } }.toMap()
        val text = transcriptText(segments.map { (it.str("speaker")) to it.str("text").orEmpty() }, names)
        if (text.isBlank()) return null
        val end = segments.maxOfOrNull { (it["end"] as? JsonPrimitive)?.doubleOrNull ?: 0.0 } ?: 0.0
        return Transcript(
            id = id,
            title = row.str("title").orEmpty(),
            createdAt = millis(row.str("createdAt")) ?: 0L,
            seconds = end.toLong(),
            text = text,
        )
    }

    /** Consecutive segments of one speaker form one paragraph, headed by the speaker's name. */
    fun transcriptText(segments: List<Pair<String?, String>>, names: Map<String, String>): String {
        val out = StringBuilder()
        var current: String? = null
        for ((speaker, raw) in segments) {
            val text = raw.trim()
            if (text.isEmpty()) continue
            if (out.isEmpty() || speaker != current) {
                if (out.isNotEmpty()) out.append("\n\n")
                val name = speaker?.let { names[it] ?: "Sprecher $it" }
                if (name != null) out.append(name).append(": ")
                current = speaker
            } else {
                out.append(' ')
            }
            out.append(text)
        }
        return out.toString()
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.contentOrNull

    private fun JsonObject.num(key: String): Long? {
        val p = this[key] as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.longOrNull ?: p.doubleOrNull?.toLong() ?: p.contentOrNull?.toLongOrNull()
    }

    @Suppress("unused")
    private fun JsonElement.primitiveOrNull() = runCatching { jsonPrimitive }.getOrNull()
}
