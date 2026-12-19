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
import android.content.Intent
import android.net.Uri
import android.util.Base64
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant

/**
 * The Unisono account in diktat: sign in (Google or e-mail and password), keep the API keys in step with
 * Unisono Desktop through the encrypted vault, and the dictation history with Unisono Web and the Rabbit R1
 * ([HistorySync]; transcripts of Unisono's archive only come here to be read). Glossary and settings of the
 * desktop app have no counterpart here.
 *
 * The sync password is asked for once per device. The key derived from it stays on this device
 * ([AccountStore]); the password itself is never stored and never sent anywhere.
 */
object UnisonoAccount {
    enum class Vault { UNKNOWN, NONE, LOCKED, UNLOCKED }

    data class State(
        val email: String? = null,
        val vault: Vault = Vault.UNKNOWN,
        val keyCount: Int = 0,
        val busy: Boolean = false,
        val lastSyncAt: Long = 0L,
        /** A problem to show, already in words for the user (see [Problem]). */
        val problem: Problem? = null,
        /** The outcome of the last action, for a short confirmation. */
        val done: Done? = null,
    ) {
        val signedIn get() = email != null
    }

    enum class Problem {
        OFFLINE, WRONG_LOGIN, EMAIL_NOT_CONFIRMED, SIGNED_OUT, WRONG_SYNC_PASSWORD, PASSWORD_TOO_SHORT,
        PASSWORDS_DIFFER, VAULT_EXISTS, NO_VAULT_TABLE, UNREADABLE_KEY, PASSWORD_CHANGED_ELSEWHERE, GOOGLE_FAILED, OTHER,
    }

    sealed interface Done {
        data object SignedIn : Done
        data class Synced(val changes: Int) : Done
        data class SetUp(val keys: Int) : Done
        data class Unlocked(val changes: Int) : Done
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val mutex = Mutex()
    private var store: AccountStore? = null
    private val prefs by FlorisPreferenceStore

    @Volatile private var appContext: Context? = null

    private fun store(context: Context): AccountStore {
        appContext = context.applicationContext
        return store ?: AccountStore(context.applicationContext).also { store = it }
    }

    /** Reads the local state (signed in or not, unlocked or not) without going online. */
    fun load(context: Context) {
        val s = store(context)
        val session = s.session
        _state.update {
            it.copy(
                email = session?.email?.ifEmpty { "–" },
                vault = when {
                    session == null -> Vault.UNKNOWN
                    s.deviceKey(session.userId) != null -> Vault.UNLOCKED
                    else -> it.vault
                },
                lastSyncAt = s.lastSyncAt,
            )
        }
    }

    fun clearMessage() = _state.update { it.copy(problem = null, done = null) }

    // --- Signing in and out ---------------------------------------------------------------------------

    suspend fun signInWithPassword(context: Context, email: String, password: String) = action(context) { s ->
        val session = UnisonoCloud.signInWithPassword(email.trim(), password)
        signedIn(s, session)
    }

    /** Opens the Google sign-in in the browser; it comes back through [AccountCallbackActivity]. */
    fun startGoogle(context: Context) {
        val verifier = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }
        val challenge = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            .let { Base64.encodeToString(it, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }
        store(context).pendingVerifier = verifier
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(UnisonoCloud.googleAuthorizeUrl(challenge)))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** The browser's way back: `app.diktat://login?code=…` (or `?error=…`). */
    suspend fun completeGoogle(context: Context, uri: Uri) = action(context) { s ->
        val code = uri.getQueryParameter("code")
        val verifier = s.pendingVerifier
        s.pendingVerifier = null
        if (code.isNullOrBlank() || verifier.isNullOrBlank()) {
            _state.update { it.copy(problem = Problem.GOOGLE_FAILED) }
            return@action
        }
        signedIn(s, UnisonoCloud.exchangeCode(code, verifier))
    }

    private suspend fun signedIn(s: AccountStore, session: UnisonoCloud.Session) {
        s.session = session
        _state.update { it.copy(email = session.email.ifEmpty { "–" }, vault = Vault.UNKNOWN, done = Done.SignedIn) }
        refreshVault(s, session)
        // With a key from an earlier sign-in still on the device, compare right away.
        if (_state.value.vault == Vault.UNLOCKED) syncNow(s, session)
        historyNow(session)
    }

