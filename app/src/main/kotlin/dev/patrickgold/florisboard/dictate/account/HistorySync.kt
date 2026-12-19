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

import android.content.Context
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.dictate.data.history.DictateCloudKind
import dev.patrickgold.florisboard.dictate.data.history.DictateHistoryDao
import dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry
import dev.patrickgold.florisboard.dictate.data.history.DictateHistorySource
import dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.security.SecureRandom

/**
 * The history of diktat in step with the Unisono account, so Unisono Web, the Rabbit R1 (creation diktat r1)
 * and diktat show the same dictations:
 *
 *   - Dictations (table `dictations`) both ways: every finished dictation here goes up as text (never audio),
 *     dictations of Unisono Web and the R1 come into the history here. Edits and deletions travel too.
 *   - Transcripts (table `transcripts`, Unisono's archive, e.g. long conversations from the R1) only come
 *     here to be read and copied; removing one here only removes it from this phone.
 *
 * The rules are [HistorySyncPlan]'s. Runs with [UnisonoAccount] (opening the app, "Abgleichen") and shortly
 * after every change of the history ([request]). Needs a sign-in, not the sync password: nothing here is
 * encrypted beyond what the account itself does, just as in Unisono Web.
 */
object HistorySync {
    private const val FILE = "diktat_history_sync"
    private const val STATE = "state"
    /** Rows changed shortly before the last cursor are read again: the clocks of two writers may differ. */
    private const val OVERLAP_MS = 2_000L
    private const val REQUEST_DELAY_MS = 4_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val prefs by FlorisPreferenceStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var pending: Job? = null

    /** Whether the history goes into the account at all (Settings › Unisono account). */
    fun enabled(): Boolean = prefs.dictate.accountHistorySync.get() && prefs.dictate.historyEnabled.get()

    /** A change of the history: compare with the account a few seconds later (several changes, one run). */
    fun request(context: Context) {
        if (!enabled()) return
        val app = context.applicationContext
        pending?.cancel()
        pending = scope.launch {
            delay(REQUEST_DELAY_MS)
            UnisonoAccount.syncHistoryQuietly(app)
        }
    }

    /** The user deleted [entry]: a dictation is deleted in the account at the next run, a transcript stays hidden. */
    fun deletedByUser(context: Context, entry: DictateHistoryEntry) {
        val state = load(context)
        if (entry.cloudKind == DictateCloudKind.TRANSCRIPT) state.hidden += entry.cloudId else state.deleted += entry.cloudId
        save(context, state)
        request(context)
    }

    /** Signed out or another account: start over (the entries here stay). */
    fun forget(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().clear().apply()
    }

    /** One comparison with the account; returns how many entries changed on either side. */
    internal suspend fun run(context: Context, session: UnisonoCloud.Session): Int {
        if (!enabled()) return 0
        var state = load(context)
        if (state.user != session.userId) state = State(user = session.userId)
        val handled = state.deleted.toSet()
        val changes = dictations(context, session, state) + transcripts(context, session, state)
        // Deleted or hidden while this run was online: kept for the next one.
        val fresh = load(context)
        if (fresh.user == state.user || fresh.user.isEmpty()) {
            state.deleted = (fresh.deleted - handled).toMutableSet()
            state.hidden = (state.hidden + fresh.hidden).toMutableSet()
        }
        save(context, state)
        if (changes > 0) DictateHistoryStore.prune(context, prefs)
        return changes
    }

    // --- Dictations, both ways ------------------------------------------------------------------------

