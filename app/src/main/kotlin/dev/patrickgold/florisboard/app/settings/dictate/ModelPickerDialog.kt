/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.dictate

import dev.patrickgold.florisboard.app.apptheme.LocalUnisono
import dev.patrickgold.florisboard.app.apptheme.Unisono
import dev.patrickgold.florisboard.app.main.UDialog
import dev.patrickgold.florisboard.app.main.UDivider
import dev.patrickgold.florisboard.app.main.UNavRow
import dev.patrickgold.florisboard.app.main.UTextField
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.dictate.provider.DictateApiException
import dev.patrickgold.florisboard.dictate.provider.ModelPrices
import dev.patrickgold.florisboard.dictate.provider.OpenAiCompatibleClient
import dev.patrickgold.florisboard.dictate.provider.ProviderPreset
import kotlinx.coroutines.launch
import org.florisboard.lib.compose.stringRes

/** Whether the picker is choosing a speech-to-text or a chat/rewording model. */
enum class ModelKind { TRANSCRIPTION, CHAT }

/**
 * A searchable model picker. Combines the provider's curated, known-good models (offline) with the
 * live `/models` catalog fetched on demand, filtered to the relevant [kind]. The current search text
 * doubles as a free-text override, so any model id can still be entered even if the provider doesn't
 * list it. Fetched ids are reported via [onModelsFetched] so the caller can cache them in the keyring.
 */
@Composable
fun ModelPickerDialog(
    kind: ModelKind,
    preset: ProviderPreset,
    apiKey: String,
    /** The account's own "Trust user certificates" (#383), as it stands in the editor. */
    trustUserCerts: Boolean,
    current: String,
    cachedModels: List<String>,
    cachedAudioModels: List<String>,
    cachedTranscriptionModels: List<String>,
    onModelsFetched: (ids: List<String>, audioIds: List<String>, sttIds: List<String>) -> Unit,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val prefs by FlorisPreferenceStore
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Live catalog fetched this session, merged on top of the curated/cached list.
    var fetched by remember { mutableStateOf(cachedModels) }
    // Ids the catalog flags as audio-input chat models (transcription-capable) regardless of name (#132).
    var audioModelIds by remember { mutableStateOf(cachedAudioModels) }
    // Ids the catalog flags as dedicated STT models (audio → transcription), surfaced by modality even
    // when the name doesn't match the heuristic (issue #157).
    var transcriptionModelIds by remember { mutableStateOf(cachedTranscriptionModels) }

    // Fetches the provider's full /models catalog and caches it via [onModelsFetched]. Shared by the
    // Refresh button and the auto-load below.
    val loadModels: suspend () -> Unit = {
        loading = true
        error = null
        try {
            val models = OpenAiCompatibleClient
                .from(
                    preset, apiKey,
                    baseUrlOverride = preset.baseUrl,
                    trustUserCerts = trustUserCerts,
                    timeoutSeconds = prefs.dictate.requestTimeout.get().toLong(),
                )
                .listModels()
            val ids = models.map { it.id }
            val audioIds = models.filter { it.acceptsAudioInput }.map { it.id }
            val sttIds = models.filter { it.isTranscriptionModel }.map { it.id }
            fetched = ids
            audioModelIds = audioIds
            transcriptionModelIds = sttIds
            onModelsFetched(ids, audioIds, sttIds)
        } catch (e: DictateApiException) {
            error = e.message
        } catch (e: Exception) {
            error = e.message
        } finally {
            loading = false
        }
    }

    // Auto-load the live catalog the first time the picker opens (no cached list yet). Without this the
    // dialog shows only the few curated ids — and nothing at all for providers that ship no curated list
    // (xAI, DeepSeek, …) until the user manually tapped Refresh (roadmap 11.13). Gated on a usable key
    // (or a keyless provider like Ollama) so we don't fire a guaranteed-401 request.
    // Also refetch (once) when we have a model list but no audio classification yet, so the 🎤 markers
    // and single-call gating have fresh modality info (issue #130/#132) without the user tapping Refresh.
    var autoLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!autoLoaded && (cachedModels.isEmpty() || audioModelIds.isEmpty()) &&
            preset.supportsDynamicModels && (apiKey.isNotBlank() || preset.apiKeyUrl == null)
        ) {
            autoLoaded = true
            loadModels()
        }
    }

    val curated = when (kind) {
        ModelKind.TRANSCRIPTION -> preset.curatedTranscriptionModels
        ModelKind.CHAT -> preset.curatedChatModels
    }
    val candidates = remember(curated, fetched, audioModelIds, transcriptionModelIds, query, current) {
        // Gemini transcribes via its multimodal chat models, so its live STT catalog is the chat catalog
        // rather than the keyword-filtered subset. Since #292 that is no longer the whole story: Google
        // also ships dedicated STT models (gemini-3.5-transcribe), which the chat filter throws out by
        // name. For Gemini's transcription list, accept either family.
        val liveKind = if (preset.id == "gemini") ModelKind.CHAT else kind
        val geminiStt = preset.id == "gemini" && kind == ModelKind.TRANSCRIPTION
        // For transcription, also include models the catalog flagged by MODALITY — both audio-input chat
        // models (#132) and dedicated STT models (#157) — so they surface even when the id doesn't match
        // the name heuristic (e.g. OpenRouter's mai-transcribe / parakeet / chirp).
        val audioForTranscription =
            if (kind == ModelKind.TRANSCRIPTION) audioModelIds + transcriptionModelIds else emptyList()
        // A provider's own speech models are never rewording models, whatever their names say
        // (AssemblyAI's universal-2 passes the name filter below).
        val speechIds = if (kind == ModelKind.CHAT) {
            (preset.curatedTranscriptionModels + preset.curatedRealtimeModels).map { it.lowercase() }.toSet()
        } else {
            emptySet()
        }
        val live = fetched.filter {
            (matchesKind(it, liveKind) || (geminiStt && matchesKind(it, ModelKind.TRANSCRIPTION))) &&
                it.lowercase() !in speechIds
        }
        pickerCandidates(preset, curated, audioForTranscription + live, current, query)
    }
    val showFreeText = query.isNotBlank() && candidates.none {
        it.equals(query.trim(), ignoreCase = true) || preset.modelLabel(it).equals(query.trim(), ignoreCase = true)
    }

    val c = LocalUnisono.current
    UDialog(
        title = stringRes(R.string.dictate__model_picker_title),
        doneLabel = stringRes(R.string.action__cancel),
        onDismiss = onDismiss,
    ) {
        UTextField(
            label = stringRes(R.string.dictate__model_picker_search),
            placeholder = "",
            value = query,
            onValueChange = { query = it },
        )
        val statusText = when {
            loading -> stringRes(R.string.dictate__model_picker_loading)
            error != null -> error!!
            else -> stringRes(R.string.dictate__model_picker_count, "count" to candidates.size)
        }
        Text(
            text = statusText,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
            style = Unisono.Label,
            color = c.textSecondary,
        )
        if (kind == ModelKind.CHAT) {
            Text(
                text = stringRes(R.string.dictate__model_picker_chat_price_hint),
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp),
                style = Unisono.Label,
                color = c.textSecondary,
            )
        }
        UNavRow(
            title = stringRes(R.string.dictate__model_picker_refresh),
            onClick = { if (!loading) scope.launch { loadModels() } },
        )
        UDivider()
        LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
            if (showFreeText) {
                item {
                    ModelRow(
                        label = stringRes(R.string.dictate__model_picker_use_custom, "model" to query.trim()),
                        selected = false,
                        onClick = { onPick(query.trim()); onDismiss() },
                    )
                }
            }
            items(candidates) { model ->
                ModelRow(
                    label = preset.modelLabel(model),
                    price = when (kind) {
                        ModelKind.TRANSCRIPTION -> ModelPrices.batchText(preset.id, model, baseUrl = preset.baseUrl)
                        ModelKind.CHAT -> ModelPrices.chatText(preset.id, model, baseUrl = preset.baseUrl)
                    },
                    selected = model.equals(current, ignoreCase = true),
                    onClick = { onPick(model); onDismiss() },
                )
            }
        }
    }
}

