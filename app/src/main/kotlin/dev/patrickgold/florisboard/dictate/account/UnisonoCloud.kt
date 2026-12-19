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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The Unisono account (Supabase) over plain HTTPS, only what diktat needs: signing in and the encrypted
 * key vault (table `key_vault`, see `supabase/migrations/…_unisono_key_vault.sql` in Luxx1993/unisono-app).
 *
 * Only the publishable key is used here. It allows nothing beyond what Row Level Security permits, which
 * is a signed-in user's own row. The secret / service_role key never belongs in an app.
 */
object UnisonoCloud {
    const val URL = "https://bmjqvayuezbabuqzcnwn.supabase.co"
    const val PUBLISHABLE_KEY = "sb_publishable_Fhu-ZmklA7P4Up8c0QX-SQ_4j6bhudx"

    /** Where Google sends the browser back to after signing in (must be allowed in Supabase's redirect URLs). */
    const val REDIRECT_URL = "app.diktat://login"

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val JSON_TYPE = "application/json".toMediaType()

    data class Session(
        val accessToken: String,
        val refreshToken: String,
        /** Epoch seconds. */
        val expiresAt: Long,
        val userId: String,
        val email: String,
    )

    /** The vault row: salt, rounds, verifier and the entries per provider (raw JSON objects). */
    data class Vault(
        val salt: String,
        val iterations: Int,
        val verifier: KeyVaultCrypto.Box,
        val keys: Map<String, JsonObject>,
    )

    /** A failure the account reported, with its message when it gave one. */
    class CloudException(val status: Int, message: String, val code: String? = null) : IOException(message)

    fun signInWithPassword(email: String, password: String): Session =
        token("password", buildJsonObject { put("email", email); put("password", password) })

    fun refresh(refreshToken: String): Session =
        token("refresh_token", buildJsonObject { put("refresh_token", refreshToken) })

    fun exchangeCode(code: String, verifier: String): Session =
        token("pkce", buildJsonObject { put("auth_code", code); put("code_verifier", verifier) })

    /** The address that starts the Google sign-in in the browser (PKCE, the code comes back to [REDIRECT_URL]). */
    fun googleAuthorizeUrl(codeChallenge: String): String =
        "$URL/auth/v1/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("provider", "google")
            .addQueryParameter("redirect_to", REDIRECT_URL)
            .addQueryParameter("code_challenge", codeChallenge)
            .addQueryParameter("code_challenge_method", "s256")
            .build().toString()

    /** Ends this device's session on the server; failures are ignored (the local session goes anyway). */
    fun signOut(accessToken: String) {
        runCatching {
            execute(
                Request.Builder().url("$URL/auth/v1/logout?scope=local")
                    .post("{}".toRequestBody(JSON_TYPE))
                    .header("apikey", PUBLISHABLE_KEY)
                    .header("Authorization", "Bearer $accessToken")
                    .build(),
            )
        }
    }

    fun fetchVault(session: Session): Vault? {
        val body = execute(
            rest(session, "key_vault?select=kdf_salt,kdf_iterations,verifier,keys&user_id=eq.${session.userId}").get().build(),
        )
        val rows = json.parseToJsonElement(body) as? JsonArray ?: return null
        val row = rows.firstOrNull()?.jsonObject ?: return null
        val verifier = row["verifier"]?.jsonObject ?: return null
        return Vault(
            salt = row.string("kdf_salt") ?: return null,
            iterations = row["kdf_iterations"]?.jsonPrimitive?.intOrNull ?: return null,
            verifier = KeyVaultCrypto.Box(verifier.string("iv").orEmpty(), verifier.string("ct").orEmpty()),
            keys = (row["keys"] as? JsonObject).orEmpty()
                .mapNotNull { (k, v) -> (v as? JsonObject)?.let { k to it } }.toMap(),
        )
    }

    fun insertVault(session: Session, salt: String, iterations: Int, verifier: KeyVaultCrypto.Box) {
        val body = buildJsonObject {
            put("user_id", session.userId)
            put("kdf_salt", salt)
            put("kdf_iterations", iterations)
            put("verifier", box(verifier))
            put("keys", JsonObject(emptyMap()))
        }
        execute(rest(session, "key_vault").post(body.toString().toRequestBody(JSON_TYPE)).header("Prefer", "return=minimal").build())
    }

