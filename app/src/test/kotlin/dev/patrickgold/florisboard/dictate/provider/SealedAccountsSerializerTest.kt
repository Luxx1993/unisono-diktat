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

import javax.crypto.KeyGenerator
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The keyring as the settings file holds it: no key readable, none lost on the way there. */
class SealedAccountsSerializerTest {
    private fun cipher() = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().let { AesGcmText { it } }
    private val keyring = ProviderAccounts()
        .put(ProviderAccount(providerId = "mistral", apiKey = "m-secret", chatModel = "mistral-small-2603"))
        .put(ProviderAccount(providerId = "elevenlabs", apiKey = "xi-secret"))
        .put(ProviderAccount(providerId = "ollama"))

    @Test
    fun `keys are unreadable in the file and come back whole`() {
        val cipher = cipher()
        val stored = SealedAccountsSerializer(cipher).serialize(keyring)
        assertFalse(stored.contains("secret"))
        assertTrue(stored.contains("mistral-small-2603"))
        val fresh = SealedAccountsSerializer(cipher)
        assertEquals(keyring, fresh.deserialize(stored))
        assertFalse(fresh.holdsPlainKeys)
        // Unchanged keys keep their text, so an unrelated edit does not rewrite them.
        assertEquals(stored, fresh.serialize(keyring))
    }

    @Test
    fun `a file from before is read and asks to be written once`() {
        val serializer = SealedAccountsSerializer(cipher())
        assertEquals(keyring, serializer.deserialize(ProviderAccounts.Serializer.serialize(keyring)))
        assertTrue(serializer.holdsPlainKeys)
        assertFalse(serializer.serialize(keyring).contains("secret"))
        assertFalse(serializer.holdsPlainKeys)
    }

    @Test
    fun `a key this phone cannot open reads as none and is kept until a new one is entered`() {
        val stored = SealedAccountsSerializer(cipher()).serialize(keyring)
        val other = SealedAccountsSerializer(cipher())
        val read = other.deserialize(stored)
        assertEquals("", read.getOrEmpty("mistral").apiKey)
        assertEquals(stored, other.serialize(read))
        val renewed = read.edit("mistral") { it.copy(apiKey = "m-new") }
        assertEquals("m-new", other.deserialize(other.serialize(renewed)).getOrEmpty("mistral").apiKey)
    }

    @Test
    fun `a broken keystore loses no key`() {
        val serializer = SealedAccountsSerializer(AesGcmText { error("no keystore") })
        assertEquals(keyring, serializer.deserialize(serializer.serialize(keyring)))
        assertTrue(serializer.holdsPlainKeys)
    }
}