/**
 * The models the picker lists: [curated], the live [catalog] and the [current] choice, narrowed by [query] on id or
 * name. With [ProviderPreset.shortModelList] the catalog joins in only once something is searched for.
 */
internal fun pickerCandidates(
    preset: ProviderPreset,
    curated: List<String>,
    catalog: List<String>,
    current: String,
    query: String,
): List<String> {
    val search = query.trim()
    val offered = if (preset.shortModelList && search.isEmpty()) emptyList() else catalog
    return (curated + offered + current)
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .filter { it.contains(search, ignoreCase = true) || preset.modelLabel(it).contains(search, ignoreCase = true) }
}

@Composable
private fun ModelRow(label: String, selected: Boolean, onClick: () -> Unit, price: String? = null) {
    val c = LocalUnisono.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            modifier = Modifier.weight(1f, fill = false),
            style = if (selected) Unisono.BodyStrong else Unisono.Body,
            color = c.textPrimary,
        )
        // The price sits right behind the name, in the small mono type of the search field.
        if (price != null) {
            Text(
                text = price,
                modifier = Modifier.padding(start = 10.dp),
                style = Unisono.Mono,
                color = c.textSecondary,
            )
        }
        Spacer(Modifier.weight(1f))
        // No capability badge here any more. A 🎤 used to mark what the catalog called audio-capable, and it
        // was wrong often enough to send people away from models that work (#313). The modality data still
        // decides which ids *appear* in the transcription list, where being wrong only ever adds an entry.
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null, tint = c.textPrimary)
        }
    }
}

/**
 * Heuristic split of a raw catalog id into transcription vs. chat, since `/models` doesn't classify
 * them. Transcription ids contain a tell-tale token; everything else that isn't an embedding/TTS/image
 * model is treated as a chat model.
 */
private fun matchesKind(id: String, kind: ModelKind): Boolean {
    val l = id.lowercase()
    // Name fallback for STT models when modality metadata is missing; the modality classification (#157)
    // is the primary signal. Covers whisper / *-transcribe / mai-transcribe / ASR / Chirp / Parakeet / …
    val isStt = l.contains("whisper") || l.contains("transcribe") || l.contains("transcription") ||
        l.contains("stt") || l.contains("asr") || l.contains("voxtral") || l.contains("chirp") ||
        l.contains("parakeet") || l.contains("speech")
    return when (kind) {
        ModelKind.TRANSCRIPTION -> isStt
        ModelKind.CHAT -> !isStt &&
            !l.contains("embedding") && !l.contains("tts") && !l.contains("dall-e") &&
            !l.contains("image") && !l.contains("moderation") && !l.contains("rerank") &&
            // BAAI's embedding family, whose ids do not say "embedding" (Scaleway's bge-multilingual-gemma2).
            !l.contains("bge-") &&
            // An image generator and a safety classifier, both in OVHcloud's catalog: stable-diffusion-xl,
            // and Qwen3Guard, which answers with a verdict on the text rather than the text.
            !l.contains("diffusion") && !l.contains("guard") &&
            // OpenAI's realtime models answer only on v1/realtime: the page for gpt-realtime-mini lists Chat
            // Completions as "Not supported" (read 2026-09-30). Picked for rewording, every request is
            // refused (#416).
            !l.contains("realtime")
    }
}