    private suspend fun dictations(context: Context, session: UnisonoCloud.Session, state: State): Int {
        val dao = DictateHistoryStore.dao(context)
        val rows = UnisonoCloud.pullRows(session, "dictations", "id,version,entry,deleted_at,updated_at", since(state.cursorDictations))
        val remote = HashMap<String, HistorySyncPlan.Remote>()
        val byId = HashMap<String, JsonObject>()
        var cursor = state.cursorDictations
        for (row in rows) {
            val id = row.str("id") ?: continue
            val version = HistorySyncPlan.normIso(row.str("version")) ?: continue
            remote[id] = HistorySyncPlan.Remote(version, deleted = row.str("deleted_at") != null)
            byId[id] = row
            cursor = later(cursor, row.str("updated_at"))
        }

        // Everything here that belongs in the account; a dictation that was never there gets its id now.
        val mine = dao.getAllNewestFirst()
            .filter { it.cloudKind == DictateCloudKind.DICTATION && !it.failed && it.text.isNotBlank() }
            .map { e ->
                if (e.cloudId.isNotEmpty()) return@map e
                val withId = e.copy(cloudId = newId())
                dao.setCloudId(e.id, withId.cloudId)
                withId
            }
        val local = mine.associate { it.cloudId to HistorySyncPlan.version(it.createdAt, it.editedAt) }
        val entryOf = mine.associateBy { it.cloudId }

        val plan = HistorySyncPlan.plan(local, state.known, remote, state.deleted)

        val now = HistorySyncPlan.iso(System.currentTimeMillis())
        val up = plan.upload.mapNotNull { id ->
            val e = entryOf[id] ?: return@mapNotNull null
            val source = e.cloudJson.takeIf { it.isNotEmpty() }
                ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
            row(session, id, local.getValue(id), HistorySyncPlan.dictationToCloud(
                id = id, at = e.createdAt, editedAt = e.editedAt, text = e.text, raw = e.originalText,
                seconds = e.durationSecs, source = source,
            ))
        } + plan.uploadDeletes.map { id -> row(session, id, now, null) }
        UnisonoCloud.upsertRows(session, "dictations", up)

        val known = plan.known.toMutableMap()
        val cutoff = ageCutoff()
        var down = 0
        run {
            for (id in plan.applyLocal) {
                val d = HistorySyncPlan.dictationFromCloud(byId[id]?.get("entry") as? JsonObject)
                if (d == null) { known.remove(id); continue }
                val existing = dao.getByCloudId(id, DictateCloudKind.DICTATION)
                if (existing != null) {
                    dao.update(existing.copy(
                        text = d.text, originalText = d.raw, editedAt = d.editedAt, cloudJson = d.source.toString(),
                    ))
                } else if (d.at < cutoff) {
                    // Older than the history keeps: not taken over, and not followed either.
                    known.remove(id); continue
                } else {
                    dao.insert(DictateHistoryEntry(
                        text = d.text, originalText = d.raw, createdAt = d.at,
                        providerId = PROVIDER_ID, providerName = originLabel(context, d.origin), model = "",
                        language = "", durationSecs = d.seconds, audioPath = null, audioBytes = 0L,
                        source = DictateHistorySource.ACCOUNT, reworded = d.raw.isNotEmpty(),
                        cloudId = id, origin = d.origin.id, editedAt = d.editedAt, cloudJson = d.source.toString(),
                    ))
                }
                down++
            }
            for (id in plan.removeLocal) {
                dao.getByCloudId(id, DictateCloudKind.DICTATION)?.let { removeQuietly(dao, it); down++ }
            }
        }
        state.known = known
        state.deleted = mutableSetOf()
        state.cursorDictations = cursor
        return up.size + down
    }

    // --- Transcripts, only to read --------------------------------------------------------------------

    private suspend fun transcripts(context: Context, session: UnisonoCloud.Session, state: State): Int {
        val dao = DictateHistoryStore.dao(context)
        val cutoff = ageCutoff()
        // The first time only what the history would keep anyway; the archive can be large.
        val since = since(state.cursorTranscripts)
            ?: if (cutoff > Long.MIN_VALUE) HistorySyncPlan.iso(cutoff) else null
        val rows = UnisonoCloud.pullRows(
            session, "transcripts",
            "id,deleted_at,updated_at,title:entry->>title,createdAt:entry->>createdAt," +
                "segments:entry->data->segments,speakers:entry->data->speakers",
            since,
        )
        var cursor = state.cursorTranscripts
        var changes = 0
        run {
            for (row in rows) {
                cursor = later(cursor, row.str("updated_at"))
                val id = row.str("id") ?: continue
                val existing = dao.getByCloudId(id, DictateCloudKind.TRANSCRIPT)
                if (row.str("deleted_at") != null) {
                    existing?.let { removeQuietly(dao, it); changes++ }
                    continue
                }
                if (id in state.hidden) continue
                val t = HistorySyncPlan.transcriptFromCloud(id, row) ?: continue
                val r1 = t.title.startsWith("R1 ")
                if (existing != null) {
                    dao.update(existing.copy(text = t.text, durationSecs = t.seconds, model = t.title))
                } else if (t.createdAt >= cutoff) {
                    dao.insert(DictateHistoryEntry(
                        text = t.text, createdAt = t.createdAt, providerId = PROVIDER_ID,
                        providerName = context.getString(
                            if (r1) R.string.dictate__account_origin_r1_talk else R.string.dictate__account_origin_archive,
                        ),
                        model = t.title, language = "", durationSecs = t.seconds, audioPath = null, audioBytes = 0L,
                        source = DictateHistorySource.ACCOUNT, reworded = false, cloudId = id,
                        cloudKind = DictateCloudKind.TRANSCRIPT,
                        origin = if (r1) HistorySyncPlan.Origin.R1.id else HistorySyncPlan.Origin.WEB.id,
                    ))
                } else {
                    continue
                }
                changes++
            }
        }
        state.cursorTranscripts = cursor
        return changes
    }

