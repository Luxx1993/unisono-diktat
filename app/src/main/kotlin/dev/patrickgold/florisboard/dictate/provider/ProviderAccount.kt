/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import dev.patrickgold.florisboard.lib.devtools.flogError
import dev.patrickgold.jetpref.datastore.model.PreferenceSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The per-provider credential record of the keyring (see [ProviderAccounts]).
 *
 * One [ProviderAccount] holds everything needed to talk to a single provider: its API key, the chosen
 * transcription/chat models and – for user-defined endpoints – a base URL and display name. Built-in
 * providers are keyed by their [ProviderRegistry] id ("openai", "groq", …); custom endpoints get a
 * generated `custom:<uuid>` id so the user can keep several of them side by side.
 *
 * Empty model strings mean "use the provider preset's default model". [cachedModels] is the last
 * fetched `/models` catalog (see [LlmProvider.listModels]) so the model picker is instant and works
 * offline; [cachedModelsAt] is its epoch-millis timestamp for staleness checks.
 */
@Serializable
data class ProviderAccount(
    val providerId: String,
    val displayName: String = "",
    val apiKey: String = "",
    val customBaseUrl: String = "",
    val transcriptionModel: String = "",
    val chatModel: String = "",
    /**
     * Chosen real-time streaming model for this provider (issue #128); empty = use the preset's
     * defaultRealtimeModel. Additive field, defaults empty for older stored accounts. Only meaningful
     * when the provider supports realtime and global real-time mode is on.
     */
    val realtimeModel: String = "",
    val cachedModels: List<String> = emptyList(),
    val cachedModelsAt: Long = 0L,
    /**
     * Ids from [cachedModels] whose catalog entry reports audio input → transcription-capable, even when
     * the id has no whisper/transcribe-style name (issue #132). Additive field, defaults empty for older
     * stored accounts; repopulated on the next live model fetch.
     */
    val cachedAudioModels: List<String> = emptyList(),
    /**
     * Ids from [cachedModels] that are DEDICATED speech-to-text models (audio in → transcription out, e.g.
     * OpenRouter's MAI-Transcribe / Whisper / Parakeet). Surfaced in the transcription picker but kept
     * separate from [cachedAudioModels] so they're never mistaken for chat-audio (#130) models (issue #157).
     * Additive field, defaults empty; repopulated on the next live model fetch.
     */
    val cachedTranscriptionModels: List<String> = emptyList(),
    /**
     * Single-call multimodal transcription (issue #130): when on, this provider's transcription model is
     * an audio-capable chat model and dictation is sent to `chat/completions` with `input_audio` in one
     * request (transcribe + format together) instead of using the dedicated STT endpoint plus a separate
     * rewording call. Additive field, defaults off for older stored accounts.
     */
    val transcriptionViaChat: Boolean = false,
    /**
     * Self-hosted streaming (issue #249): this endpoint speaks the OpenAI realtime protocol under
     * `/v1/realtime`, so live transcription can run against it instead of a cloud provider. Nothing in an
     * HTTP catalog says whether a server does, so the user tells us. Additive field, defaults off.
     */
    val customRealtime: Boolean = false,
    /**
     * Wake-on-demand support (issue #189): send a throwaway `/models` request as soon as this endpoint is
     * known to be needed — when a recording starts, if it transcribes, and when a rewording is known to be
     * coming, if it rewords — so a machine that only wakes on network traffic has the dictation's length
     * as a head start instead of the user waiting out its boot.
     *
     * A common self-hosting shape is a small always-on box in front of a GPU machine that sleeps between
     * jobs. Only ever useful for an endpoint of the user's own, and nothing about a server says whether it
     * sleeps, so this is theirs to state. Additive field, defaults off.
     */
    val customWarmUp: Boolean = false,
    /**
     * Trust CA certificates the user installed, for this endpoint only (issue #137, scoped in #383).
     *
     * It was one switch for the whole app. Turned on for a server behind a private CA, it also let anything
     * holding a certificate from that CA — typically a company's TLS-inspecting proxy — read the traffic to
     * every cloud provider, keys included. Additive field, defaults off; accounts that existed while the old
     * switch was on were moved over with it on.
     */
    val trustUserCerts: Boolean = false,
) {
    /** True once the user has supplied a usable key (or this is a keyless endpoint like Ollama). */
    val hasKey: Boolean
        get() = apiKey.isNotBlank()

    /** True for user-defined endpoints (the legacy singular "custom" id or a "custom:<uuid>" one). */
    val isCustom: Boolean
        get() = providerId == LEGACY_CUSTOM_ID || providerId.startsWith(CUSTOM_PREFIX)

    /**
     * Whether this account needs a credential before it can be used at all.
     *
     * A server of the user's own does not, and neither do Ollama or the on-device engine — the
     * `Authorization` header is simply left off.
     *
     * One rule for one question (issue #273). The setup wizard used to derive its own by resolving the
     * provider through [ProviderRegistry.byId], which returns null for a `custom:<uuid>` id — so a
     * working keyless self-hosted endpoint was reported as "not set up" while the runtime happily
     * dictated through it.
     */
    val requiresCredential: Boolean
        get() = !isCustom && ProviderRegistry.byId(providerId)?.apiKeyUrl != null

    companion object {
        const val CUSTOM_PREFIX = "custom:"

        /** The single custom-endpoint id the legacy app / early fork used (pre-keyring). */
        const val LEGACY_CUSTOM_ID = "custom"

        /** Mints a fresh, unique id for a user-defined endpoint. */
        fun newCustomId(): String = CUSTOM_PREFIX + UUID.randomUUID().toString().take(8)
    }
}

