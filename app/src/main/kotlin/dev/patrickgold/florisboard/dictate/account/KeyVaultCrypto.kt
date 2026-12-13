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

import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The encryption of API keys in the Unisono account, byte for byte the same as Unisono Desktop
 * (`js/key-vault-core.js` in Luxx1993/unisono-app), so both apps read and write one vault:
 *
 *   sync password ──PBKDF2 (HMAC-SHA-256, rounds and 16-byte salt from the vault)──► AES-GCM key (256 bit)
 *
 * Every API key is encrypted on its own with a random 12-byte IV and bound to account and provider as
 * additional data. A known text encrypted the same way (the verifier) tells a wrong sync password from a
 * right one. The account only holds salt, rounds, verifier and ciphertexts.
 *
 * PBKDF2 is computed here over the UTF-8 bytes of the NFC-normalised password, as Web Crypto does, rather
 * than through a SecretKeyFactory whose char-to-byte conversion differs between providers.
 */
object KeyVaultCrypto {
    const val ITERATIONS = 600_000
    const val MIN_PASSWORD_LENGTH = 10
    private const val VERIFIER_TEXT = "unisono-key-vault-v1"
    private const val TAG_BITS = 128

    private val random = SecureRandom()

    /** One encrypted value as stored in the vault: Base64 IV and Base64 ciphertext (tag included). */
    data class Box(val iv: String, val ct: String)

    /** What a new vault puts into the account, plus the derived key for this device. */
    class NewVault(val key: ByteArray, val salt: String, val iterations: Int, val verifier: Box)

    fun keyContext(userId: String, provider: String) = "unisono:api-key:$userId:$provider"
    private fun verifierContext(userId: String) = "unisono:verifier:$userId"

    fun deriveKey(password: String, saltBase64: String, iterations: Int): ByteArray {
        val pw = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8)
        val salt = Base64.getDecoder().decode(saltBase64)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pw, "HmacSHA256"))
        // A 32-byte key is exactly one PBKDF2 block (block index 1).
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        val u = mac.doFinal()
        val out = u.copyOf()
        repeat(iterations - 1) {
            mac.update(u)
            mac.doFinal(u, 0)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }

    fun encrypt(key: ByteArray, text: String, context: String): Box {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(context.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
        return Box(b64(iv), b64(ct))
    }

    /** Throws when the key is wrong or the box was changed or moved to another place. */
    fun decrypt(key: ByteArray, box: Box, context: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, unb64(box.iv)))
        cipher.updateAAD(context.toByteArray(Charsets.UTF_8))
        return String(cipher.doFinal(unb64(box.ct)), Charsets.UTF_8)
    }

    fun createVault(password: String, userId: String): NewVault {
        val salt = b64(ByteArray(16).also { random.nextBytes(it) })
        val key = deriveKey(password, salt, ITERATIONS)
        return NewVault(key, salt, ITERATIONS, encrypt(key, VERIFIER_TEXT, verifierContext(userId)))
    }

    fun verify(key: ByteArray, verifier: Box, userId: String): Boolean =
        runCatching { decrypt(key, verifier, verifierContext(userId)) == VERIFIER_TEXT }.getOrDefault(false)

    /** The device key for an existing vault, or null when the sync password is wrong. */
    fun unlock(password: String, salt: String, iterations: Int, verifier: Box, userId: String): ByteArray? {
        val key = deriveKey(password, salt, iterations)
        return if (verify(key, verifier, userId)) key else null
    }

    fun encryptKey(key: ByteArray, userId: String, provider: String, value: String) =
        encrypt(key, value, keyContext(userId, provider))

    fun decryptKey(key: ByteArray, userId: String, provider: String, box: Box) =
        decrypt(key, box, keyContext(userId, provider))

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun unb64(text: String) = Base64.getDecoder().decode(text)
}
