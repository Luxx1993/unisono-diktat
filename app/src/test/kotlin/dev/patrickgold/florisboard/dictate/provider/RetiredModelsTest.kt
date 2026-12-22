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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class RetiredModelsTest {

    @Test
    fun `a keyring without retired models stays the same instance`() {
        val keyring = ProviderAccounts().put(
            ProviderAccount(providerId = "mistral", transcriptionModel = "voxtral-mini-transcribe-3", chatModel = "mistral-small-2603"),
        )
        assertSame(keyring, keyring.replaceRetiredModels())
    }

    @Test
    fun `the catalog names Mistral's API refuses move to the API names`() {
        val mistral = ProviderAccounts()
            .put(ProviderAccount(providerId = "mistral", transcriptionModel = "voxtral-small-transcribe-3-0",
                realtimeModel = "voxtral-mini-transcribe-realtime-3-0"))
            .replaceRetiredModels()
            .getOrEmpty("mistral")
        assertEquals("voxtral-small-transcribe-3", mistral.transcriptionModel)
        assertEquals("voxtral-mini-transcribe-realtime-3", mistral.realtimeModel)
    }

    @Test
    fun `retired models move to their successor, per field`() {
        val keyring = ProviderAccounts()
            .put(ProviderAccount(providerId = "mistral", transcriptionModel = "voxtral-mini-latest",
                realtimeModel = "voxtral-mini-transcribe-realtime-2602", chatModel = "mistral-small-2603"))
            .put(ProviderAccount(providerId = "soniox", transcriptionModel = "stt-async-v5", realtimeModel = "stt-rt-v5"))
            .put(ProviderAccount(providerId = "gemini", chatModel = "gemini-3.1-flash-lite"))
            .put(ProviderAccount(providerId = "openai", transcriptionModel = "whisper-1", chatModel = "gpt-6-luna"))
            .put(ProviderAccount(providerId = "ovhcloud", chatModel = "Mistral-Small-3.2-24B-Instruct-2506"))
            .replaceRetiredModels()
        val mistral = keyring.getOrEmpty("mistral")
        assertEquals("voxtral-mini-transcribe-3", mistral.transcriptionModel)
        assertEquals("voxtral-mini-transcribe-realtime-3", mistral.realtimeModel)
        assertEquals("mistral-small-2603", mistral.chatModel)
        assertEquals("stt-async-v6", keyring.getOrEmpty("soniox").transcriptionModel)
        assertEquals("stt-rt-v6", keyring.getOrEmpty("soniox").realtimeModel)
        assertEquals("gemini-3.5-flash-lite", keyring.getOrEmpty("gemini").chatModel)
        assertEquals("gpt-oss-20b", keyring.getOrEmpty("ovhcloud").chatModel)
        assertEquals("gpt-transcribe", keyring.getOrEmpty("openai").transcriptionModel)
        assertEquals("gpt-6-luna", keyring.getOrEmpty("openai").chatModel)
    }

    @Test
    fun `the AssemblyAI sync variant keeps its suffix`() {
        val keyring = ProviderAccounts()
            .put(ProviderAccount(providerId = "assemblyai", transcriptionModel = "universal-3-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}"))
            .replaceRetiredModels()
        assertEquals("universal-3-5-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}", keyring.getOrEmpty("assemblyai").transcriptionModel)
    }

    @Test
    fun `Universal-3_5 Pro moves to STT-3_7, in batch and live, and the Sync API keeps its model`() {
        val sync = "universal-3-5-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}"
        val live = ProviderAccounts()
            .put(ProviderAccount(providerId = "assemblyai", transcriptionModel = "universal-3-5-pro", realtimeModel = "universal-3-5-pro"))
            .replaceRetiredModels().getOrEmpty("assemblyai")
        assertEquals("assemblyai-stt-3-7", live.transcriptionModel)
        assertEquals("assemblyai-stt-3-7-realtime", live.realtimeModel)
        val keyring = ProviderAccounts().put(ProviderAccount(providerId = "assemblyai", transcriptionModel = sync))
        assertSame(keyring, keyring.replaceRetiredModels())
    }

    @Test
    fun `an account set to worldwide keeps that through its models, any other stays in the EU`() {
        fun moved(url: String) = ProviderAccounts.Serializer.deserialize(ProviderAccounts.Serializer.serialize(
            ProviderAccounts().put(ProviderAccount(providerId = "mistral", customBaseUrl = url, chatModel = "mistral-5-nano")),
        )).getOrEmpty("mistral")
        val global = moved("https://api.mistral.ai/v1/")
        assertEquals("", global.customBaseUrl)
        assertEquals("mistral-5-nano@global", global.chatModel)
        assertEquals("voxtral-mini-transcribe-3-1@global", global.transcriptionModel)
        assertEquals("voxtral-mini-transcribe-realtime-3-1@global", global.realtimeModel)
        for (url in listOf("", "https://api.eu.mistral.ai/v1/")) {
            assertEquals(ProviderAccount(providerId = "mistral", chatModel = "mistral-5-nano"), moved(url))
        }
    }

    @Test
    fun `a retired model keeps its region`() {
        val keyring = ProviderAccounts().put(ProviderAccount(providerId = "mistral", chatModel = "mistral-large-2512@global"))
        assertEquals("mistral-large-4@global", keyring.replaceRetiredModels().getOrEmpty("mistral").chatModel)
    }

    @Test
    fun `the same model id at another provider is left alone`() {
        val keyring = ProviderAccounts().put(ProviderAccount(providerId = "openrouter", transcriptionModel = "voxtral-mini-latest"))
        assertSame(keyring, keyring.replaceRetiredModels())
    }
}