/**
 * This account with every secret stripped out, the rest left exactly as it was (issue #367).
 *
 * What survives is configuration: which provider, which models, which endpoint. What goes is everything
 * that authenticates: the key.
 *
 * An account that comes out of here reads as "provider chosen, not set up yet", which is a state the app
 * has always had to handle — see [ProviderAccount.requiresCredential].
 */
fun ProviderAccount.withoutSecrets(): ProviderAccount = copy(
    apiKey = "",
)

/** [withoutSecrets] across the whole keyring. */
fun ProviderAccounts.withoutSecrets(): ProviderAccounts =
    copy(accounts = accounts.mapValues { (_, account) -> account.withoutSecrets() })

/**
 * This keyring with the secrets of [local] filled back in wherever it has none (issue #367).
 *
 * The repair for restoring a credential-free backup in Merge mode: the whole keyring is a single
 * preference, so an incoming blob with blanked keys would otherwise replace real keys with nothing.
 *
 * An account the archive carries that [local] has never
 * seen is left as it is; there is nothing to fill it from. And the archive always wins where it has
 * something, so a restore can still bring a newer key.
 */
fun ProviderAccounts.withSecretsFrom(local: ProviderAccounts): ProviderAccounts = copy(
    accounts = accounts.mapValues { (providerId, account) ->
        if (account.hasAnySecret) return@mapValues account
        val mine = local[providerId] ?: return@mapValues account
        account.copy(
            apiKey = mine.apiKey,
        )
    }
)

/** Whether this account carries any credential at all — the unit [withSecretsFrom] works in. */
private val ProviderAccount.hasAnySecret: Boolean
    get() = apiKey.isNotBlank()

/**
 * Whether this keyring has accounts but not one credential among them — i.e. it came out of
 * [withoutSecrets] (issue #367).
 *
 * Asked by the restore screen, so it can say up front that no keys will come back from this archive
 * instead of leaving the user to discover it after a device change. An empty keyring answers false: there
 * is nothing to say about it.
 */
val ProviderAccounts.hasNoSecrets: Boolean
    get() = accounts.isNotEmpty() && accounts.values.none { it.hasAnySecret }

/**
 * Whether a dictation can go out as a single `chat/completions` request with the audio in it (#130).
 *
 * A **routing** question, not a judgement about what a model is good at: the on-device engine has no
 * chat endpoint at all, and Google's and Mistral's dedicated speech-to-text models answer on their own
 * endpoint (#292), so none of them can be posted to. Everything else is offered, and whether the model actually
 * accepts audio is the user's business — see [sharedSingleCallModel].
 *
 * The settings dialog folds its fields on the switch alone, and the rewording model follows the field the
 * user can see; having this decide those too is what left the switch looking broken (#313). Mistral's
 * transcription models are the exception: they never take a chat request, so with one of them the dialog
 * keeps both fields and does not offer the switch.
 */
fun singleCallApplies(transcriptionViaChat: Boolean, preset: ProviderPreset, model: String): Boolean =
    transcriptionViaChat &&
        preset.transcriptionApi != TranscriptionApi.LOCAL_ONDEVICE &&
        !(preset.id == ProviderRegistry.GEMINI.id && ProviderRegistry.isGeminiTranscribeModel(model)) &&
        !ProviderRegistry.isMistralTranscribeModel(preset.id, model)

