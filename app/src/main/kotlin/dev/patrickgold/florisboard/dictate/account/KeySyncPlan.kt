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

import dev.patrickgold.florisboard.dictate.provider.ProviderRegistry
import java.security.MessageDigest

/**
 * Which API keys of diktat travel through the Unisono account, under which name, and how one comparison
 * of the keys here with the ones in the vault turns out. Same rules as Unisono Desktop (`js/key-sync.js`
 * and `planDoc` in `js/sync-core.js`):
 *
 *   - a key changed on one side since the last comparison travels to the other;
 *   - changed on both sides, this device wins;
 *   - on the first comparison of a device the account wins (a new device takes over what it has elsewhere);
 *   - a key removed on one side is removed on the other (a tombstone in the vault).
 *
 * Keys the vault holds for providers diktat does not know (Ollama, custom endpoints, …) are left alone, and
 * the desktop app leaves diktat-only ones (Soniox, Deepgram, …) alone in turn.
 */
object KeySyncPlan {
    /** diktat provider id → id in the vault, where the two apps name a provider differently. */
    private val VAULT_NAMES = mapOf(ProviderRegistry.ASSEMBLYAI.id to "assembly")

    /**
     * Providers whose key is not synced: endpoints of the user's own (the key belongs to an address that
     * lives on this device), the on-device engine and Azure (key bound to the user's own resource).
     */
    private val NOT_SYNCED = setOf("custom", "ollama", "local", "azure")

    fun vaultId(providerId: String): String = VAULT_NAMES[providerId] ?: providerId

    /** Every diktat provider whose key goes through the account. */
    fun syncedProviderIds(): List<String> =
        ProviderRegistry.presets
            .filter { it.apiKeyUrl != null && it.id !in NOT_SYNCED }
            .map { it.id }

    /** A remote entry: a readable value, a deletion, or a box this device cannot decrypt. */
    sealed interface Remote {
        data class Value(val value: String) : Remote
        data object Deleted : Remote
        data object Unreadable : Remote
    }

    /**
     * The outcome of one comparison, keyed by vault id. [upload]: values for the vault (null = deleted);
     * [applyLocal]: values for this device (null = remove the key); [known]: what was in sync afterwards.
     */
    data class Result(
        val upload: Map<String, String?>,
        val applyLocal: Map<String, String?>,
        val known: Map<String, String>,
        val unreadable: List<String>,
    )

    /**
     * [local]: this device's key per vault id (null or blank = none). [remote]: the vault's entries.
     * [known]: hashes from the last comparison. [initial]: first comparison on this device.
     */
    fun plan(
        local: Map<String, String?>,
        remote: Map<String, Remote>,
        known: Map<String, String>,
        initial: Boolean,
    ): Result {
        val upload = mutableMapOf<String, String?>()
        val apply = mutableMapOf<String, String?>()
        val nextKnown = known.toMutableMap()
        val unreadable = mutableListOf<String>()
        for ((id, rawLocal) in local) {
            val remoteValue = when (val r = remote[id]) {
                is Remote.Value -> r.value.ifBlank { null }
                Remote.Deleted, null -> null
                Remote.Unreadable -> { unreadable += id; continue }
            }
            val localValue = rawLocal?.trim()?.ifBlank { null }
            val k = if (initial) null else known[id]
            val lh = hash(localValue)
            val rh = hash(remoteValue)
            val localChanged = lh != k
            val remoteChanged = rh != k
            when {
                !localChanged && !remoteChanged -> Unit
                lh == rh -> nextKnown[id] = lh
                localChanged && !remoteChanged -> { upload[id] = localValue; nextKnown[id] = lh }
                !localChanged && remoteChanged -> { apply[id] = remoteValue; nextKnown[id] = rh }
                else -> {
                    // Both changed: on a device's first comparison the account wins, otherwise this device.
                    val merged = if (initial) remoteValue ?: localValue else localValue
                    val mh = hash(merged)
                    nextKnown[id] = mh
                    if (mh != rh) upload[id] = merged
                    if (mh != lh) apply[id] = merged
                }
            }
        }
        return Result(upload, apply, nextKnown, unreadable)
    }

    /** A fingerprint of a value for the sync state; the state never holds a key itself. */
    fun hash(value: String?): String {
        if (value == null) return "-"
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