    fun updateVaultKeys(session: Session, keys: Map<String, JsonObject>) {
        val body = buildJsonObject { put("keys", JsonObject(keys)) }
        execute(
            rest(session, "key_vault?user_id=eq.${session.userId}")
                .patch(body.toString().toRequestBody(JSON_TYPE))
                .header("Prefer", "return=minimal").build(),
        )
    }

    // --- History (tables `dictations` and `transcripts` of Unisono, see HistorySync) -------------------

    /**
     * The rows of [table] changed after [since] (all of them when null), oldest change first, in pages.
     * [select] names the columns (PostgREST syntax, may pick fields of the entry: `title:entry->>title`).
     */
    fun pullRows(session: Session, table: String, select: String, since: String?): List<JsonObject> {
        val rows = ArrayList<JsonObject>()
        var from = 0
        while (true) {
            val url = "$URL/rest/v1/$table".toHttpUrl().newBuilder()
                .addQueryParameter("select", select)
                .addQueryParameter("user_id", "eq.${session.userId}")
                .addQueryParameter("order", "updated_at.asc")
                .apply { if (since != null) addQueryParameter("updated_at", "gt.$since") }
                .build()
            val body = execute(
                Request.Builder().url(url)
                    .header("apikey", PUBLISHABLE_KEY)
                    .header("Authorization", "Bearer ${session.accessToken}")
                    .header("Range-Unit", "items")
                    .header("Range", "$from-${from + PAGE_SIZE - 1}")
                    .get().build(),
            )
            val page = (json.parseToJsonElement(body) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            rows += page
            if (page.size < PAGE_SIZE) return rows
            from += PAGE_SIZE
        }
    }

    /** Inserts or replaces rows of [table] (key: account and id), as Unisono Web does. */
    fun upsertRows(session: Session, table: String, rows: List<JsonObject>) {
        if (rows.isEmpty()) return
        execute(
            rest(session, "$table?on_conflict=user_id,id")
                .post(JsonArray(rows).toString().toRequestBody(JSON_TYPE))
                .header("Prefer", "resolution=merge-duplicates,return=minimal")
                .build(),
        )
    }

    private const val PAGE_SIZE = 500

    fun box(b: KeyVaultCrypto.Box): JsonObject = buildJsonObject { put("iv", b.iv); put("ct", b.ct) }

    // --- internals ---------------------------------------------------------------------------------

    private fun token(grant: String, body: JsonObject): Session {
        val text = execute(
            Request.Builder().url("$URL/auth/v1/token?grant_type=$grant")
                .post(body.toString().toRequestBody(JSON_TYPE))
                .header("apikey", PUBLISHABLE_KEY)
                .build(),
        )
        val o = json.parseToJsonElement(text).jsonObject
        val user = o["user"]?.jsonObject
        val expiresAt = o["expires_at"]?.jsonPrimitive?.longOrNull
            ?: (System.currentTimeMillis() / 1000 + (o["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600))
        return Session(
            accessToken = o.string("access_token") ?: throw CloudException(500, "no access token"),
            refreshToken = o.string("refresh_token").orEmpty(),
            expiresAt = expiresAt,
            userId = user?.string("id") ?: throw CloudException(500, "no user"),
            email = user.string("email").orEmpty(),
        )
    }

    private fun rest(session: Session, path: String) = Request.Builder()
        .url("$URL/rest/v1/$path")
        .header("apikey", PUBLISHABLE_KEY)
        .header("Authorization", "Bearer ${session.accessToken}")

    private fun execute(request: Request): String {
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val o = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                val code = o?.string("error_code") ?: o?.string("code") ?: o?.string("error")
                val msg = o?.string("error_description") ?: o?.string("msg") ?: o?.string("message") ?: "HTTP ${response.code}"
                throw CloudException(response.code, msg, code)
            }
            return text
        }
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonElement)?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
}