/**
 * The model to reword with for [account] — the one the settings dialog says will be used, which is not
 * always the one [ProviderAccount.chatModel] holds (issue #313).
 *
 * With single-call on, the dialog folds the rewording field into the transcription one and labels it
 * "Transcription & rewording model". Rewording used to go on reading `chatModel` regardless, which that
 * fold leaves blank forever, so every rewording went to the preset default and no setting could change
 * it. So the merged field wins when it holds something ([sharedSingleCallModel]); otherwise the rewording
 * field's own value, and failing that the preset default — which is what an empty box has always meant.
 * A preset without one (a server of the user's own) is asked for whatever OpenAI's default is: read from
 * that preset rather than spelled out here, where a copy of `gpt-4o-mini` outlived its retirement notice.
 */
fun chatModelFor(
    account: ProviderAccount,
    preset: ProviderPreset,
    fallback: String = ProviderRegistry.OPENAI.defaultChatModel.orEmpty(),
): String {
    sharedSingleCallModel(account)?.let { return it }
    return account.chatModel.ifBlank { preset.defaultChatModel ?: fallback }
}

/**
 * The transcription model when it is also the rewording model, else null.
 *
 * Two conditions, and neither of them is a guess about the model. The switch has to be on, because that
 * is what folds the two fields into one on screen; and something has to actually stand in that field,
 * because an empty box is not a choice — it is the preset default showing through, and each field then
 * falls back to its own. Sharing a *default* would mean a fresh Gemini account rewording with
 * `gemini-3.5-transcribe`, which fails, so nothing would work until the user typed something.
 *
 * What is emphatically not asked is whether the chosen model can do both. The app has no reliable way to
 * know — the modality data it once used was wrong often enough to mislead — and a version that decided
 * for the user refused to merge the fields and left the switch looking broken. Choosing a model that
 * serves both is the user's job here, and when it does not, the error names the model they chose.
 */
private fun sharedSingleCallModel(account: ProviderAccount): String? =
    account.transcriptionModel.takeIf {
        account.transcriptionViaChat && it.isNotBlank() &&
            !ProviderRegistry.isMistralTranscribeModel(account.providerId, it)
    }

/**
 * Whether [chatModelFor] answered with the built-in default rather than with anything the user chose.
 *
 * Worth asking when a rewording fails: a provider naming a model the user has never heard of reads as
 * the app sending the wrong thing, which is exactly how #313 was reported. Knowing the model came from
 * the preset turns that into one sentence about where it came from and where to change it.
 */
fun chatModelIsPresetDefault(account: ProviderAccount, preset: ProviderPreset): Boolean =
    // A model handed over by the merged field is the user's choice like any other, so it needs no
    // explanation of where it came from.
    sharedSingleCallModel(account) == null && account.chatModel.isBlank()

/**
 * The provider keyring: every configured [ProviderAccount] keyed by provider id. Persisted as a single
 * JetPref `custom` preference (see `AppPrefs.dictate.providerAccounts`) using [Serializer], mirroring
 * the `EmojiHistory` pattern. Switching the active transcription/rewording provider is just a change of
 * the `active*ProviderId` pointer – each provider keeps its own key and models here.
 */
