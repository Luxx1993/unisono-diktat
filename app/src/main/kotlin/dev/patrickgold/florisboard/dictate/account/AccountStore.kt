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
import android.content.SharedPreferences
import android.util.Base64
import dev.patrickgold.florisboard.dictate.provider.AesGcmText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * What the account needs on this device, kept apart from the settings:
 *
 *   - the session (access and refresh token) and the vault key derived from the sync password, both
 *     encrypted with a key of the Android Keystore that never leaves the device;
 *   - the sync state per account (fingerprints of the keys last in sync, never the keys themselves).
 *
 * It lives in its own SharedPreferences file, which neither the Android backup rules nor diktat's own
 * backup include: a restored or copied phone signs in again and asks for the sync password again.
 */
internal class AccountStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val wrap = AesGcmText.keystore(ALIAS)

    var session: UnisonoCloud.Session?
        get() {
            val raw = prefs.getString(SESSION, null) ?: return null
            val o = runCatching { json.parseToJsonElement(open(raw)).jsonObject }.getOrNull() ?: return null
            fun s(k: String) = o[k]?.jsonPrimitive?.contentOrNull.orEmpty()
            return UnisonoCloud.Session(
                accessToken = s("access"), refreshToken = s("refresh"),
                expiresAt = o["exp"]?.jsonPrimitive?.longOrNull ?: 0L,
                userId = s("user"), email = s("email"),
            ).takeIf { it.userId.isNotEmpty() && it.refreshToken.isNotEmpty() }
        }
        set(value) {
            if (value == null) { prefs.edit().remove(SESSION).apply(); return }
            val o = buildJsonObject {
                put("access", value.accessToken); put("refresh", value.refreshToken)
                put("exp", value.expiresAt); put("user", value.userId); put("email", value.email)
            }
            prefs.edit().putString(SESSION, seal(o.toString())).apply()
        }

    /** The vault key on this device for [userId] and the salt it was derived with, or null. */
    fun deviceKey(userId: String): Pair<ByteArray, String>? {
        val raw = prefs.getString(DEVICE_KEY + userId, null) ?: return null
        val salt = prefs.getString(DEVICE_SALT + userId, null) ?: return null
        val key = runCatching { Base64.decode(open(raw), Base64.NO_WRAP) }.getOrNull() ?: return null
        return key to salt
    }

    fun saveDeviceKey(userId: String, key: ByteArray, salt: String) {
        prefs.edit()
            .putString(DEVICE_KEY + userId, seal(Base64.encodeToString(key, Base64.NO_WRAP)))
            .putString(DEVICE_SALT + userId, salt)
            .apply()
    }

    fun forgetDeviceKey(userId: String) {
        prefs.edit().remove(DEVICE_KEY + userId).remove(DEVICE_SALT + userId).apply()
        resetSyncState(userId)
    }

    /** Fingerprints of the keys in sync after the last comparison, and whether there was one. */
    fun syncState(userId: String): Pair<Map<String, String>, Boolean> {
        val raw = prefs.getString(SYNC_STATE + userId, null) ?: return emptyMap<String, String>() to false
        val o = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return emptyMap<String, String>() to false
        val known = (o["known"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
            (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
        }.toMap()
        return known to (o["initialized"]?.jsonPrimitive?.booleanOrNull == true)
    }

    fun saveSyncState(userId: String, known: Map<String, String>) {
        val o = buildJsonObject {
            put("known", JsonObject(known.mapValues { JsonPrimitive(it.value) }))
            put("initialized", true)
        }
        prefs.edit().putString(SYNC_STATE + userId, o.toString()).apply()
    }

    fun resetSyncState(userId: String) {
        prefs.edit().remove(SYNC_STATE + userId).apply()
    }

    /** The PKCE verifier of a Google sign-in in progress. */
    var pendingVerifier: String?
        get() = prefs.getString(PKCE, null)
        set(value) = prefs.edit().apply { if (value == null) remove(PKCE) else putString(PKCE, value) }.apply()

    var lastSyncAt: Long
        get() = prefs.getLong(LAST_SYNC, 0L)
        set(value) = prefs.edit().putLong(LAST_SYNC, value).apply()

    // --- Android Keystore -----------------------------------------------------------------------------

    private fun seal(text: String): String = wrap.seal(text)

    private fun open(sealed: String): String = wrap.open(sealed)

    private companion object {
        const val FILE = "diktat_account"
        const val ALIAS = "diktat_account_wrap"
        const val SESSION = "session"
        const val DEVICE_KEY = "vault_key_"
        const val DEVICE_SALT = "vault_salt_"
        const val SYNC_STATE = "key_sync_"
        const val PKCE = "pkce_verifier"
        const val LAST_SYNC = "last_sync"
    }
}
