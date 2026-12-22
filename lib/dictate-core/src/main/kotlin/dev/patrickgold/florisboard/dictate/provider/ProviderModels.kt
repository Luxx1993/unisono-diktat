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

import java.io.File

/** What a provider can do. Most OpenAI-compatible endpoints do chat; only some do transcription. */
data class ProviderCapabilities(
    val chat: Boolean,
    val transcription: Boolean,
)

/** A selectable model, as offered by a provider (statically or via [LlmProvider.listModels]). */
data class ModelInfo(
    val id: String,
    val displayName: String = id,
    /**
     * Input modalities the model accepts (e.g. "text", "image", "audio"), when the provider's catalog
     * reports them (OpenRouter does, via `architecture.input_modalities`). Empty when unknown. A model
     * that accepts "audio" input is transcription-capable regardless of its name (issue #132).
     */
    val inputModalities: List<String> = emptyList(),
    /**
     * Output modalities the model produces, when reported. A dedicated speech-to-text model outputs
     * `transcription` (not `text`), which is how it's told apart from an audio-input chat model (#157).
     */
    val outputModalities: List<String> = emptyList(),
) {
    /**
     * True when the catalog says this model accepts audio input **as a chat model** (text output) → it
     * can transcribe via the single-call multimodal chat path (issue #130).
     */
    val acceptsAudioInput: Boolean get() = inputModalities.any { it.equals("audio", ignoreCase = true) }

    /**
     * True for a **dedicated** speech-to-text model (audio in → `transcription` out, e.g. OpenRouter's
     * MAI-Transcribe / Whisper / Parakeet). Served via the transcription endpoint, not the chat-audio
     * path — so it belongs in the transcription picker but must stay out of [acceptsAudioInput] (#157).
     */
    val isTranscriptionModel: Boolean
        get() = outputModalities.any { it.equals("transcription", ignoreCase = true) }
}

enum class ChatRole(val wire: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
}

data class ChatMessage(
    val role: ChatRole,
    val content: String,
)

data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    val temperature: Double? = null,
    val maxTokens: Int? = null,
    /**
     * OpenAI-compatible `reasoning_effort` (e.g. `minimal`/`low`/`medium`/`high`) for reasoning models
     * (issue #141). Null omits the field entirely — the provider default is used and non-reasoning models
     * are unaffected.
     */
    val reasoningEffort: String? = null,
) {
    companion object {
        /** Convenience for the common single-user-message rewording case. */
        fun ofUser(model: String, prompt: String, reasoningEffort: String? = null) =
            ChatRequest(model, listOf(ChatMessage(ChatRole.USER, prompt)), reasoningEffort = reasoningEffort)
    }
}

data class TokenUsage(
    val promptTokens: Long,
    val completionTokens: Long,
)

data class ChatResult(
    val text: String,
    val usage: TokenUsage?,
)

data class TranscriptionRequest(
    val audioFile: File,
    val model: String,
    /** ISO language code, or null / "detect" for auto-detection. */
    val language: String? = null,
    /**
     * The languages the recording may contain, for models whose language field takes a list
     * (OpenAI's gpt-transcribe generation). Only ever set when [language] is auto-detect: it turns
     * free detection into detection among the user's own dictation languages (issue #99). Ignored by
     * every model that hints a single language.
     */
    val expectedLanguages: List<String> = emptyList(),
    /** Optional style/punctuation prompt to bias recognition. */
    val prompt: String? = null,
    /**
     * Called while the audio is going out, with the bytes sent and the total (issue #337).
     *
     * Only the file-import screen sets one: it is the single place with room to show a percentage and
     * files big enough to need it. Left null everywhere else — a dictation is short and its wait is the
     * model thinking, not the upload — so the wrapping in [ProgressRequestBody] never happens there.
     */
    val onUpload: ((sent: Long, total: Long) -> Unit)? = null,
    /**
     * Ask for speakers and timestamps as well as the text, where the provider has them.
     *
     * Only the file-import screen sets it, for the same reason as [onUpload]: a recording of a
     * meeting is where "who said what, when" is the point, while a dictation has one speaker and goes
     * into a text field that has no use for either. Providers without diarization ignore it — see
     * [supportsSpeakerSegments] for which ones answer it.
     */
    val diarize: Boolean = false,
    /**
     * Names and terms the recording is likely to contain, spelled the way they should come out.
     *
     * Sent in the provider's own keyterm field where it has one ([keytermSupport] says which), within
     * that provider's documented limits — see [Keyterms]. Providers without such a field get the same
     * words through [prompt], which the caller fills; this list is the exact form of them. A provider
     * that refuses the list (HTTP 400/422) is asked once more without it, so a term can never cost the
     * transcript.
     */
    val keyterms: List<String> = emptyList(),
)

