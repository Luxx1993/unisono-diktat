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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyVaultCryptoTest {
    // Made by Unisono Desktop's own js/key-vault-core.js (Node), so this proves both apps read one vault.
    private val userId = "00000000-0000-4000-8000-000000000001"
    private val password = "Grüße aus dem Test, zehn+"
    private val salt = "R34XY5rPhZsqAwMT3xw5/w=="
    private val verifier = KeyVaultCrypto.Box("J7d/phmEI7pzmcfV", "RkGVmYsWTuRM0Uf9Ff6U7G1+UnhO2Gx2CwYNXGuEGOyedhin")
    private val elevenlabs = KeyVaultCrypto.Box("zk4B0Y1vFPXchXJb", "WQpvn5KXcEZuavhbtYm6YwJlUh5xX9f8D5i1LAh3AqvI")

    @Test
    fun `opens a vault made by Unisono Desktop`() {
        val key = assertNotNull(KeyVaultCrypto.unlock(password, salt, 600_000, verifier, userId))
        assertEquals("sk_test_value_123", KeyVaultCrypto.decryptKey(key, userId, "elevenlabs", elevenlabs))
    }

    @Test
    fun `wrong sync password is told apart`() {
        assertNull(KeyVaultCrypto.unlock("Gruesse aus dem Test, zehn+", salt, 600_000, verifier, userId))
    }

    @Test
    fun `a key cannot be moved to another provider or account`() {
        val key = KeyVaultCrypto.deriveKey(password, salt, 600_000)
        assertFailsWith<Exception> { KeyVaultCrypto.decryptKey(key, userId, "openai", elevenlabs) }
        assertFailsWith<Exception> { KeyVaultCrypto.decryptKey(key, "someone-else", "elevenlabs", elevenlabs) }
    }

    @Test
    fun `round trip of a new vault`() {
        val vault = KeyVaultCrypto.createVault("ein langes Sync-Passwort", userId)
        assertTrue(KeyVaultCrypto.verify(vault.key, vault.verifier, userId))
        val box = KeyVaultCrypto.encryptKey(vault.key, userId, "assembly", "abc")
        val again = assertNotNull(KeyVaultCrypto.unlock("ein langes Sync-Passwort", vault.salt, vault.iterations, vault.verifier, userId))
        assertEquals("abc", KeyVaultCrypto.decryptKey(again, userId, "assembly", box))
    }
}
