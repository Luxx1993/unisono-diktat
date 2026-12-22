/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.patrickgold.florisboard.lib.devtools.flogError
import dev.patrickgold.jetpref.datastore.model.PreferenceSerializer
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Text encrypted with AES-GCM, as `<iv>:<ciphertext>` in Base64. */
internal class AesGcmText(private val key: () -> SecretKey) {
    fun seal(text: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        val b64 = Base64.getEncoder()
        return b64.encodeToString(cipher.iv) + ":" + b64.encodeToString(ct)
    }

    fun open(sealed: String): String {
        val (iv, ct) = sealed.split(":", limit = 2)
        val b64 = Base64.getDecoder()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b64.decode(iv)))
        return String(cipher.doFinal(b64.decode(ct)), Charsets.UTF_8)
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        /** Encrypts with the Android Keystore key [alias], created on first use; it never leaves the device. */
        fun keystore(alias: String) = AesGcmText { keystoreKey(alias) }

        @Synchronized
        private fun keystoreKey(alias: String): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return gen.generateKey()
        }
    }
}

/**
 * The keyring as it is written to the settings file: like [ProviderAccounts.Serializer], with every API key
 * encrypted (December 2026). A plain key, from an older version or a restored backup, is still read;
 * [holdsPlainKeys] then says that the file wants writing once more.
 *
 * What the Keystore cannot open (a file moved to another phone) reads as "no key", and the sealed text is
 * written back as it was until a new key replaces it. Should the Keystore refuse to encrypt, the key is kept
 * readable rather than lost, and the next start tries again. No key is ever logged.
 */
internal class SealedAccountsSerializer(private val cipher: AesGcmText) : PreferenceSerializer<ProviderAccounts> {
    /** Plain key to sealed text: the keyring is written often, and an unchanged key keeps its text. */
    private val sealedByKey = ConcurrentHashMap<String, String>()

    /** Sealed text that could not be opened, by provider. */
    private val unreadable = ConcurrentHashMap<String, String>()

    @Volatile
    var holdsPlainKeys = false
        private set

    override fun serialize(value: ProviderAccounts): String {
        var plain = false
        val sealed = value.accounts.mapValues { (id, account) ->
            val key = account.apiKey
            val text = when {
                key.isEmpty() -> unreadable[id].orEmpty()
                else -> {
                    unreadable.remove(id)
                    seal(key) ?: key.also { plain = true }
                }
            }
            account.copy(apiKey = text)
        }
        holdsPlainKeys = plain
        return ProviderAccounts.Serializer.serialize(value.copy(accounts = sealed))
    }

    override fun deserialize(value: String): ProviderAccounts {
        val stored = ProviderAccounts.Serializer.deserialize(value)
        return stored.copy(accounts = stored.accounts.mapValues { (id, account) ->
            val text = account.apiKey
            when {
                text.isEmpty() -> account
                !text.startsWith(PREFIX) -> account.also { holdsPlainKeys = true }
                else -> account.copy(apiKey = open(text) ?: "".also { unreadable[id] = text })
            }
        })
    }

    private fun seal(key: String): String? = sealedByKey[key] ?: runCatching { PREFIX + cipher.seal(key) }
        .onFailure { flogError { "Could not encrypt an API key: ${it.javaClass.simpleName}" } }
        .getOrNull()?.also { sealedByKey[key] = it }

    private fun open(text: String): String? = runCatching { cipher.open(text.removePrefix(PREFIX)) }
        .onFailure { flogError { "Could not decrypt an API key: ${it.javaClass.simpleName}" } }
        .getOrNull()?.also { sealedByKey[it] = text }

    companion object {
        private const val PREFIX = "enc:v1:"
        val Default = SealedAccountsSerializer(AesGcmText.keystore("diktat_api_keys"))
    }
}