/** How a provider takes the keyterm list: its own field, inside the free-text prompt, or not at all. */
enum class KeytermSupport { NATIVE, PROMPT, NONE }

/**
 * How a transcription over [api] with [model] at [baseUrl] uses [TranscriptionRequest.keyterms].
 *
 * Read against each provider's docs on 2026-12-10: ElevenLabs `keyterms` (Scribe v2 and later),
 * AssemblyAI `keyterms_prompt` (async and Sync), Deepgram `keyterm` (Nova-3, Flux) and `keywords`
 * (older models), Mistral `context_bias`, Gladia `custom_vocabulary`, Soniox `context.terms`, Azure
 * `phraseList`, xAI `keyterm` and Gemini's transcribe models `customVocabulary`. OpenAI-style servers
 * read a `prompt`; the on-device engine takes nothing.
 */
fun keytermSupport(api: TranscriptionApi, baseUrl: String, model: String): KeytermSupport = when (api) {
    TranscriptionApi.ELEVENLABS_MULTIPART ->
        if (model.lowercase().startsWith("scribe_v1")) KeytermSupport.NONE else KeytermSupport.NATIVE
    TranscriptionApi.ASSEMBLYAI_ASYNC, TranscriptionApi.DEEPGRAM, TranscriptionApi.GLADIA_ASYNC,
    TranscriptionApi.SONIOX_ASYNC, TranscriptionApi.AZURE_FAST_TRANSCRIPTION, TranscriptionApi.XAI_STT,
    -> KeytermSupport.NATIVE
    TranscriptionApi.OPENAI_MULTIPART ->
        if (isMistralVoxtral(baseUrl, model)) KeytermSupport.NATIVE else KeytermSupport.PROMPT
    TranscriptionApi.GEMINI_GENERATE_CONTENT ->
        if (ProviderRegistry.isGeminiTranscribeModel(model)) KeytermSupport.NATIVE else KeytermSupport.PROMPT
    TranscriptionApi.OPENROUTER_MULTIPART -> KeytermSupport.PROMPT
    TranscriptionApi.LOCAL_ONDEVICE -> KeytermSupport.NONE
}

data class TranscriptionResult(
    val text: String,
    /**
     * The transcript as timed paragraphs with speaker ids, when [TranscriptionRequest.diarize] asked
     * for them and the provider sent them; empty otherwise, and then [text] is all there is.
     */
    val segments: List<TranscriptSegment> = emptyList(),
)

/**
 * Whether a transcription over [api] with [model] at [baseUrl] can come back with speakers and
 * timestamps when asked ([TranscriptionRequest.diarize]).
 *
 * Only the providers whose answer has been read against their own docs (December 2026):
 * ElevenLabs (words with `speaker_id`), AssemblyAI's async API (`utterances`), Mistral's own Voxtral
 * endpoint (`segments` with `speaker_id`) and Deepgram (`utterances`). AssemblyAI's Sync API has no
 * diarization; Gladia has it, but its result shape is not verified yet, so it is not claimed.
 */
/**
 * The model a shared file goes out with. The same as dictation, except that AssemblyAI's Sync choice
 * (`…-sync`) becomes the same model over the async API: the Sync API takes 20 minutes at most and has
 * no speakers, and a file is where both matter, while the one-request speed it buys matters to a
 * dictation, not to a recording that takes minutes to transcribe anyway.
 *
 * Mistral's own endpoint gets Voxtral Small 3.1 for every file, whatever Voxtral model dictation uses,
 * in the region chosen with that model.
 */
fun fileTranscriptionModel(api: TranscriptionApi, model: String, baseUrl: String = ""): String = when {
    api == TranscriptionApi.ASSEMBLYAI_ASYNC -> model.removeSuffix(ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX)
    api == TranscriptionApi.OPENAI_MULTIPART && isMistralVoxtral(baseUrl, model) ->
        if (model.endsWith(MISTRAL_GLOBAL_SUFFIX)) MISTRAL_FILE_MODEL + MISTRAL_GLOBAL_SUFFIX else MISTRAL_FILE_MODEL
    else -> model
}

fun supportsSpeakerSegments(api: TranscriptionApi, baseUrl: String, model: String): Boolean = when (api) {
    TranscriptionApi.ELEVENLABS_MULTIPART, TranscriptionApi.DEEPGRAM -> true
    TranscriptionApi.ASSEMBLYAI_ASYNC -> !model.endsWith(ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX)
    TranscriptionApi.OPENAI_MULTIPART -> isMistralVoxtral(baseUrl, model)
    else -> false
}