@Serializable
data class ProviderAccounts(
    val accounts: Map<String, ProviderAccount> = emptyMap(),
) {
    operator fun get(providerId: String): ProviderAccount? = accounts[providerId]

    /** Returns the stored account or a fresh empty one for [providerId] (never null). */
    fun getOrEmpty(providerId: String): ProviderAccount =
        accounts[providerId] ?: ProviderAccount(providerId = providerId)

    /** Returns a copy with [account] inserted/replaced under its own id. */
    fun put(account: ProviderAccount): ProviderAccounts =
        copy(accounts = accounts + (account.providerId to account))

    /** Returns a copy with [providerId] removed (used to delete a custom endpoint). */
    fun remove(providerId: String): ProviderAccounts =
        copy(accounts = accounts - providerId)

    /** In-place style edit helper: apply [block] to the account (existing or empty) and store it. */
    fun edit(providerId: String, block: (ProviderAccount) -> ProviderAccount): ProviderAccounts =
        put(block(getOrEmpty(providerId)))

    /**
     * Folds the former "AssemblyAI Sync" entry (`assemblyai_sync`) into the single AssemblyAI account: the
     * key and a custom address move over unless AssemblyAI has its own, the entry disappears. When the
     * sync entry was the active transcription provider ([syncWasActive]), AssemblyAI takes over its model
     * as the `-sync` variant so dictation keeps using the one-request endpoint. No-op without such an entry.
     */
    fun foldAssemblySync(syncWasActive: Boolean): ProviderAccounts {
        val sync = accounts[LEGACY_ASSEMBLY_SYNC_ID] ?: return this
        val target = getOrEmpty(ProviderRegistry.ASSEMBLYAI.id)
        val syncModel = sync.transcriptionModel.ifBlank { "universal-3-5-pro" }
            .removeSuffix(ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX) + ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX
        val merged = target.copy(
            apiKey = target.apiKey.ifBlank { sync.apiKey },
            customBaseUrl = target.customBaseUrl.ifBlank { sync.customBaseUrl.replace("://sync.", "://api.") },
            transcriptionModel = if (syncWasActive) syncModel else target.transcriptionModel,
        )
        return remove(LEGACY_ASSEMBLY_SYNC_ID).put(merged)
    }

    /**
     * Moves every stored model the provider has switched off, or is about to, onto its successor
     * (list in [RETIRED_MODELS], checked 2026-11-06). Only exact stored ids change; a model the user
     * picked that is still served stays as it is. Returns this same instance when nothing changes.
     */
    fun replaceRetiredModels(): ProviderAccounts {
        var changed = false
        val updated = accounts.mapValues { (id, account) ->
            val renames = RETIRED_MODELS[id] ?: return@mapValues account
            fun swap(model: String): String {
                renames[model]?.let { return it }
                val suffix = listOf(ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX, MISTRAL_GLOBAL_SUFFIX)
                    .firstOrNull { model.endsWith(it) } ?: return model
                return renames[model.removeSuffix(suffix)]?.let { it + suffix } ?: model
            }
            val next = account.copy(
                transcriptionModel = swap(account.transcriptionModel),
                chatModel = swap(account.chatModel),
                // A batch successor is no streaming model: AssemblyAI's live 3.7 has its own id.
                realtimeModel = swap(account.realtimeModel).let {
                    if (id == "assemblyai" && it == "assemblyai-stt-3-7") "assemblyai-stt-3-7-realtime" else it
                },
            )
            if (next != account) changed = true
            next
        }
        return if (changed) copy(accounts = updated) else this
    }

    /**
     * The region used to be one choice for the whole Mistral account, stored as its base URL; it now hangs on each
     * model. An account set to worldwide keeps sending there: its models get the suffix, a blank one becomes the
     * default it stood for. Returns this same instance when nothing changes.
     */
    fun moveMistralRegionToModels(): ProviderAccounts {
        val preset = ProviderRegistry.MISTRAL
        val account = accounts[preset.id] ?: return this
        if (account.customBaseUrl.isBlank()) return this
        val region = ProviderRegistry.regionOf(preset, account.customBaseUrl) ?: return this
        fun global(model: String, default: String?) =
            model.ifBlank { default.orEmpty() }.removeSuffix(MISTRAL_GLOBAL_SUFFIX) + MISTRAL_GLOBAL_SUFFIX
        val moved = account.copy(customBaseUrl = "")
        return put(
            if (region.id != "global") moved else moved.copy(
                transcriptionModel = global(account.transcriptionModel, preset.defaultTranscriptionModel),
                chatModel = global(account.chatModel, preset.defaultChatModel),
                realtimeModel = global(account.realtimeModel, preset.defaultRealtimeModel),
            ),
        )
    }

    object Serializer : PreferenceSerializer<ProviderAccounts> {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        override fun serialize(value: ProviderAccounts): String =
            json.encodeToString(value)

        override fun deserialize(value: String): ProviderAccounts =
            deserializeOrNull(value) ?: Empty

        /**
         * [deserialize] without the fallback: null when [value] is not a keyring at all.
         *
         * [deserialize] has to answer with *something*, and `Empty` is the only safe answer for a live
         * preference read. But a caller that rewrites the keyring — the backup redaction in issue #367 —
         * must be able to tell "no accounts" from "could not read this", because writing `Empty` back over
         * an unreadable blob would destroy every key it failed to parse. Same parser, same config, so the
         * two can never drift apart.
         */
        fun deserializeOrNull(value: String): ProviderAccounts? = try {
            json.decodeFromString<ProviderAccounts>(value).moveMistralRegionToModels()
        } catch (e: Exception) {
            // The class only: the parser quotes the input in its message, and the input holds the keys.
            flogError { "Failed to deserialize ProviderAccounts: ${e.javaClass.simpleName}" }
            null
        }
    }

    companion object {
        val Empty = ProviderAccounts(emptyMap())
    }
}

