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

import dev.patrickgold.florisboard.dictate.account.KeySyncPlan.Remote
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeySyncPlanTest {
    private fun h(v: String?) = KeySyncPlan.hash(v)

    @Test
    fun `provider names match Unisono Desktop`() {
        assertEquals("assembly", KeySyncPlan.vaultId("assemblyai"))
        assertEquals("elevenlabs", KeySyncPlan.vaultId("elevenlabs"))
        val ids = KeySyncPlan.syncedProviderIds()
        assertTrue("anthropic" in ids && "assemblyai" in ids && "elevenlabs" in ids)
        assertFalse("ollama" in ids || "local" in ids || "azure" in ids || "custom" in ids)
    }

    @Test
    fun `first comparison uploads what only this device has and takes what only the account has`() {
        val r = KeySyncPlan.plan(
            local = mapOf("anthropic" to "a1", "elevenlabs" to null),
            remote = mapOf("elevenlabs" to Remote.Value("e1")),
            known = emptyMap(), initial = true,
        )
        assertEquals(mapOf("anthropic" to "a1"), r.upload)
        assertEquals(mapOf("elevenlabs" to "e1"), r.applyLocal)
        assertEquals(h("a1"), r.known["anthropic"])
    }

    @Test
    fun `first comparison with different values on both sides takes the account's`() {
        val r = KeySyncPlan.plan(mapOf("groq" to "here"), mapOf("groq" to Remote.Value("there")), emptyMap(), initial = true)
        assertEquals(mapOf("groq" to "there"), r.applyLocal)
        assertTrue(r.upload.isEmpty())
    }

    @Test
    fun `later both changed - this device wins`() {
        val r = KeySyncPlan.plan(mapOf("groq" to "here"), mapOf("groq" to Remote.Value("there")), mapOf("groq" to h("old")), initial = false)
        assertEquals(mapOf("groq" to "here"), r.upload)
        assertTrue(r.applyLocal.isEmpty())
    }

    @Test
    fun `a key removed here becomes a deletion in the vault, and the other way round`() {
        val removedHere = KeySyncPlan.plan(mapOf("groq" to ""), mapOf("groq" to Remote.Value("k")), mapOf("groq" to h("k")), initial = false)
        assertEquals(mapOf("groq" to null), removedHere.upload)
        val removedThere = KeySyncPlan.plan(mapOf("groq" to "k"), mapOf("groq" to Remote.Deleted), mapOf("groq" to h("k")), initial = false)
        assertEquals(mapOf("groq" to null), removedThere.applyLocal)
    }

    @Test
    fun `nothing changed - nothing happens, unreadable entries are left alone`() {
        val r = KeySyncPlan.plan(
            mapOf("groq" to "k", "openai" to "o"),
            mapOf("groq" to Remote.Value("k"), "openai" to Remote.Unreadable),
            mapOf("groq" to h("k")), initial = false,
        )
        assertTrue(r.upload.isEmpty() && r.applyLocal.isEmpty())
        assertEquals(listOf("openai"), r.unreadable)
    }
}