    suspend fun signOut(context: Context) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val s = store(context)
            s.session?.let { session ->
                UnisonoCloud.signOut(session.accessToken)
                s.forgetDeviceKey(session.userId)
            }
            s.session = null
            s.lastSyncAt = 0L
            HistorySync.forget(context)
            _state.value = State()
        }
    }

    // --- The vault ------------------------------------------------------------------------------------

    /** Looks at the vault in the account (online) and compares the keys when this device is unlocked. */
    suspend fun refresh(context: Context, sync: Boolean = true) = action(context, quiet = true) { s ->
        val session = freshSession(s) ?: return@action
        refreshVault(s, session)
        if (sync && _state.value.vault == Vault.UNLOCKED) syncNow(s, session)
        if (sync) historyNow(session)
    }

    suspend fun sync(context: Context) = action(context) { s ->
        val session = freshSession(s) ?: return@action
        refreshVault(s, session)
        val keys = if (_state.value.vault == Vault.UNLOCKED) syncNow(s, session) else 0
        _state.update { it.copy(done = Done.Synced(keys + historyNow(session))) }
    }

    /** The history only, without a message (after a dictation, an edit or a deletion; see [HistorySync.request]). */
    suspend fun syncHistoryQuietly(context: Context) = action(context, quiet = true) { s ->
        val session = freshSession(s) ?: return@action
        historyNow(session)
    }

    /** First device with key sync: a new vault from a new sync password, then this device's keys go up. */
    suspend fun setUp(context: Context, password: String, repeat: String) = action(context) { s ->
        if (password.length < KeyVaultCrypto.MIN_PASSWORD_LENGTH) { problem(Problem.PASSWORD_TOO_SHORT); return@action }
        if (password != repeat) { problem(Problem.PASSWORDS_DIFFER); return@action }
        val session = freshSession(s) ?: return@action
        if (UnisonoCloud.fetchVault(session) != null) {
            _state.update { it.copy(vault = Vault.LOCKED, problem = Problem.VAULT_EXISTS) }
            return@action
        }
        val vault = KeyVaultCrypto.createVault(password, session.userId)
        UnisonoCloud.insertVault(session, vault.salt, vault.iterations, vault.verifier)
        s.saveDeviceKey(session.userId, vault.key, vault.salt)
        s.resetSyncState(session.userId)
        refreshVault(s, session)
        syncNow(s, session)
        _state.update { it.copy(done = Done.SetUp(it.keyCount)) }
    }

    /** Another device set the vault up: the sync password once, then the account's keys come here. */
    suspend fun unlock(context: Context, password: String) = action(context) { s ->
        val session = freshSession(s) ?: return@action
        val vault = UnisonoCloud.fetchVault(session) ?: run { refreshVault(s, session); return@action }
        val key = KeyVaultCrypto.unlock(password, vault.salt, vault.iterations, vault.verifier, session.userId)
        if (key == null) { problem(Problem.WRONG_SYNC_PASSWORD); return@action }
        s.saveDeviceKey(session.userId, key, vault.salt)
        s.resetSyncState(session.userId)   // first comparison on this device: the account wins
        _state.update { it.copy(vault = Vault.UNLOCKED) }
        _state.update { it.copy(done = Done.Unlocked(syncNow(s, session))) }
    }

    /** Forgets the vault key on this device; the keys here and in the account stay. */
    suspend fun forgetHere(context: Context) = action(context) { s ->
        val session = s.session ?: return@action
        s.forgetDeviceKey(session.userId)
        _state.update { it.copy(vault = Vault.LOCKED) }
    }

    private suspend fun refreshVault(s: AccountStore, session: UnisonoCloud.Session) {
        val vault = UnisonoCloud.fetchVault(session)
        val device = s.deviceKey(session.userId)
        val status = when {
            vault == null -> {
                if (device != null) s.forgetDeviceKey(session.userId)
                Vault.NONE
            }
            device == null -> Vault.LOCKED
            device.second != vault.salt || !KeyVaultCrypto.verify(device.first, vault.verifier, session.userId) -> {
                // The sync password was changed on another device: the key here no longer fits.
                s.forgetDeviceKey(session.userId)
                problem(Problem.PASSWORD_CHANGED_ELSEWHERE)
                Vault.LOCKED
            }
            else -> Vault.UNLOCKED
        }
        val count = vault?.keys?.values?.count { it["deleted"]?.jsonPrimitive?.booleanOrNull != true } ?: 0
        _state.update { it.copy(vault = status, keyCount = count) }
    }

    /** One comparison of the keys here with the vault; returns how many keys changed on either side. */
    private suspend fun syncNow(s: AccountStore, session: UnisonoCloud.Session): Int {
        val (key, _) = s.deviceKey(session.userId) ?: return 0
        val vault = UnisonoCloud.fetchVault(session) ?: return 0
        val userId = session.userId
        val providerIds = KeySyncPlan.syncedProviderIds()
        val keyring = prefs.dictate.providerAccounts.get()
        val local = providerIds.associate { KeySyncPlan.vaultId(it) to keyring[it]?.apiKey }
        val remote = vault.keys.filterKeys { it in local }.mapValues { (id, entry) ->
            if (entry["deleted"]?.jsonPrimitive?.booleanOrNull == true) {
                KeySyncPlan.Remote.Deleted
            } else {
                val box = KeyVaultCrypto.Box(entry.str("iv"), entry.str("ct"))
                runCatching { KeySyncPlan.Remote.Value(KeyVaultCrypto.decryptKey(key, userId, id, box)) }
                    .getOrElse { KeySyncPlan.Remote.Unreadable }
            }
        }
        val (known, initialized) = s.syncState(userId)
        val plan = KeySyncPlan.plan(local, remote, known, initial = !initialized)

        if (plan.upload.isNotEmpty()) {
            val now = Instant.now().toString()
            val next = vault.keys.toMutableMap()
            for ((id, value) in plan.upload) {
                next[id] = if (value == null) {
                    JsonObject(mapOf("deleted" to JsonPrimitive(true), "at" to JsonPrimitive(now)))
                } else {
                    val box = KeyVaultCrypto.encryptKey(key, userId, id, value)
                    JsonObject(UnisonoCloud.box(box) + ("at" to JsonPrimitive(now)))
                }
            }
            UnisonoCloud.updateVaultKeys(session, next)
        }
        if (plan.applyLocal.isNotEmpty()) {
            var updated = prefs.dictate.providerAccounts.get()
            for (providerId in providerIds) {
                val id = KeySyncPlan.vaultId(providerId)
                if (id !in plan.applyLocal) continue
                updated = updated.edit(providerId) { it.copy(apiKey = plan.applyLocal[id].orEmpty()) }
            }
            prefs.dictate.providerAccounts.set(updated)
        }
        s.saveSyncState(userId, plan.known)
        s.lastSyncAt = System.currentTimeMillis()
        refreshVault(s, session)
        _state.update {
            it.copy(
                lastSyncAt = s.lastSyncAt,
                problem = if (plan.unreadable.isNotEmpty()) Problem.UNREADABLE_KEY else it.problem,
            )
        }
        return plan.upload.size + plan.applyLocal.size
    }

    /** One comparison of the history with the account ([HistorySync]); returns how many entries changed. */
    private suspend fun historyNow(session: UnisonoCloud.Session): Int {
        val context = appContext ?: return 0
        val n = HistorySync.run(context, session)
        _state.update { it.copy(lastSyncAt = System.currentTimeMillis()) }
        return n
    }

    // --- Plumbing -------------------------------------------------------------------------------------

    /** The session, refreshed when its access token is (nearly) expired; null and signed out when that fails. */
    private fun freshSession(s: AccountStore): UnisonoCloud.Session? {
        val session = s.session ?: run { _state.value = State(); return null }
        if (session.expiresAt - 60 > System.currentTimeMillis() / 1000) return session
        return try {
            UnisonoCloud.refresh(session.refreshToken).also { s.session = it }
        } catch (e: UnisonoCloud.CloudException) {
            if (e.status in 400..499) {
                s.session = null
                _state.value = State(problem = Problem.SIGNED_OUT)
                null
            } else {
                throw e
            }
        }
    }

    private fun problem(p: Problem) = _state.update { it.copy(problem = p) }

    private suspend fun action(context: Context, quiet: Boolean = false, block: suspend (AccountStore) -> Unit) =
        withContext(Dispatchers.IO) {
            if (!mutex.tryLock()) return@withContext
            try {
                if (!quiet) _state.update { it.copy(busy = true, problem = null, done = null) }
                block(store(context))
            } catch (e: UnisonoCloud.CloudException) {
                problem(classify(e))
            } catch (e: java.io.IOException) {
                problem(Problem.OFFLINE)
            } catch (e: Exception) {
                problem(Problem.OTHER)
            } finally {
                _state.update { it.copy(busy = false) }
                mutex.unlock()
            }
        }

    private fun classify(e: UnisonoCloud.CloudException): Problem = when {
        e.code == "PGRST205" || e.code == "42P01" -> Problem.NO_VAULT_TABLE
        e.code == "email_not_confirmed" -> Problem.EMAIL_NOT_CONFIRMED
        e.code == "invalid_credentials" || (e.status == 400 && e.message.orEmpty().contains("Invalid login", true)) -> Problem.WRONG_LOGIN
        e.status == 401 -> Problem.SIGNED_OUT
        else -> Problem.OTHER
    }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
}