/** Id of the removed separate AssemblyAI Sync entry (merged into AssemblyAI in October 2026). */
const val LEGACY_ASSEMBLY_SYNC_ID = "assemblyai_sync"

/**
 * Model ids a provider has retired or announced to retire, per provider, with the successor the app
 * moves a stored choice to. Source: each provider's deprecation page, read 2026-11-06.
 */
internal val RETIRED_MODELS: Map<String, Map<String, String>> = mapOf(
    // universal-3-pro answers no request since 2026-09-02; Universal-3.5 Pro is deprecated (2026-11) for
    // AssemblyAI-STT-3.7. The Sync API keeps its model (an exact entry wins over the suffix rule), and the
    // replaced streaming models move to 3.7-Realtime.
    "assemblyai" to mapOf(
        "universal-3-pro" to "assemblyai-stt-3-7",
        "universal-3-5-pro" to "assemblyai-stt-3-7",
        "universal-3-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}" to "universal-3-5-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}",
        "universal-3-5-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}" to "universal-3-5-pro${ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX}",
        "universal-streaming-english" to "assemblyai-stt-3-7-realtime",
        "universal-streaming-multilingual" to "assemblyai-stt-3-7-realtime",
    ),
    // scribe_v1 is retired; v3 is the current model.
    "elevenlabs" to mapOf("scribe_v1" to "scribe_v3"),
    // v5 is removed on 2026-12-15; v6 (2026-11-03) takes the same requests.
    "soniox" to mapOf("stt-async-v5" to "stt-async-v6", "stt-rt-v5" to "stt-rt-v6"),
    // Deprecated in favour of 3.5 Flash-Lite.
    "gemini" to mapOf("gemini-3.1-flash-lite" to "gemini-3.5-flash-lite"),
    // The 2602 Voxtral models are deprecated since 2026-10-31 and switched off on 2027-04-30.
    "mistral" to mapOf(
        "voxtral-mini-latest" to "voxtral-mini-transcribe-3",
        "voxtral-mini-2602" to "voxtral-mini-transcribe-3",
        "voxtral-mini-transcribe-realtime-2602" to "voxtral-mini-transcribe-realtime-3",
        // The -3-0 names of Mistral's model table, which diktat used for a few days: the API answers
        // HTTP 400 "Invalid model" to them (diagnostics log 2026-12-01).
        "voxtral-mini-transcribe-3-0" to "voxtral-mini-transcribe-3",
        "voxtral-small-transcribe-3-0" to "voxtral-small-transcribe-3",
        "voxtral-mini-transcribe-realtime-3-0" to "voxtral-mini-transcribe-realtime-3",
        // Deprecated since 2026-10-31 with their -latest aliases.
        "mistral-medium-3-5" to "mistral-small-2603",
        "mistral-medium-latest" to "mistral-small-2603",
        "mistral-large-2512" to "mistral-large-4",
        "mistral-large-latest" to "mistral-large-4",
    ),
    // Switched off on 2027-02-26 (announced 2026-08-26); gpt-transcribe is OpenAI's named successor.
    "openai" to mapOf(
        "whisper-1" to "gpt-transcribe",
        "gpt-4o-transcribe" to "gpt-transcribe",
        "gpt-4o-mini-transcribe" to "gpt-transcribe",
        "gpt-4o-transcribe-diarize" to "gpt-transcribe",
    ),
    // Retired on OVHcloud AI Endpoints on 2026-11-04.
    "ovhcloud" to mapOf("Mistral-Small-3.2-24B-Instruct-2506" to "gpt-oss-20b"),
    "siliconflow" to mapOf(
        "deepseek-ai/DeepSeek-V3.1" to "deepseek-ai/DeepSeek-V3.1-Terminus",
        "TeleAI/TeleSpeechASR" to "TeleAI/TeleASR-V3.2",
    ),
)