    // --- Plumbing -------------------------------------------------------------------------------------

    private const val PROVIDER_ID = "unisono"

    fun originLabel(context: Context, origin: HistorySyncPlan.Origin): String = context.getString(
        when (origin) {
            HistorySyncPlan.Origin.R1 -> R.string.dictate__account_origin_r1
            HistorySyncPlan.Origin.ANDROID -> R.string.dictate__account_origin_android
            HistorySyncPlan.Origin.WEB -> R.string.dictate__account_origin_web
        },
    )

    private suspend fun removeQuietly(dao: DictateHistoryDao, e: DictateHistoryEntry) {
        e.audioPath?.let { runCatching { File(it).delete() } }
        dao.delete(e.id)
    }

    private fun row(session: UnisonoCloud.Session, id: String, version: String, entry: JsonObject?) = buildJsonObject {
        put("user_id", session.userId)
        put("id", id)
        put("version", version)
        if (entry != null) {
            put("entry", entry); put("deleted_at", JsonNull)
        } else {
            put("entry", JsonNull); put("deleted_at", version)
        }
    }

    /** Ids like Unisono Web's (`d-` and random letters). */
    private fun newId(): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
        val rnd = SecureRandom()
        return "d-" + (1..14).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun ageCutoff(): Long {
        val days = prefs.dictate.historyMaxAgeDays.get().toLong()
        return if (days > 0) System.currentTimeMillis() - days * 86_400_000L else Long.MIN_VALUE
    }

    private fun since(cursor: String?): String? =
        HistorySyncPlan.millis(cursor)?.let { HistorySyncPlan.iso(it - OVERLAP_MS) }

    private fun later(a: String?, b: String?): String? {
        val tb = HistorySyncPlan.millis(b) ?: return a
        val ta = HistorySyncPlan.millis(a) ?: return b
        return if (tb > ta) b else a
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull

    // --- State: what was in step, per account; never the texts themselves -----------------------------

    private class State(
        val user: String = "",
        var known: Map<String, String> = emptyMap(),
        var deleted: MutableSet<String> = mutableSetOf(),
        var hidden: MutableSet<String> = mutableSetOf(),
        var cursorDictations: String? = null,
        var cursorTranscripts: String? = null,
    )

    @Synchronized
    private fun load(context: Context): State {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(STATE, null) ?: return State()
        val o = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return State()
        fun set(k: String) = (o[k] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toMutableSet()
        return State(
            user = o.str("user").orEmpty(),
            known = (o["known"] as? JsonObject).orEmpty().mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap(),
            deleted = set("deleted"),
            hidden = set("hidden"),
            cursorDictations = o.str("cursorDictations"),
            cursorTranscripts = o.str("cursorTranscripts"),
        )
    }

    @Synchronized
    private fun save(context: Context, s: State) {
        val o = buildJsonObject {
            put("user", s.user)
            put("known", JsonObject(s.known.mapValues { JsonPrimitive(it.value) }))
            put("deleted", JsonArray(s.deleted.map { JsonPrimitive(it) }))
            put("hidden", JsonArray(s.hidden.map { JsonPrimitive(it) }))
            s.cursorDictations?.let { put("cursorDictations", it) }
            s.cursorTranscripts?.let { put("cursorTranscripts", it) }
        }
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(STATE, o.toString()).apply()
    }

}
