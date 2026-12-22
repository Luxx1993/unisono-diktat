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

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import java.net.Proxy
import java.security.KeyStore
import java.time.Duration
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * A single client implementation that talks to any OpenAI Chat Completions / Audio Transcriptions
 * compatible endpoint. This one class covers OpenAI, Groq, OpenRouter, Together, DeepInfra, Mistral,
 * xAI, DeepSeek, local Ollama and arbitrary custom servers – they only differ by base URL, key and
 * a few headers (see [ProviderRegistry] and [ProviderConfig]). The dedicated speech-to-text services
 * whose upload is shaped differently — Soniox, ElevenLabs, Deepgram, AssemblyAI, Azure, xAI's `stt` —
 * each have a function of their own below, picked by [TranscriptionApi].
 *
 * Google Gemini is also handled here: chat/rewording goes through its OpenAI-compatible layer
 * unchanged, while transcription uses the native generateContent endpoint (see
 * [transcribeGeminiGenerateContent]). Providers with a genuinely different chat API (e.g. Anthropic
 * native) would still need their own [LlmProvider] implementation; until then they are reachable via
 * OpenRouter.
 */
class OpenAiCompatibleClient(
    private val config: ProviderConfig,
) : LlmProvider, TranscriptionProvider {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val client: OkHttpClient by lazy {
        sharedClientFor(
            HttpClientKey(
                timeoutSeconds = config.timeoutSeconds,
                callTimeoutSeconds = config.callTimeoutSeconds,
                proxy = config.proxy,
                trustUserCerts = config.trustUserCerts,
            )
        ) { buildClient() }
    }

    /** This client at Mistral's worldwide endpoint when [model] asks for it by its suffix, else null. */
    private fun globalClientFor(model: String): OpenAiCompatibleClient? =
        if (model.endsWith(MISTRAL_GLOBAL_SUFFIX) && isMistralHost(config.normalizedBaseUrl)) {
            OpenAiCompatibleClient(config.copy(baseUrl = mistralGlobalUrl(config.baseUrl)))
        } else {
            null
        }

    override suspend fun complete(request: ChatRequest): ChatResult {
        globalClientFor(request.model)?.let {
            return it.complete(request.copy(model = request.model.removeSuffix(MISTRAL_GLOBAL_SUFFIX)))
        }
        // Send straight away what an earlier refusal from this endpoint and model taught us to send instead,
        // so we don't waste a doubled request on every rewording (#184/#186).
        val effective = request.copy(reasoningEffort = acceptedEffort(request.model, request.reasoningEffort))
        // What the answer below was actually asked with, which the empty-answer retry has to judge by.
        var sent = effective.reasoningEffort
        val first = try {
            completeOnce(effective)
        } catch (e: DictateApiException) {
            // Many models/endpoints reject `reasoning_effort`: it's an unknown option (#184), an
            // unsupported value such as "minimal" on Ollama (#186), or the model "does not support
            // thinking" (#186). Rather than hard-fail the rewording, remember it and retry once with what
            // the provider said it takes, or without the field when it said nothing.
            val rejected = effective.reasoningEffort
            if (rejected != null && isReasoningEffortRejected(e)) {
                sent = rememberRejection(effective.model, rejected, e)
                completeOnce(effective.copy(reasoningEffort = sent))
            } else {
                throw e
            }
        }
        return when (first) {
            is Completion.Answer -> first.result
            // A 200 with nothing usable in it. When the model spent its whole answer thinking there is
            // exactly one remedy on this side of the wire, and it is the one Dictate Cloud applies to
            // itself: ask again with the thinking turned down. Once, and only while there is something
            // left to turn down — an answer that came back empty at "low" will not come back fuller at
            // "low" (issue #304).
            is Completion.Empty -> {
                val floor = acceptedEffort(effective.model, THINKING_FLOOR)
                if (first.thoughtOnly && canLowerThinking(sent) && floor != null) {
                    // Deliberately not runCatching: that also catches the CancellationException the stop
                    // button throws (#192), turning a cancelled dictation into a failed one.
                    val second = try {
                        completeOnce(effective.copy(reasoningEffort = floor))
                    } catch (e: DictateApiException) {
                        if (isReasoningEffortRejected(e)) rememberRejection(effective.model, floor, e)
                        null
                    }
                    if (second is Completion.Answer) return second.result
                }
                // Either way the caller hears about the *first* answer: that is the one that describes
                // what actually went wrong, while a rejected retry is noise about a field we added.
                throw DictateApiException(DictateApiException.Kind.UNKNOWN, first.message)
            }
        }
    }

    /**
     * Whether asking again with less thinking could change anything.
     *
     * Null means the field was omitted and the provider applied its own default — which, for a model that
     * has just answered with nothing but thoughts, is demonstrably not "no thinking", so that case is worth
     * a second try. Anything already at the floor is not.
     */
    private fun canLowerThinking(current: String?): Boolean =
        current == null || current.trim().lowercase() !in THINKING_AT_FLOOR

    /** What one call came back with: an answer, or a 200 with nothing usable in it (issue #304). */
    private sealed interface Completion {
        data class Answer(val result: ChatResult) : Completion

        /**
         * [message] is what the user will be told; [thoughtOnly] says the emptiness came from the model
         * thinking its answer away rather than from the provider reporting a failure inside a 200 — the
         * one distinction that decides whether asking again is worth anything.
         */
        data class Empty(val message: String, val thoughtOnly: Boolean) : Completion
    }

    private fun effortKey(model: String, effort: String) =
        "${config.normalizedBaseUrl}|$model|${effort.trim().lowercase()}"

    /**
     * What to send for [effort] with [model]: the value itself, or whatever an earlier refusal of it by
     * this endpoint put in its place — another value, or null for no field at all.
     */
    private fun acceptedEffort(model: String, effort: String?): String? {
        effort ?: return null
        val key = effortKey(model, effort)
        return if (reasoningEffortSubstitutes.containsKey(key)) reasoningEffortSubstitutes[key] else effort
    }

    /** Records what replaces [rejected] from now on (see [nearestSupportedEffort]) and returns it. */
    private fun rememberRejection(model: String, rejected: String, e: DictateApiException): String? {
        val substitute = nearestSupportedEffort(rejected, e.message)
        reasoningEffortSubstitutes[effortKey(model, rejected)] = substitute
        return substitute
    }

    /** True when [e] looks like the provider rejecting the `reasoning_effort` field or its value. */
    private fun isReasoningEffortRejected(e: DictateApiException): Boolean {
        val m = (e.message ?: return false).lowercase()
        return "reasoning_effort" in m ||
            "reasoning value" in m ||
            "reasoning effort" in m ||
            ("does not support" in m && ("thinking" in m || "reasoning" in m))
    }

    /**
     * The LLM Gateway's catalog (`GET v1/models`, public), as chat models for this account's region: only those
     * served there, not retired, and not solely on a provider the account has to switch on first (Data Controls).
     * The catalog's prices are handed to [ModelPrices] so the picker shows them too.
     */
    private suspend fun assemblyGatewayModels(): List<ModelInfo> {
        val request = Request.Builder().url(chatBaseUrl + "models").get().build()
        val root = json.parseToJsonElement(executeForBody(request, maxRetries = 1)) as? JsonObject ?: return emptyList()
        val region = if (chatBaseUrl.contains(".eu.")) "eu" else "us"
        val models = (root["data"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        return models.mapNotNull { m ->
            val id = (m["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val retired = (m["retirement_date"] as? JsonPrimitive)?.contentOrNull?.let { it != "0" && it != "null" } ?: false
            val regions = (m["available_regions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            val providers = (m["providers"] as? JsonArray)
                ?.mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull }.orEmpty()
            if (retired || (regions != null && region !in regions)) return@mapNotNull null
            if (providers.isNotEmpty() && providers.all { it in ASSEMBLY_GATEWAY_OPT_IN_PROVIDERS }) return@mapNotNull null
            val pricing = m["pricing"] as? JsonObject
            val global = pricing?.get("global") as? JsonObject
            val usdIn = (global?.get("prompt") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
            val usdOut = (global?.get("completions") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
            // A request to the regional address stays in the region and pays its surcharge (0.1 = +10 %).
            val surcharge = 1.0 + ((pricing?.get("regional_increase_percent") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull() ?: 0.0)
            if (usdIn != null && usdOut != null) {
                ModelPrices.rememberLiveChatPrice(config.providerId ?: "assemblyai", id, usdIn * surcharge, usdOut * surcharge)
            }
            ModelInfo(id)
        }
    }

    /**
     * Hands the text-model prices a catalog carries to [ModelPrices], so the picker shows today's price rather
     * than the table's. Three shapes are known, all in dollars: OpenRouter's `pricing.prompt`/`completion` per
     * token, Together's `pricing.input`/`output` per million tokens, DeepInfra's `metadata.pricing.input_tokens`/
     * `output_tokens` per million. Only text models count — a speech model's per-second price in the same fields
     * would read as a token price — and a catalog with none of these leaves the table alone.
     */
    private fun rememberCatalogPrices(body: String) {
        val providerId = config.providerId ?: return
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return
        fun num(o: JsonObject?, name: String) = (o?.get(name) as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()
        (root["data"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.forEach { m ->
            val id = (m["id"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
            val outputs = ((m["architecture"] as? JsonObject)?.get("output_modalities") as? JsonArray)
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            if (outputs != null && "text" !in outputs) return@forEach
            val pricing = m["pricing"] as? JsonObject
            val meta = (m["metadata"] as? JsonObject)?.get("pricing") as? JsonObject
            val perMillion: Pair<Double, Double>? = when {
                num(pricing, "prompt") != null && num(pricing, "completion") != null ->
                    num(pricing, "prompt")!! * 1_000_000 to num(pricing, "completion")!! * 1_000_000
                num(pricing, "input") != null && num(pricing, "output") != null ->
                    num(pricing, "input")!! to num(pricing, "output")!!
                num(meta, "input_tokens") != null && num(meta, "output_tokens") != null ->
                    num(meta, "input_tokens")!! to num(meta, "output_tokens")!!
                else -> null
            }
            // Negative is OpenRouter's "varies" marker (its auto router); nothing to show for it.
            if (perMillion != null && perMillion.first >= 0 && perMillion.second >= 0) {
                ModelPrices.rememberLiveChatPrice(providerId, id, perMillion.first, perMillion.second)
            }
        }
    }

    /** True where chat goes to AssemblyAI's LLM Gateway rather than to [ProviderConfig.baseUrl] itself. */
    private val chatViaAssemblyGateway: Boolean
        get() = config.transcriptionApi == TranscriptionApi.ASSEMBLYAI_ASYNC

    /** Where `chat/completions` lives: the base URL, or for AssemblyAI the LLM Gateway of the same region. */
    private val chatBaseUrl: String
        get() = if (chatViaAssemblyGateway) {
            ProviderRegistry.assemblyLlmGatewayBaseUrl(config.normalizedBaseUrl)
        } else {
            config.normalizedBaseUrl
        }

    /** Headers for a chat call: Bearer everywhere, AssemblyAI's raw key for its gateway, as its docs show. */
    private fun chatHeaders(): Headers = if (chatViaAssemblyGateway) {
        Headers.Builder().add("Authorization", config.apiKey).build()
    } else {
        authHeaders()
    }

    /**
     * Set when the gateway refused the full request as an invalid body and the plain one went through
     * (see [completeOnce]); null otherwise. For the provider test, which shows what was refused.
     */
    @Volatile
    var lastRecoveredError: String? = null
        private set

    private suspend fun completeOnce(request: ChatRequest): Completion {
        if (!chatViaAssemblyGateway) return completeOnceWith(request, plain = false)
        lastRecoveredError = null
        return try {
            completeOnceWith(request, plain = false)
        } catch (e: DictateApiException) {
            // A free AssemblyAI account may transcribe but not use the gateway's models (confirmed by the
            // user, 2026-11-29): no request shape changes that, so say what to do instead of retrying.
            if (e.message?.contains(ASSEMBLY_GATEWAY_NO_ACCESS, ignoreCase = true) == true) {
                throw DictateApiException(
                    DictateApiException.Kind.QUOTA_EXCEEDED,
                    "AssemblyAI: Die Text-Modelle (LLM Gateway) gibt es nur mit bezahltem Konto. Zum Aufräumen " +
                        "einen anderen Anbieter wählen oder das AssemblyAI-Konto aufladen. (${e.message})",
                    e,
                    httpStatus = e.httpStatus,
                )
            }
            // AssemblyAI's gateway answers "invalid request body" when it rejects one of the optional
            // fields (fallbacks, reasoning_effort, a max_tokens above what it allows). A cleanup must not
            // fail over an extra, so the request goes again as the documented minimum: model and messages.
            if (e.httpStatus != 400 || e.message?.contains("invalid request body", ignoreCase = true) != true) throw e
            completeOnceWith(request, plain = true).also { lastRecoveredError = e.message }
        }
    }

    private suspend fun completeOnceWith(request: ChatRequest, plain: Boolean): Completion {
        val dto = ChatCompletionRequestDto(
            model = request.model,
            messages = request.messages.map { MessageDto(it.role.wire, it.content) },
            temperature = request.temperature,
            // The gateway caps an answer at 1000 tokens unless told otherwise, which cuts off a long
            // dictation mid-sentence; the other providers answer up to the model's own limit.
            maxTokens = request.maxTokens
                ?: if (chatViaAssemblyGateway) (if (plain) ASSEMBLY_GATEWAY_PLAIN_MAX_TOKENS else ASSEMBLY_GATEWAY_MAX_TOKENS) else null,
            reasoningEffort = request.reasoningEffort.takeUnless { plain },
            // The gateway retries on this model by itself when the chosen one fails; never the model onto itself.
            fallbacks = config.chatFallbackModel
                ?.takeIf { chatViaAssemblyGateway && !plain && it != request.model }
                ?.let { listOf(FallbackDto(it)) },
        )
        val payload = json.encodeToString(ChatCompletionRequestDto.serializer(), dto)
        val httpRequest = Request.Builder()
            .url(chatBaseUrl + "chat/completions")
            .headers(chatHeaders())
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val body = executeForBody(httpRequest)
        val response = decode(ChatCompletionResponseDto.serializer(), body)
        val choice = response.choices.firstOrNull()
        val text = choice?.message?.text.orEmpty()
        // No text is never an answer here — this endpoint only ever runs a rewording, and "" is not one.
        // Two ways to arrive: some OpenAI-compatible gateways (notably OpenRouter) report errors as HTTP
        // 200 with an empty `choices` array and an `{ "error": { ... } }` envelope; and a reasoning model
        // can answer with a choice whose `content` is empty because the thinking used up the whole output
        // budget. That second case used to return "" quietly — which in the auto-apply chain *replaced the
        // dictation with nothing* (#284). Which of the two happened decides whether asking again is worth
        // anything, so it is answered here rather than left for the caller to read out of a message (#304).
        if (text.isBlank()) {
            val reason = choice?.finishReason?.let { " (finish_reason=$it)" }.orEmpty()
            val providerMessage = extractErrorMessage(body)
            // A provider naming an error outranks everything else: then the emptiness is the symptom and
            // that is the cause, and no amount of less thinking will fix it.
            val thoughtOnly = providerMessage == null &&
                (choice?.message?.thought == true || choice?.finishReason.equals("length", ignoreCase = true))
            val message = providerMessage ?: when {
                thoughtOnly -> "The model answered with reasoning only and no text$reason"
                else -> "Empty response from provider$reason"
            }
            return Completion.Empty(message, thoughtOnly)
        }
        val usage = response.usage?.let { TokenUsage(it.promptTokens, it.completionTokens) }
        return Completion.Answer(ChatResult(text, usage))
    }

    /**
     * Transcribes [request]. [onRetry] is invoked with the (1-based) attempt number each time a
     * transient failure triggers a retry, so the UI can surface a "retrying…" indicator. Dispatches to
     * the right wire format for the configured provider (see [TranscriptionApi]).
     */
    suspend fun transcribe(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult = globalClientFor(request.model)
        ?.transcribe(request.copy(model = request.model.removeSuffix(MISTRAL_GLOBAL_SUFFIX)), onRetry)
        ?: transcribeHere(request, onRetry)

    private suspend fun transcribeHere(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult = when {
        // Single-call multimodal (issue #130): route audio through chat/completions with input_audio,
        // overriding the dedicated STT endpoint, so one request transcribes and formats together.
        config.useChatAudio -> transcribeViaChatAudio(request, onRetry)
        else -> try {
            transcribeByApi(request, onRetry)
        } catch (e: DictateApiException) {
            // Keyterms are a hint, never the price of the transcript: a provider that refuses the list
            // itself (a term it will not take, a model without the field) is asked once more without it.
            val sentNatively = request.keyterms.isNotEmpty() &&
                keytermSupport(config.transcriptionApi, config.normalizedBaseUrl, request.model) == KeytermSupport.NATIVE
            if (!sentNatively || e.httpStatus !in KEYTERM_REFUSED_STATUSES ||
                e.kind == DictateApiException.Kind.MODEL_NOT_IN_REGION
            ) {
                throw e
            }
            transcribeByApi(request.copy(keyterms = emptyList()), onRetry)
        }
    }

    /**
     * The explicit keyterms, then the terms a style prompt carries, each once — for the providers that
     * have always read their vocabulary out of the prompt (Azure, Google's transcribe models, xAI).
     */
    private fun biasTerms(request: TranscriptionRequest): List<String>? =
        Keyterms.clean(request.keyterms + vocabularyFromPrompt(request.prompt).orEmpty()).take(100).ifEmpty { null }

    private suspend fun transcribeByApi(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult = when (config.transcriptionApi) {
        TranscriptionApi.OPENAI_MULTIPART -> transcribeMultipart(request, onRetry)
        TranscriptionApi.OPENROUTER_MULTIPART -> transcribeOpenRouterMultipart(request, onRetry)
        TranscriptionApi.SONIOX_ASYNC -> transcribeSonioxAsync(request, onRetry)
        TranscriptionApi.GEMINI_GENERATE_CONTENT -> transcribeGeminiGenerateContent(request, onRetry)
        TranscriptionApi.ELEVENLABS_MULTIPART -> transcribeElevenLabs(request, onRetry)
        TranscriptionApi.DEEPGRAM -> transcribeDeepgram(request, onRetry)
        // One AssemblyAI entry, two ways in: a model with the sync suffix goes over the Sync API.
        TranscriptionApi.ASSEMBLYAI_ASYNC ->
            if (request.model.endsWith(ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX)) transcribeAssemblySync(request, onRetry)
            else transcribeAssemblyAi(request, onRetry)
        TranscriptionApi.GLADIA_ASYNC -> transcribeGladia(request, onRetry)
        TranscriptionApi.AZURE_FAST_TRANSCRIPTION -> transcribeAzure(request, onRetry)
        TranscriptionApi.XAI_STT -> transcribeXai(request, onRetry)
        // On-device transcription never uses this HTTP client; the dictation flow routes local providers
        // to LocalTranscriptionProvider before one is ever constructed.
        TranscriptionApi.LOCAL_ONDEVICE -> error("LOCAL_ONDEVICE is handled by LocalTranscriptionProvider")
    }

    override suspend fun transcribe(request: TranscriptionRequest): TranscriptionResult =
        transcribe(request, onRetry = {})

    /**
     * The audio itself as a request body, counting its bytes on the way out when the caller asked for
     * that ([TranscriptionRequest.onUpload], issue #337).
     *
     * Every format that streams the file itself goes through here. The four that inline it as base64
     * (chat-audio, OpenRouter's JSON fallback, both Gemini routes) wrap their JSON body with
     * [withUploadProgress] instead — the count is then of the encoded payload, which is what actually
     * travels. Where nobody is listening it is the plain body it always was.
     */
    private fun TranscriptionRequest.audioBody(): RequestBody =
        audioFile.asRequestBody(guessAudioMediaType(audioFile)).withUploadProgress(onUpload)

    /** [this] reporting its progress to [onUpload], or [this] untouched when there is nobody to tell. */
    private fun RequestBody.withUploadProgress(
        onUpload: ((sent: Long, total: Long) -> Unit)?,
    ): RequestBody = if (onUpload == null) this else ProgressRequestBody(this, onUpload)

    /** OpenAI-style `multipart/form-data` upload (OpenAI, Groq, Mistral, most custom servers). */
    private suspend fun transcribeMultipart(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val httpRequest = buildMultipartTranscriptionRequest(request)
        val body = executeForBody(httpRequest, onRetry = onRetry)
        val response = decode(TranscriptionResponseDto.serializer(), body)
        val segments = if (request.diarize && isMistralVoxtral(config.normalizedBaseUrl, request.model)) {
            // Extras on top of a transcript that is already safe: an answer that cannot be read as
            // segments still gives its text.
            runCatching { decode(MistralSegmentsDto.serializer(), body).segments }.getOrDefault(emptyList())
                .mapNotNull { s ->
                    val start = s.start ?: return@mapNotNull null
                    TranscriptSegment(start, s.end ?: start, s.speakerId, s.text)
                }
                .let { TranscriptSegments.merge(it) }
        } else {
            emptyList()
        }
        return TranscriptionResult(response.text.trim(), segments)
    }

    /** Builds the standard streaming multipart request shared by OpenAI-style STT endpoints. */
    private fun buildMultipartTranscriptionRequest(
        request: TranscriptionRequest,
        temperature: Double? = null,
    ): Request {
        val fileBody = request.audioBody()
        val mistral = isMistralVoxtral(config.normalizedBaseUrl, request.model)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            // The name, not the part's content type, is what these endpoints read — see
            // [audioUploadNameOf], which carries the measurement that proves it.
            .addFormDataPart("file", audioUploadNameOf(request.audioFile), fileBody)
            .addFormDataPart("model", request.model)
            .apply {
                // Mistral's `audio/transcriptions` documents only model, file, language, diarize,
                // context_bias, timestamp_granularities, temperature and stream (checked 2026-11-06):
                // no `response_format` and no `prompt`. JSON is its only answer anyway, and the
                // language is a bare two-letter code.
                if (!mistral) addFormDataPart("response_format", "json")
                val lang = request.language?.takeIf { it.isNotEmpty() && it != "detect" }
                    ?.let { if (mistral) it.substringBefore('-').lowercase() else it }
                if (usesLanguagesField(request.model)) {
                    // gpt-transcribe replaced the singular `language` with `languages`, "a list of
                    // expected input languages when the recording may contain more than one language".
                    // A list in multipart is the repeated bracket form the docs use (`-F 'languages[]=en'
                    // -F 'languages[]=fr'`). Measured against the live endpoint on 2026-08-28: an invalid
                    // code comes back 400 under `language`, `languages` and `languages[]` alike, so the
                    // spelling was never what decided whether a language applied — but every entry of the
                    // bracket list is validated, which is the proof that several languages actually
                    // arrive rather than only the first.
                    // A pinned language is that one language; auto-detect passes the languages the user
                    // actually dictates in, which is what makes a four-language setup work at all (#99).
                    languageHintsOf(request.language, request.expectedLanguages)
                        .forEach { addFormDataPart("languages[]", it) }
                } else if (lang != null) {
                    // Every older model hints a single language, and the docs are explicit that the two
                    // fields must never be sent together.
                    addFormDataPart("language", lang)
                }
                if (!mistral && !request.prompt.isNullOrEmpty()) addFormDataPart("prompt", request.prompt)
                if (temperature != null) addFormDataPart("temperature", temperature.toString())
                // Mistral's diarization only comes with segment timestamps, and asking for it without
                // them is refused. Each segment then carries `speaker_id` and its start and end in
                // seconds. Should the endpoint refuse the pair anyway, the import asks again without
                // (ImportTranscriber), so speakers can cost a retry but never the transcript.
                if (mistral && request.diarize) {
                    addFormDataPart("diarize", "true")
                    addFormDataPart("timestamp_granularities", "segment")
                }
                // Mistral's vocabulary field, one repeated part per phrase as in its own form example.
                if (mistral) Keyterms.forMistral(request.keyterms).forEach { addFormDataPart("context_bias", it) }
            }
            .build()
        return Request.Builder()
            .url(config.normalizedBaseUrl + "audio/transcriptions")
            .headers(authHeaders())
            .post(multipart)
            .build()
    }

    /**
     * OpenRouter supports both OpenAI-compatible multipart and base64-in-JSON. Multipart is the fast path
     * because it streams the file directly: no 4/3 expansion, no complete encoded copy in memory, and no
     * giant JSON string before the request can start. If the server explicitly rejects that wire format,
     * retry once with the JSON schema.
     */
    private suspend fun transcribeOpenRouterMultipart(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val label = "OpenRouter STT model=${sanitizeForLog(request.model)} " +
            "audioBytes=${request.audioFile.length()} wire=multipart"
        val httpRequest = buildMultipartTranscriptionRequest(
            request,
            temperature = OPENROUTER_TRANSCRIPTION_TEMPERATURE,
        )
            .newBuilder()
            .tag(HttpCallDiagnostics::class.java, HttpCallDiagnostics(label))
            .build()
        // This is a non-idempotent, billable POST. OkHttp already retries failures that are known to be
        // safe at the connection layer; replaying after an ambiguous timeout can create duplicate jobs
        // and charges. Surface the failure so the user can explicitly resend instead.
        val body = try {
            executeForBody(
                request = httpRequest,
                maxRetries = OPENROUTER_TRANSCRIPTION_MAX_RETRIES,
                onRetry = onRetry,
                diagnosticLabel = label,
            )
        } catch (e: DictateApiException) {
            if (!shouldFallbackFromOpenRouterMultipart(e)) throw e
            DictateHttpLog.warn("$label rejected status=${e.httpStatus}; fallingBack=json")
            executeForBody(
                request = buildOpenRouterJsonRequest(request),
                maxRetries = OPENROUTER_TRANSCRIPTION_MAX_RETRIES,
                onRetry = onRetry,
                diagnosticLabel = label.replace("wire=multipart", "wire=json-fallback"),
            )
        }
        val response = decode(TranscriptionResponseDto.serializer(), body)
        return TranscriptionResult(response.text.trim())
    }

    /** OpenRouter's published transcription schema, retained as a compatibility fallback. */
    private suspend fun buildOpenRouterJsonRequest(request: TranscriptionRequest): Request {
        val base64 = withContext(Dispatchers.IO) { base64EncodeFile(request.audioFile) }
        val dto = TranscriptionJsonRequestDto(
            model = request.model,
            inputAudio = InputAudioDto(data = base64, format = guessAudioFormat(request.audioFile)),
            language = request.language?.takeIf { it.isNotEmpty() && it != "detect" },
            temperature = OPENROUTER_TRANSCRIPTION_TEMPERATURE,
        )
        val payload = json.encodeToString(TranscriptionJsonRequestDto.serializer(), dto)
        val fallbackLabel = "OpenRouter STT model=${sanitizeForLog(request.model)} " +
            "audioBytes=${request.audioFile.length()} wire=json-fallback"
        return Request.Builder()
            .url(config.normalizedBaseUrl + "audio/transcriptions")
            .headers(authHeaders())
            .post(payload.toRequestBody(JSON_MEDIA_TYPE).withUploadProgress(request.onUpload))
            .tag(HttpCallDiagnostics::class.java, HttpCallDiagnostics(fallbackLabel))
            .build()
    }

    private fun shouldFallbackFromOpenRouterMultipart(error: DictateApiException): Boolean {
        if (error.httpStatus == 415) return true
        if (error.httpStatus != 400 && error.httpStatus != 422) return false
        val detail = error.message.orEmpty().lowercase()
        return listOf("multipart", "content-type", "content type", "input_audio", "json", "request body")
            .any(detail::contains)
    }

    /**
     * Single-call multimodal transcription (issue #130): sends the audio as an `input_audio` content part
     * to `chat/completions` of a multimodal model (e.g. Gemini Flash) together with a text instruction, so
     * the model transcribes (and formats, per the instruction) in one request. The instruction comes from
     * [TranscriptionRequest.prompt] (the caller builds it: style + formatting); a sane default is prepended.
     * Returns the model's text output. Reuses the chat error-envelope handling from [complete].
     */
    private suspend fun transcribeViaChatAudio(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val base64 = withContext(Dispatchers.IO) {
            base64EncodeFile(request.audioFile)
        }
        val extra = request.prompt?.trim()?.takeIf { it.isNotEmpty() }
        val instruction = buildString {
            append("Transcribe the speech in the attached audio.")
            if (extra != null) {
                append(
                    " Then apply ALL of the following instructions to the transcript before returning it — " +
                        "they are mandatory and may change the wording or even the language (e.g. translation, " +
                        "formatting):\n\n",
                )
                append(extra)
            }
            request.language?.takeIf { it.isNotEmpty() && it != "detect" }
                ?.let { append("\n\nThe language spoken in the audio is '$it'.") }
            append("\n\nReturn ONLY the final resulting text after applying the instructions — no preamble, no quotes, no explanations, no notes.")
        }
        val dto = ChatAudioRequestDto(
            model = request.model,
            temperature = 0.0,
            messages = listOf(
                ChatAudioMessageDto(
                    role = "user",
                    content = listOf(
                        ContentPartDto(type = "text", text = instruction),
                        ContentPartDto(
                            type = "input_audio",
                            inputAudio = InputAudioDto(data = base64, format = guessAudioFormat(request.audioFile)),
                        ),
                    ),
                ),
            ),
        )
        val payload = json.encodeToString(ChatAudioRequestDto.serializer(), dto)
        val httpRequest = Request.Builder()
            .url(config.normalizedBaseUrl + "chat/completions")
            .headers(authHeaders())
            .post(payload.toRequestBody(JSON_MEDIA_TYPE).withUploadProgress(request.onUpload))
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        val response = decode(ChatCompletionResponseDto.serializer(), body)
        val text = response.choices.firstOrNull()?.message?.text.orEmpty()
        if (text.isBlank() && response.choices.isEmpty()) {
            val message = extractErrorMessage(body)
            throw DictateApiException(DictateApiException.Kind.UNKNOWN, message ?: "Empty response from provider")
        }
        return TranscriptionResult(text.trim())
    }

    /**
     * Soniox async transcription. Unlike the OpenAI/OpenRouter one-shot endpoints this is a multi-step
     * REST flow (see [TranscriptionApi.SONIOX_ASYNC]):
     *   1. upload the audio (`POST /files`) → `file_id`
     *   2. create a job (`POST /transcriptions` with `file_id`) → transcription id
     *   3. poll `GET /transcriptions/{id}` until `status == completed` (or `error`)
     *   4. fetch `GET /transcriptions/{id}/transcript` → the assembled `text`
     * The uploaded file and the transcription are deleted afterwards (best-effort) because Soniox caps the
     * number of stored files/transcriptions per organization. [onRetry] only covers transient per-request
     * network retries; the polling itself is normal operation and does not report a retry.
     */
    private suspend fun transcribeSonioxAsync(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val base = config.normalizedBaseUrl

        // 1. Upload the audio file.
        val fileBody = request.audioBody()
        val uploadBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioUploadNameOf(request.audioFile), fileBody)
            .build()
        val uploadRequest = Request.Builder()
            .url(base + "files")
            .headers(authHeaders())
            .post(uploadBody)
            .build()
        val fileId = decode(
            SonioxFileDto.serializer(),
            executeForBody(uploadRequest, onRetry = onRetry),
        ).id

        var transcriptionId: String? = null
        try {
            // 2. Create the transcription job referencing the uploaded file.
            val lang = request.language?.takeIf { it.isNotEmpty() && it != "detect" }
            val createDto = SonioxCreateDto(
                model = request.model,
                fileId = fileId,
                languageHints = lang?.let { listOf(it) },
                context = sonioxContext(request),
            )
            val createRequest = Request.Builder()
                .url(base + "transcriptions")
                .headers(authHeaders())
                .post(json.encodeToString(SonioxCreateDto.serializer(), createDto).toRequestBody(JSON_MEDIA_TYPE))
                .build()
            val id = decode(
                SonioxTranscriptionDto.serializer(),
                executeForBody(createRequest, onRetry = onRetry),
            ).id
            transcriptionId = id

            // 3. Poll until the job completes or fails (or we exceed the overall budget).
            val statusUrl = base + "transcriptions/" + id
            var waitedMs = 0L
            while (true) {
                val statusRequest = Request.Builder()
                    .url(statusUrl)
                    .headers(authHeaders())
                    .get()
                    .build()
                val status = decode(
                    SonioxTranscriptionDto.serializer(),
                    executeForBody(statusRequest, maxRetries = 2, onRetry = onRetry),
                )
                when (status.status) {
                    "completed" -> break
                    "error", "failed" -> {
                        // Soniox reports billing/quota problems as a job error (not an HTTP 402), so run the
                        // message through the same classifier — a balance/quota issue must not look like a
                        // transient "try again" server error. The 502 default keeps genuine processing
                        // failures retryable.
                        throw DictateApiException.fromHttp(
                            status = 502,
                            message = status.errorMessage ?: "Soniox transcription failed",
                        )
                    }
                    // queued / processing / downloading → keep waiting
                    else -> {
                        if (waitedMs >= SONIOX_POLL_TIMEOUT_MS) {
                            throw DictateApiException(
                                DictateApiException.Kind.TIMEOUT,
                                "Soniox transcription timed out",
                            )
                        }
                        delay(SONIOX_POLL_INTERVAL_MS)
                        waitedMs += SONIOX_POLL_INTERVAL_MS
                    }
                }
            }

            // 4. Fetch the finished transcript (the top-level `text` is already fully assembled).
            val transcriptRequest = Request.Builder()
                .url(statusUrl + "/transcript")
                .headers(authHeaders())
                .get()
                .build()
            val transcript = decode(
                SonioxTranscriptDto.serializer(),
                executeForBody(transcriptRequest, onRetry = onRetry),
            )
            return TranscriptionResult(transcript.text.trim())
        } finally {
            // Best-effort cleanup so we don't pile up against Soniox's stored-object limits.
            transcriptionId?.let { sonioxDelete(base + "transcriptions/" + it) }
            sonioxDelete(base + "files/" + fileId)
        }
    }

    /** Fire-and-forget DELETE used to clean up Soniox files/transcriptions; failures are ignored. */
    private suspend fun sonioxDelete(url: String) {
        runCatching {
            withContext(Dispatchers.IO) {
                val request = Request.Builder().url(url).headers(authHeaders()).delete().build()
                client.newCall(request).execute().use { /* ignore body/status */ }
            }
        }
    }

    /**
     * ElevenLabs Scribe (issue #143): a multipart upload much like [transcribeMultipart], but with the
     * `xi-api-key` auth header (not Bearer), a `model_id` field and the `speech-to-text` path. No prompt.
     */
    private suspend fun transcribeElevenLabs(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val fileBody = request.audioBody()
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", audioUploadNameOf(request.audioFile), fileBody)
            .addFormDataPart("model_id", request.model)
            .apply {
                val lang = request.language
                if (!lang.isNullOrEmpty() && lang != "detect") addFormDataPart("language_code", lang)
                // Speakers and word timings (docs read 2026-12-10): `diarize` puts a `speaker_id` on
                // every word, `timestamps_granularity=word` gives each its start and end in seconds.
                if (request.diarize) {
                    addFormDataPart("diarize", "true")
                    addFormDataPart("timestamps_granularity", "word")
                }
                // A list field in a form is the field repeated, one term each. Scribe v2 and later only;
                // see [Keyterms.forElevenLabs] for the limits and the 20-second billing floor.
                if (keytermSupport(config.transcriptionApi, config.normalizedBaseUrl, request.model) == KeytermSupport.NATIVE) {
                    Keyterms.forElevenLabs(request.keyterms).forEach { addFormDataPart("keyterms", it) }
                }
            }
            .build()
        val httpRequest = Request.Builder()
            .url(config.normalizedBaseUrl + "speech-to-text")
            .header("xi-api-key", config.apiKey)
            .post(multipart)
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        val response = decode(TranscriptionResponseDto.serializer(), body)
        return TranscriptionResult(
            text = response.text.trim(),
            // Read on its own, so a word list that cannot be read costs the speakers, never the text.
            segments = if (request.diarize) {
                runCatching { elevenLabsSegments(decode(ElevenLabsWordsDto.serializer(), body).words) }
                    .getOrDefault(emptyList())
            } else {
                emptyList()
            },
        )
    }

    /** ElevenLabs' words, spacing tokens included, grouped into paragraphs by `speaker_id`. */
    private fun elevenLabsSegments(words: List<ElevenLabsWordDto>): List<TranscriptSegment> =
        TranscriptSegments.fromTokens(
            words.map { word ->
                TranscriptSegments.Token(
                    text = word.text,
                    start = word.start,
                    end = word.end,
                    speaker = word.speakerId,
                    isSpacing = word.type == "spacing",
                )
            },
        )

    /**
     * Deepgram (issue #143): the raw audio bytes are POSTed to `listen?model=…` (model + language as query
     * params) with an `Authorization: Token <key>` header; the transcript is nested in the response.
     */
    private suspend fun transcribeDeepgram(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val lang = request.language?.takeIf { it.isNotEmpty() && it != "detect" }
        val url = buildString {
            append(config.normalizedBaseUrl).append("listen?model=").append(request.model)
            append("&smart_format=true")
            if (lang != null) append("&language=").append(lang) else append("&detect_language=true")
            // `diarize` numbers the speakers, `utterances` hands the transcript back in turns with
            // their start and end in seconds (docs read 2026-12-10). `diarize` is the older of the two
            // diarization switches and still served; sending `diarize_model` as well is refused.
            if (request.diarize) append("&diarize=true&utterances=true")
            // One parameter per term, never a comma list ("treated as a single literal keyterm").
            // Nova-3 and Flux read `keyterm`; the older models boost single words through `keywords`.
            if (Keyterms.deepgramTakesKeyterm(request.model)) {
                Keyterms.forDeepgramKeyterm(request.keyterms).forEach { append("&keyterm=").append(urlEncode(it)) }
            } else {
                Keyterms.forDeepgramKeywords(request.keyterms).forEach { append("&keywords=").append(urlEncode(it)) }
            }
        }
        val audioBody = request.audioBody()
        val httpRequest = Request.Builder()
            .url(url)
            .header("Authorization", "Token ${config.apiKey}")
            .post(audioBody)
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        val response = decode(DeepgramResponseDto.serializer(), body)
        val text = response.results?.channels?.firstOrNull()?.alternatives?.firstOrNull()?.transcript.orEmpty()
        val segments = if (request.diarize) {
            runCatching { decode(DeepgramUtterancesDto.serializer(), body).results?.utterances.orEmpty() }
                .getOrDefault(emptyList())
                .map { TranscriptSegment(it.start, it.end, it.speaker?.toString(), it.transcript) }
                .let { TranscriptSegments.merge(it) }
        } else {
            emptyList()
        }
        return TranscriptionResult(text.trim(), segments)
    }

    /**
     * AssemblyAI (issue #143): async upload → create → poll, mirroring [transcribeSonioxAsync]. Uses a raw
     * `authorization: <key>` header (no Bearer prefix) against the `api.assemblyai.com/v2` endpoints.
     */
    private suspend fun transcribeAssemblyAi(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val base = config.normalizedBaseUrl
        val authHeader = config.apiKey

        // 1. Upload the raw audio bytes.
        val uploadRequest = Request.Builder()
            .url(base + "v2/upload")
            .header("authorization", authHeader)
            .post(request.audioBody())
            .build()
        val uploadUrl = decode(
            AssemblyUploadDto.serializer(),
            executeForBody(uploadRequest, onRetry = onRetry),
        ).uploadUrl

        // 2. Create the transcription job.
        val lang = request.language?.takeIf { it.isNotEmpty() && it != "detect" }
        val createDto = AssemblyCreateDto(
            audioUrl = uploadUrl,
            speechModels = request.model.takeIf { it.isNotBlank() }?.let { listOf(it) },
            languageCode = lang,
            languageDetection = if (lang == null) true else null,
            speakerLabels = if (request.diarize) true else null,
            keytermsPrompt = Keyterms.forAssembly(request.keyterms).ifEmpty { null },
        )
        val createRequest = Request.Builder()
            .url(base + "v2/transcript")
            .header("authorization", authHeader)
            .post(json.encodeToString(AssemblyCreateDto.serializer(), createDto).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val id = decode(
            AssemblyTranscriptDto.serializer(),
            executeForBody(createRequest, onRetry = onRetry),
        ).id

        // 3. Poll until completed / error, bounded by the overall budget.
        val statusUrl = base + "v2/transcript/" + id
        var waitedMs = 0L
        while (true) {
            val pollRequest = Request.Builder()
                .url(statusUrl)
                .header("authorization", authHeader)
                .get()
                .build()
            val pollBody = executeForBody(pollRequest, maxRetries = 2, onRetry = onRetry)
            val dto = decode(AssemblyTranscriptDto.serializer(), pollBody)
            when (dto.status) {
                "completed" -> return TranscriptionResult(
                    text = dto.text.orEmpty().trim(),
                    segments = if (request.diarize) {
                        runCatching { assemblySegments(decode(AssemblyUtterancesDto.serializer(), pollBody).utterances.orEmpty()) }
                            .getOrDefault(emptyList())
                    } else {
                        emptyList()
                    },
                )
                "error" -> throw DictateApiException.fromHttp(
                    status = 502,
                    message = dto.error ?: "AssemblyAI transcription failed",
                )
                else -> {
                    if (waitedMs >= SONIOX_POLL_TIMEOUT_MS) {
                        throw DictateApiException(
                            DictateApiException.Kind.TIMEOUT,
                            "AssemblyAI transcription timed out",
                        )
                    }
                    delay(SONIOX_POLL_INTERVAL_MS)
                    waitedMs += SONIOX_POLL_INTERVAL_MS
                }
            }
        }
    }

    /**
     * AssemblyAI's `utterances` (one per speaker turn, times in milliseconds) as paragraphs.
     *
     * A turn is taken through its own words when it has them, so a long monologue still gets a fresh
     * timestamp every minute or so ([TranscriptSegments.fromTokens]); the words joined by spaces are
     * the turn's text, which is how AssemblyAI builds it too. A turn without words is kept whole.
     */
    private fun assemblySegments(utterances: List<AssemblyUtteranceDto>): List<TranscriptSegment> =
        utterances.flatMap { turn ->
            if (turn.words.isEmpty()) {
                listOf(TranscriptSegment(turn.start / 1000.0, turn.end / 1000.0, turn.speaker, turn.text.trim()))
                    .filter { it.text.isNotEmpty() }
            } else {
                TranscriptSegments.fromTokens(
                    turn.words.flatMapIndexed { i, word ->
                        val token = TranscriptSegments.Token(word.text, word.start / 1000.0, word.end / 1000.0, turn.speaker)
                        if (i == 0) listOf(token)
                        else listOf(TranscriptSegments.Token(" ", null, null, turn.speaker, isSpacing = true), token)
                    },
                )
            }
        }

    /**
     * AssemblyAI Sync API: a single multipart POST whose answer is the transcript. The raw key goes in
     * `Authorization` (a `Bearer ` prefix is optional) and `X-AAI-Model` is required on every request.
     * Endpoint, headers and response shape read from AssemblyAI's sync-stt docs on 2026-10-19.
     */
    private suspend fun transcribeAssemblySync(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val lang = request.language?.takeIf { it.isNotEmpty() && it != "detect" }
        val terms = Keyterms.forAssemblySync(request.keyterms)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("audio", audioUploadNameOf(request.audioFile), request.audioBody())
            .apply {
                if (lang != null || terms.isNotEmpty()) {
                    val syncConfig = AssemblySyncConfigDto(
                        languageCodes = lang?.let { listOf(it.substringBefore('-')) },
                        keytermsPrompt = terms.ifEmpty { null },
                    )
                    addFormDataPart(
                        "config",
                        null,
                        json.encodeToString(AssemblySyncConfigDto.serializer(), syncConfig).toRequestBody(JSON_MEDIA_TYPE),
                    )
                }
            }
            .build()
        val httpRequest = Request.Builder()
            .url(ProviderRegistry.assemblySyncBaseUrl(config.normalizedBaseUrl) + "v1/transcribe")
            .header("Authorization", config.apiKey)
            .header("X-AAI-Model", request.model.removeSuffix(ProviderRegistry.ASSEMBLYAI_SYNC_SUFFIX))
            .post(multipart)
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        return TranscriptionResult(decode(AssemblySyncResponseDto.serializer(), body).text.trim())
    }

    /**
     * Gladia v2: upload → create job → poll, like [transcribeAssemblyAi]. `solaria-3` speaks only five
     * languages and one per request, so it needs a pinned language; `solaria-1` detects among 100+.
     * Endpoints and fields read from Gladia's docs on 2026-10-19.
     */
    private suspend fun transcribeGladia(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val base = config.normalizedBaseUrl
        val lang = request.language?.takeIf { it.isNotEmpty() && it != "detect" }?.substringBefore('-')
        if (request.model == GLADIA_SOLARIA_3 && lang == null) {
            throw DictateApiException(
                DictateApiException.Kind.UNKNOWN,
                "Gladia Solaria 3 needs a fixed language; pick one or use Solaria 1 for auto-detect.",
            )
        }

        // 1. Upload the audio.
        val upload = Request.Builder()
            .url(base + "v2/upload")
            .header("x-gladia-key", config.apiKey)
            .post(
                MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("audio", audioUploadNameOf(request.audioFile), request.audioBody())
                    .build(),
            )
            .build()
        val audioUrl = decode(GladiaUploadDto.serializer(), executeForBody(upload, onRetry = onRetry)).audioUrl

        // 2. Create the job. The vocabulary needs both the switch and the list (docs read 2026-12-10).
        val vocabulary = Keyterms.forGladia(request.keyterms)
        val createDto = GladiaCreateDto(
            audioUrl = audioUrl,
            model = request.model.takeIf { it.isNotBlank() },
            languageConfig = lang?.let { GladiaLanguageConfigDto(listOf(it)) },
            customVocabulary = if (vocabulary.isNotEmpty()) true else null,
            customVocabularyConfig = vocabulary.ifEmpty { null }?.let { GladiaVocabularyConfigDto(it) },
        )
        val create = Request.Builder()
            .url(base + "v2/pre-recorded")
            .header("x-gladia-key", config.apiKey)
            .post(json.encodeToString(GladiaCreateDto.serializer(), createDto).toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val job = decode(GladiaJobDto.serializer(), executeForBody(create, onRetry = onRetry))
        val resultUrl = job.resultUrl ?: (base + "v2/pre-recorded/" + job.id)

        // 3. Poll until done / error, bounded by the overall budget.
        var waitedMs = 0L
        while (true) {
            val poll = Request.Builder().url(resultUrl).header("x-gladia-key", config.apiKey).get().build()
            val dto = decode(GladiaJobDto.serializer(), executeForBody(poll, maxRetries = 2, onRetry = onRetry))
            when (dto.status) {
                "done" -> return TranscriptionResult(dto.result?.transcription?.fullTranscript.orEmpty().trim())
                "error" -> throw DictateApiException.fromHttp(
                    status = dto.errorCode?.takeIf { it in 400..599 } ?: 502,
                    message = "Gladia transcription failed",
                )
                else -> {
                    if (waitedMs >= SONIOX_POLL_TIMEOUT_MS) {
                        throw DictateApiException(DictateApiException.Kind.TIMEOUT, "Gladia transcription timed out")
                    }
                    delay(SONIOX_POLL_INTERVAL_MS)
                    waitedMs += SONIOX_POLL_INTERVAL_MS
                }
            }
        }
    }

    /**
     * Azure Speech, Fast Transcription with MAI-Transcribe (issue #349): one multipart POST carrying the
     * audio beside a `definition` part that holds every option as JSON.
     *
     * Three of those options are filled in here rather than left to the endpoint:
     *  - `enhancedMode` is what selects MAI at all, and without it the request quietly runs on Azure's
     *    ordinary speech model instead — a wrong transcript rather than an error.
     *  - `transcribeStyle` is set to `clean` for the reason the whole feature was asked for: it drops
     *    the "ähm"s, the false starts and the self-corrections. Microsoft defaults to `verbatim`
     *    because their reference customers are compliance and QA; a keyboard's user is writing a
     *    message, and nobody sends the false start on purpose. This is the same call the app already
     *    makes for Deepgram's `smart_format`, and it is fixed rather than a setting for the same reason.
     *  - `phraseList` carries the user's own names and jargon, read out of the style hint by
     *    [vocabularyFromPrompt] exactly as Google's dedicated model gets it (#292). A dedicated
     *    speech-to-text model has nowhere to put prose, so the terms are the part of a hint that can
     *    still do something.
     */
    private suspend fun transcribeAzure(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        // Asked first, because it is the one thing here that can be wrong before a byte moves.
        val url = azureTranscribeUrl()
        val definition = AzureDefinitionDto(
            // Omitted for auto-detect, which is the documented default and the mode MAI is built for —
            // it detects across 60 languages and follows a switch mid-sentence. Microsoft calls a pinned
            // locale "a very strong hint" and advises against setting one without cause, so the app's own
            // auto-detect passes nothing at all rather than guessing.
            locales = azureLocale(request.language)?.let { listOf(it) },
            enhancedMode = AzureEnhancedModeDto(
                enabled = true,
                model = request.model,
                modelOptions = if (azureSupportsTranscribeStyle(request.model)) {
                    AzureModelOptionsDto(transcribeStyle = AZURE_TRANSCRIBE_STYLE_CLEAN)
                } else {
                    null
                },
            ),
            phraseList = biasTerms(request)?.let { AzurePhraseListDto(it) },
        )
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("audio", audioUploadNameOf(request.audioFile), request.audioBody())
            .addFormDataPart("definition", json.encodeToString(AzureDefinitionDto.serializer(), definition))
            .build()
        val httpRequest = Request.Builder()
            .url(url)
            .header("Ocp-Apim-Subscription-Key", config.apiKey)
            .post(multipart)
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        return TranscriptionResult(azureTranscriptOf(decode(AzureTranscriptionDto.serializer(), body)))
    }

    /**
     * xAI Grok Voice Transcribe (issue #435): one multipart POST to `stt`, a Bearer key, `text` back.
     *
     * Three things differ from [transcribeMultipart], and each changes the request rather than its path:
     *  - **The file goes last.** xAI streams the upload and says fields after the `file` part "may be
     *    ignored" — so a language or a vocabulary placed where the other builders put them would be
     *    dropped in silence, not refused.
     *  - **`language` switches on formatting, not recognition.** The model transcribes any of its
     *    languages whatever is sent; the code turns spoken numbers, currencies and units into their
     *    written form, and only beside `format=true` — which without a language is a 400. So the two go
     *    together or not at all, and auto-detect sends neither. [xaiLanguage] says which codes.
     *  - **There is no prompt.** The style hint's terms go out as repeated `keyterm` fields instead — the
     *    same reading of it that Google's and Azure's dedicated models get ([vocabularyFromPrompt]) —
     *    within xAI's documented 50 characters a term.
     *
     * Filler words stay at xAI's default, which removes them: the choice this app makes wherever a
     * provider offers one (Gemini's `smart`, Azure's `clean`).
     */
    private suspend fun transcribeXai(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .apply {
                // Omitted rather than sent empty: without the field xAI uses its default model, and what it
                // makes of a model named "" is not documented.
                if (request.model.isNotBlank()) addFormDataPart("model", request.model)
                xaiLanguage(request.language)?.let { language ->
                    addFormDataPart("language", language)
                    addFormDataPart("format", "true")
                }
                biasTerms(request).orEmpty()
                    .filter { it.length <= XAI_KEYTERM_MAX_CHARS }
                    .forEach { addFormDataPart("keyterm", it) }
            }
            .addFormDataPart("file", audioUploadNameOf(request.audioFile), request.audioBody())
            .build()
        val httpRequest = Request.Builder()
            .url(config.normalizedBaseUrl + "stt")
            .headers(authHeaders())
            .post(multipart)
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        return TranscriptionResult(decode(TranscriptionResponseDto.serializer(), body).text.trim())
    }

    /**
     * The transcribe URL for this account's own Azure resource — or a refusal that says what to do.
     *
     * Every other provider here has one address for everybody; an Azure Speech resource answers on a
     * hostname of its own, so the preset ships none at all and the settings field stands open. An
     * empty one has to be caught here, because [ProviderConfig.normalizedBaseUrl] turns it into `"/"`
     * — a relative path OkHttp would reject much later and much less clearly. The angle brackets are
     * caught too, for anyone who pastes the placeholder shape or Microsoft's own `<your-resource>`
     * sample: that resolves to nothing and reads like "no internet".
     *
     * Thrown as [DictateApiException.Kind.INVALID_API_KEY] on purpose, and not because a key is
     * missing: that kind is the one that offers to open the provider's settings, which is the single
     * screen where the endpoint is edited — right above the key. The headline it carries is a little
     * off; the action and the detail underneath it are exactly right.
     */
    private fun azureTranscribeUrl(): String {
        if (config.baseUrl.isBlank() ||
            config.baseUrl.contains('<') ||
            config.baseUrl.contains('>')
        ) {
            throw DictateApiException(
                DictateApiException.Kind.INVALID_API_KEY,
                "Set the endpoint of your Azure Speech resource — the URL shown next to the key on the " +
                    "portal's Keys and Endpoint page, e.g. https://my-speech.cognitiveservices.azure.com/",
            )
        }
        return config.normalizedBaseUrl +
            "speechtotext/transcriptions:transcribe?api-version=$AZURE_API_VERSION"
    }

    /**
     * Google Gemini transcription, which since 2026-08 comes in two shapes and picks by model (#292).
     *
     * A dedicated speech-to-text model (`gemini-3.5-transcribe`) is reached over the Interactions API and
     * is handled by [transcribeGeminiInteractions]. Everything else is a multimodal *chat* model doing
     * transcription as a side job: audio goes as base64 `inline_data` to the native `generateContent`
     * endpoint (the OpenAI-compatible layer used for chat does not accept audio), with a strict
     * instruction to emit only the verbatim transcript – and nothing at all for silence – so the output
     * can be used directly and won't echo the style hint or hallucinate on empty audio.
     *
     * The split is by model rather than by [TranscriptionApi] because both remain valid for this one
     * provider: which endpoint applies follows from what the user picked in the model field.
     */
    private suspend fun transcribeGeminiGenerateContent(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        if (ProviderRegistry.isGeminiTranscribeModel(request.model)) {
            return transcribeGeminiInteractions(request, onRetry)
        }
        val base64 = withContext(Dispatchers.IO) {
            base64EncodeFile(request.audioFile)
        }
        val mimeType = audioMimeTypeOf(request.audioFile)
        val dto = GeminiGenerateRequestDto(
            contents = listOf(
                GeminiContentDto(
                    parts = listOf(
                        GeminiPartDto(text = buildGeminiTranscriptionInstruction(request)),
                        GeminiPartDto(inlineData = GeminiInlineDataDto(mimeType = mimeType, data = base64)),
                    ),
                ),
            ),
            // Temperature 0 keeps the model faithful to the audio and discourages creative rewrites.
            generationConfig = GeminiGenerationConfigDto(temperature = 0.0),
        )
        val payload = json.encodeToString(GeminiGenerateRequestDto.serializer(), dto)
        // The native URL carries the `models/` prefix itself, so strip any the user/catalog included.
        val model = request.model.removePrefix("models/")
        val httpRequest = Request.Builder()
            .url(geminiNativeBaseUrl() + "models/" + model + ":generateContent")
            .headers(geminiNativeHeaders())
            .post(payload.toRequestBody(JSON_MEDIA_TYPE).withUploadProgress(request.onUpload))
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        val response = decode(GeminiGenerateResponseDto.serializer(), body)
        val text = response.candidates.firstOrNull()?.content?.parts.orEmpty()
            .mapNotNull { it.text }
            .joinToString("")
        return TranscriptionResult(text.trim())
    }

    /**
     * Google's dedicated speech-to-text models over the Interactions API (`POST {native}/interactions`,
     * issue #292) — `gemini-3.5-transcribe` and its family.
     *
     * Not a chat call in disguise: there is no prompt and no temperature, the audio is the whole input,
     * and what would be an instruction elsewhere is a `transcription_config` here. Audio travels inline as
     * base64 like the `generateContent` path, so the same ~15 MB ceiling applies
     * ([ProviderRegistry.maxUploadBytes]); the Files API would mean a second round trip and a copy of the
     * dictation living on Google's servers, which is the opposite of what inline audio is for.
     */
    private suspend fun transcribeGeminiInteractions(
        request: TranscriptionRequest,
        onRetry: (attempt: Int) -> Unit,
    ): TranscriptionResult {
        val base64 = withContext(Dispatchers.IO) {
            base64EncodeFile(request.audioFile)
        }
        val dto = GeminiInteractionRequestDto(
            // The Interactions body names the model itself, without the `models/` prefix the native URL
            // path carries — strip any the catalog or the user brought along.
            model = request.model.removePrefix("models/"),
            input = listOf(
                GeminiInteractionInputDto(
                    type = "audio",
                    data = base64,
                    mimeType = interactionsAudioMimeType(request.audioFile),
                ),
            ),
            generationConfig = GeminiInteractionConfigDto(
                transcriptionConfig = GeminiTranscriptionConfigDto(
                    // "smart" removes fillers, folds spoken self-corrections into the sentence and
                    // punctuates; "verbatim" would leave all of that to the rewording step.
                    mode = GeminiTranscriptionModeDto(type = "smart"),
                    // Omitted entirely for auto-detection — an empty list is not the same request.
                    languageCodes = request.language
                        ?.takeIf { it.isNotEmpty() && it != "detect" }
                        ?.let { listOf(it) },
                    customVocabulary = biasTerms(request),
                ),
            ),
        )
        val payload = json.encodeToString(GeminiInteractionRequestDto.serializer(), dto)
        val httpRequest = Request.Builder()
            .url(geminiNativeBaseUrl() + "interactions")
            .headers(geminiNativeHeaders())
            .post(payload.toRequestBody(JSON_MEDIA_TYPE).withUploadProgress(request.onUpload))
            .build()
        val body = executeForBody(httpRequest, onRetry = onRetry)
        return TranscriptionResult(transcriptOf(decode(GeminiInteractionResponseDto.serializer(), body)).trim())
    }

    /**
     * Digs the transcript out of an Interaction. `output_text` is documented as a *convenience field the
     * SDKs add*, so it may not be in the raw REST body at all — the steps are what is always there. The
     * `user_input` step carries the request back, hence the skip: joining every text block would prepend
     * whatever was sent in.
     */
    private fun transcriptOf(response: GeminiInteractionResponseDto): String {
        val fromSteps = response.steps
            .filter { it.type != "user_input" }
            .lastOrNull { step -> step.content.any { !it.text.isNullOrBlank() } }
            ?.content.orEmpty()
            .mapNotNull { it.text }
            .joinToString("")
        return fromSteps.ifBlank { response.outputText.orEmpty() }
    }

    /**
     * The Interactions audio block takes `audio/m4a` where [AudioContainer.M4A] says `audio/mp4` — the
     * same container, and only one of the two names is in Google's accepted list. Recordings are WAV
     * (#130); m4a shows up when a long dictation was packed for the wire (#281) or a file was imported.
     *
     * The one place a provider still overrides the shared table, and it stays a single expression
     * rather than a table of its own (issue #322).
     */
    private fun interactionsAudioMimeType(file: File): String =
        when (val container = AudioContainer.of(file)) {
            AudioContainer.M4A -> "audio/m4a"
            else -> container.mimeType
        }

    /**
     * Turns the transcription style hint into vocabulary terms, or nothing — Google's
     * `custom_vocabulary` (#292) and Azure's `phraseList.phrases` (#349) ask the same question.
     *
     * A dedicated STT model has nowhere to put prose — it takes no instruction. The one part of a hint
     * that still does something here is the names and jargon in it, which is exactly what custom
     * vocabulary biases towards. So the hint is read as a list (commas, semicolons, line breaks) and
     * anything longer than four words is dropped as a sentence rather than a term. Google caps the field
     * at 1000 entries but recommends staying near 100, which is also far more than a hint ever holds.
     *
     * **The sentence in front has to go, and the word-count rule does not remove it.** The app's own
     * hint is a short sample sentence demonstrating punctuation, with the user's glossary appended
     * behind it — `"Hallo. Vielen Dank. DevEmperor, Dictate"` — so the first comma-separated piece is
     * the whole greeting *plus* the first real term, four words in total and therefore kept. As a
     * bias phrase that is not merely useless: Azure calls this field keyword biasing and would nudge
     * every dictation towards "Hallo. Vielen Dank."
     *
     * Hence [afterLastSentenceEnd]: a term never contains a full stop followed by a space, so cutting
     * there recovers `DevEmperor` and leaves anything that was already a plain term untouched. The one
     * thing it costs is the front of a term with a stop inside it — `"Dr. Meier"` biases towards
     * `Meier` — which still biases towards the right name. With no glossary behind it, the sample's
     * own last sentence is what is left, and [vocabularyTermOf] turns that away too.
     */
    /**
     * Soniox's `context`: the style prompt as a plain string, as it always went; with keyterms, the
     * object form that carries the prompt as `text` and the list as `terms`, within one budget.
     */
    private fun sonioxContext(request: TranscriptionRequest): JsonElement? {
        val text = request.prompt?.takeIf { it.isNotBlank() }
        val terms = Keyterms.forSoniox(request.keyterms, reserved = text?.length ?: 0)
        if (terms.isEmpty()) return text?.let(::JsonPrimitive)
        return JsonObject(
            buildMap {
                if (text != null) put("text", JsonPrimitive(text))
                put("terms", JsonArray(terms.map(::JsonPrimitive)))
            },
        )
    }

    private fun vocabularyFromPrompt(prompt: String?): List<String>? {
        val terms = prompt.orEmpty()
            .split(',', ';', '\n')
            .mapNotNull(::vocabularyTermOf)
            .filter { term -> term.count { it == ' ' } < 4 }
            .distinct()
            .take(100)
        return terms.ifEmpty { null }
    }

    /** Strict transcription prompt for [transcribeGeminiGenerateContent]; folds in the language and style hints. */
    private fun buildGeminiTranscriptionInstruction(request: TranscriptionRequest): String = buildString {
        append("Transcribe the speech in the audio exactly as spoken, with correct punctuation and ")
        append("capitalization. Output only the transcription text. Do not add any preamble, commentary, ")
        append("translation, quotation marks, or formatting. If there is no intelligible speech, output ")
        append("nothing at all.")
        request.language?.takeIf { it.isNotEmpty() && it != "detect" }?.let { lang ->
            append(" The spoken language is '").append(lang).append("'; transcribe in that language.")
        }
        request.prompt?.takeIf { it.isNotBlank() }?.let { style ->
            append("\n\nStyle/context hint (use it to guide spelling and punctuation, but never transcribe ")
            append("the hint itself):\n").append(style)
        }
    }

    /** Native Gemini base URL (`.../v1beta/`) derived from the OpenAI-compat base (`.../v1beta/openai/`). */
    private fun geminiNativeBaseUrl(): String = config.normalizedBaseUrl.removeSuffix("openai/")

    /** Gemini's native API authenticates via the `x-goog-api-key` header rather than a bearer token. */
    private fun geminiNativeHeaders(): Headers {
        val builder = Headers.Builder()
        if (config.apiKey.isNotBlank()) {
            builder.add("x-goog-api-key", config.apiKey)
        }
        config.extraHeaders.forEach { (key, value) -> builder.add(key, value) }
        return builder.build()
    }

    override suspend fun listModels(): List<ModelInfo> {
        // Providers without a usable model-list endpoint (ElevenLabs, AssemblyAI, #143) ship a curated
        // list instead, and it is returned offline so the picker fills even on a train. That is fine for
        // a picker and was a lie as a connection test, which is why the test no longer comes through here
        // at all — see [checkCredentials] (#384).
        // AssemblyAI: transcription models stay curated (it has no STT catalog), but the rewording models come
        // live from the LLM Gateway's public catalog, so every model the account may use shows up, not three.
        if (config.transcriptionApi == TranscriptionApi.ASSEMBLYAI_ASYNC) {
            val stt = config.curatedModels.map { ModelInfo(it) }
            val gateway = runCatching { assemblyGatewayModels() }.getOrDefault(emptyList())
            return (stt + gateway).distinctBy { it.id }
        }
        if (config.transcriptionApi in NO_MODELS_CATALOG_APIS) {
            // Azure's address is the user's own, so it is the one whose picker can be opened against an
            // endpoint that was never filled in. Nothing is fetched either way; this only refuses to
            // offer model ids for a resource that does not exist yet (#349).
            if (config.transcriptionApi == TranscriptionApi.AZURE_FAST_TRANSCRIPTION) {
                azureTranscribeUrl()
            }
            return config.curatedModels.map { ModelInfo(it) }
        }
        // Deepgram has its own catalog: GET /v1/models with a `Token` header returns `{ stt: [...] }`;
        // the `canonical_name` is the value for the listen `?model=` param (issue #143). Each entry also
        // says which endpoints serve it, and only file uploads are picked here — a streaming-only model
        // (Deepgram's flux generation, #291) would fail every transcription it was chosen for.
        if (config.transcriptionApi == TranscriptionApi.DEEPGRAM) {
            val request = Request.Builder()
                .url(config.normalizedBaseUrl + "models")
                .header("Authorization", "Token ${config.apiKey}")
                .get()
                .build()
            val body = executeForBody(request, maxRetries = 1)
            return decode(DeepgramModelsDto.serializer(), body)
                .stt
                .filter { it.batch }
                .map { ModelInfo(it.canonicalName) }
                .filter { it.id.isNotBlank() }
                .sortedBy { it.id.lowercase() }
        }
        // Anthropic (Claude, rewording): its chat/completions endpoint speaks the OpenAI wire format and
        // accepts a Bearer key, but the model catalog is the NATIVE endpoint — GET /v1/models requires an
        // `x-api-key` + `anthropic-version` header and rejects Bearer with "Invalid bearer token". The
        // response is the same `{ data: [{ id }] }` shape, so parse it like the default path. This keeps the
        // picker/connection test live (and actually key-validating) without touching the Bearer chat path.
        if (config.normalizedBaseUrl.startsWith("https://api.anthropic.com/")) {
            val request = Request.Builder()
                .url(config.normalizedBaseUrl + "models")
                .header("x-api-key", config.apiKey)
                .header("anthropic-version", "2023-06-01")
                .get()
                .build()
            val body = executeForBody(request, maxRetries = 1)
            return decode(ModelsResponseDto.serializer(), body)
                .data
                .map { ModelInfo(it.id) }
                .filter { it.id.isNotBlank() }
                .sortedBy { it.id.lowercase() }
        }
        // OpenRouter's /models defaults to output_modalities=text, which hides its DEDICATED speech-to-text
        // models (they output "transcription", e.g. microsoft/mai-transcribe-1.5, Whisper, Parakeet). Ask
        // for all output modalities so the picker can discover them live instead of relying on curation (#157).
        val modelsPath = if (config.transcriptionApi == TranscriptionApi.OPENROUTER_MULTIPART) {
            "models?output_modalities=all"
        } else {
            "models"
        }
        val httpRequest = Request.Builder()
            .url(config.normalizedBaseUrl + modelsPath)
            .headers(authHeaders())
            .get()
            .build()
        val body = executeForBody(httpRequest, maxRetries = 1)
        // Soniox returns `{ models: [ { id, transcription_mode, … } ] }` instead of OpenAI's `{ data: [...] }`,
        // and lists both async and real-time models; only the async ones work with our SONIOX_ASYNC flow.
        if (config.transcriptionApi == TranscriptionApi.SONIOX_ASYNC) {
            val response = decode(SonioxModelsDto.serializer(), body)
            return response.models
                .filter { it.transcriptionMode == "async" }
                .map { ModelInfo(it.id) }
                .sortedBy { it.id.lowercase() }
        }
        val response = decode(ModelsResponseDto.serializer(), body)
        rememberCatalogPrices(body)
        // Gemini's catalog reports ids as `models/gemini-…`; strip that prefix so the picker shows clean
        // ids that also work directly as the `model` field in both chat and generateContent calls.
        val stripPrefix = config.transcriptionApi == TranscriptionApi.GEMINI_GENERATE_CONTENT
        return response.data
            .map {
                ModelInfo(
                    id = if (stripPrefix) it.id.removePrefix("models/") else it.id,
                    // Normalize each provider's own modality reporting to a single "audio" flag, used by
                    // the single-call multimodal feature (issue #130) and the 🎤 markers (#132).
                    inputModalities = if (isAudioInputChatModel(it)) listOf("audio") else emptyList(),
                    // Carry the raw output modalities so dedicated STT models (output "transcription") are
                    // recognised for the transcription picker, separately from chat-audio models (#157).
                    outputModalities = it.architecture?.outputModalities ?: emptyList(),
                )
            }
            .sortedBy { it.id.lowercase() }
    }

    /**
     * One authenticated request, made only to find out whether the key and the endpoint belong together
     * (issue #384).
     *
     * This used to be [listModels] and nothing else, which is why "Test connection" could pass against a
     * hostname that does not resolve: the three providers whose catalog is curated answer that call from
     * a list compiled into the app, without a socket being opened. So each of them gets a request of its
     * own here — one that a wrong key refuses — and none of them reports a model count, because the
     * number the picker shows was never learned from the network.
     *
     * Everything else has a live `/models` catalog, and fetching it *is* an authenticated request; the
     * count that comes back is real and worth showing. A keyless endpoint (Ollama, a server of one's own)
     * goes down the same path and gets [ConnectionCheckScope.ENDPOINT]: it answered, and there was no
     * credential in the request to have been accepted.
     *
     * What none of this establishes is that the selected model can transcribe — see [checkTranscription].
     */
    suspend fun checkCredentials(): ConnectionCheck {
        val scope = if (config.apiKey.isBlank()) {
            ConnectionCheckScope.ENDPOINT
        } else {
            ConnectionCheckScope.CREDENTIALS
        }
        when (config.transcriptionApi) {
            // The base-models catalog: the wrong namespace for the picker (per-locale custom-speech
            // models, none of which `enhancedMode.model` accepts, see [ProviderRegistry.AZURE]) but
            // exactly the right shape for this — the resource key opens it, so a 401 means the key is
            // wrong and a DNS failure means the endpoint is. [azureTranscribeUrl] runs first because a
            // blank or still-templated endpoint deserves the sentence it already writes, not a socket
            // error. Endpoint and auth header read from Microsoft's REST reference, 2026-09-09.
            TranscriptionApi.AZURE_FAST_TRANSCRIPTION -> {
                azureTranscribeUrl()
                val request = Request.Builder()
                    .url(config.normalizedBaseUrl + "speechtotext/models/base?api-version=$AZURE_API_VERSION")
                    .header("Ocp-Apim-Subscription-Key", config.apiKey)
                    .get()
                    .build()
                executeForBody(request, maxRetries = 1)
                return ConnectionCheck(scope)
            }
            // `GET /v1/models` mixes TTS and STT with no clean filter, which is why it is not the picker's
            // source — but it is authenticated, measured against the live API on 2026-09-16: a wrong key
            // answers 401 `invalid_api_key`, so it settles the only question asked here.
            TranscriptionApi.ELEVENLABS_MULTIPART -> {
                val request = Request.Builder()
                    .url(config.normalizedBaseUrl + "models")
                    .header("xi-api-key", config.apiKey)
                    .get()
                    .build()
                executeForBody(request, maxRetries = 1)
                return ConnectionCheck(scope)
            }
            // AssemblyAI publishes no models endpoint at all, so the probe is the cheapest authenticated
            // GET it does have: one page of the account's own transcript list, capped at a single entry.
            // Nothing is read out of it — only whether the key was accepted. Measured 2026-09-16: a wrong
            // key answers 401 "Authentication error, API token missing/invalid".
            TranscriptionApi.ASSEMBLYAI_ASYNC -> {
                val request = Request.Builder()
                    .url(config.normalizedBaseUrl + "v2/transcript?limit=1")
                    .header("authorization", config.apiKey)
                    .get()
                    .build()
                executeForBody(request, maxRetries = 1)
                return ConnectionCheck(scope)
            }
            // Gladia lists the account's jobs, capped at one entry.
            TranscriptionApi.GLADIA_ASYNC -> {
                val request = Request.Builder()
                    .url(config.normalizedBaseUrl + "v2/pre-recorded?limit=1")
                    .header("x-gladia-key", config.apiKey)
                    .get()
                    .build()
                executeForBody(request, maxRetries = 1)
                return ConnectionCheck(scope)
            }
            else -> {
                if (isMistralHost(config.normalizedBaseUrl)) return checkMistralRegion(scope)
                return ConnectionCheck(scope, liveModelCount = listModels().size)
            }
        }
    }

    /**
     * Mistral's regions serve different models, so the check reads the list of the one that is set and answers for
     * dictation, files and live separately. An alias counts: the list may name a model by its dated id.
     */
    private suspend fun checkMistralRegion(scope: ConnectionCheckScope): ConnectionCheck {
        val request = Request.Builder().url(config.normalizedBaseUrl + "models").headers(authHeaders()).get().build()
        val entries = (decode(JsonObject.serializer(), executeForBody(request, maxRetries = 1))["data"] as? JsonArray)
            .orEmpty().filterIsInstance<JsonObject>()
        val names = entries.flatMap { entry ->
            listOf(entry["id"]) + (entry["aliases"] as? JsonArray).orEmpty()
        }.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
        return ConnectionCheck(
            scope,
            liveModelCount = entries.size,
            regionModels = RegionModels(
                dictation = ProviderRegistry.MISTRAL.defaultTranscriptionModel in names,
                file = MISTRAL_FILE_MODEL in names,
                // The list decides only when the socket gave no answer.
                realtime = mistralLiveAnswers() ?: (MISTRAL_REALTIME_MODEL in names),
            ),
        )
    }

    /**
     * Whether the region opens a live session for the current model: true once it says `session.created`, false
     * when it refuses, null without an answer (no network, no reply in time). No audio is sent, so nothing is billed.
     */
    private suspend fun mistralLiveAnswers(): Boolean? = withTimeoutOrNull(LIVE_CHECK_TIMEOUT_MS) {
        suspendCancellableCoroutine { cont ->
            val request = Request.Builder()
                .url(config.normalizedBaseUrl + "audio/transcriptions/realtime?model=$MISTRAL_REALTIME_MODEL")
                .header("Authorization", "Bearer ${config.apiKey}")
                .build()
            val socket = client.newWebSocket(
                request,
                object : WebSocketListener() {
                    private fun answer(webSocket: WebSocket, served: Boolean?) {
                        webSocket.cancel()
                        synchronized(this) { if (cont.isActive) cont.resume(served) }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val type = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()?.get("type")
                        when ((type as? JsonPrimitive)?.contentOrNull) {
                            "session.created" -> answer(webSocket, true)
                            "error" -> answer(webSocket, false)
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = answer(webSocket, false)

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                        answer(webSocket, if (response != null && response.code in 400..499) false else null)
                },
            )
            cont.invokeOnCancellation { socket.cancel() }
        }
    }

    /** [error] as [DictateApiException.Kind.MODEL_NOT_IN_REGION] when Mistral's EU endpoint refused the model itself. */
    private fun regionAware(error: DictateApiException): DictateApiException {
        if (!isMistralEu(config.normalizedBaseUrl) || error.httpStatus !in MODEL_REFUSED_STATUSES) return error
        val said = "${error.code} ${error.message}".lowercase()
        val aboutModel = said.contains("invalid model") || said.contains("invalid_model") ||
            (said.contains("model") && (said.contains("not found") || said.contains("does not exist") ||
                said.contains("not available") || said.contains("not supported") || said.contains("unknown")))
        if (!aboutModel) return error
        return DictateApiException(
            DictateApiException.Kind.MODEL_NOT_IN_REGION, error.message, error, error.httpStatus, error.code,
        )
    }

    /**
     * The only check that proves dictation works: the app's own transcription path, with the sample
     * standing in for the recording (issue #384).
     *
     * Deliberately [transcribe] itself rather than a lighter imitation of it — the point is that every
     * step a real dictation depends on has to hold, including the ones a credential check cannot see: the
     * selected model existing, the resource's region hosting it, the account having quota, and the
     * provider accepting the container. It is a billed request for the same reason, which is why the UI
     * asks for it separately instead of folding it into the button next to the key field.
     */
    suspend fun checkTranscription(sample: File, model: String, language: String? = null): ConnectionCheck {
        val result = transcribe(TranscriptionRequest(audioFile = sample, model = model, language = language))
        return ConnectionCheck(ConnectionCheckScope.TRANSCRIPTION, transcript = result.text.trim())
    }

    /**
     * Whether a catalog entry is an audio-input **chat** model usable for single-call multimodal
     * transcription (issue #130). Each provider reports this differently (verified against the live APIs):
     *  - **Mistral** exposes a `capabilities` object → `audio && completion_chat` (e.g. Voxtral).
     *  - **OpenRouter** lists `architecture.input_modalities`/`output_modalities`: a chat-audio model is
     *    `audio` in + `text` out; a dedicated STT model is `audio` in + `transcription` out and is excluded
     *    here (with `output_modalities=all`, both are now listed — see listModels, #157).
     *  - **Groq** uses top-level `input_modalities`/`output_modalities` → audio in, **text** out; this
     *    excludes Whisper, whose output modality is `transcription` (STT-only, not a chat model).
     *  - **OpenAI** and **Gemini** report no modality info at all → treated as unknown (false).
     */
    private fun isAudioInputChatModel(m: ModelEntryDto): Boolean {
        m.capabilities?.let { return it.audio && it.completionChat }
        m.architecture?.let { arch ->
            val audioIn = arch.inputModalities.any { it.equals("audio", ignoreCase = true) }
            // A dedicated STT model outputs "transcription", not "text" — it's served via the transcription
            // endpoint, not the chat-audio (#130) path, so it must NOT count as a chat-audio model (#157).
            // When output modalities aren't reported, assume text so existing behaviour is unchanged.
            val chatOutput = arch.outputModalities.isEmpty() ||
                arch.outputModalities.any { it.equals("text", ignoreCase = true) }
            return audioIn && chatOutput
        }
        m.inputModalities?.let { inputs ->
            val audioIn = inputs.any { it.equals("audio", ignoreCase = true) }
            val textOut = m.outputModalities?.any { it.equals("text", ignoreCase = true) } == true
            return audioIn && textOut
        }
        return false
    }

    private fun authHeaders(): Headers {
        val builder = Headers.Builder()
        if (config.apiKey.isNotBlank()) {
            builder.add("Authorization", "Bearer ${config.apiKey}")
        }
        config.extraHeaders.forEach { (key, value) -> builder.add(key, value) }
        return builder.build()
    }

    internal suspend fun executeForBody(
        request: Request,
        maxRetries: Int = 3,
        onRetry: (attempt: Int) -> Unit = {},
        diagnosticLabel: String? = null,
    ): String {
        var attempt = 0
        // From the first attempt on, so that the pauses between attempts count as the waiting they are.
        val firstStartedNanos = System.nanoTime()
        while (true) {
            val startedNanos = System.nanoTime()
            diagnosticLabel?.let {
                DictateHttpLog.info("$it applicationAttempt=${attempt + 1} started")
            }
            try {
                return executeOnce(request).also {
                    diagnosticLabel?.let { label ->
                        DictateHttpLog.info(
                            "$label applicationAttempt=${attempt + 1} completedMs=${elapsedMillis(startedNanos)}",
                        )
                    }
                }
            } catch (e: CancellationException) {
                // The caller (stop button, issue #192) cancelled: [executeOnce] already aborted the
                // OkHttp call so no more of the response is downloaded and no tokens are wasted waiting.
                // Propagate instead of mapping to a retryable error.
                throw e
            } catch (e: Throwable) {
                val mapped = when (e) {
                    is DictateApiException -> e
                    is IOException -> DictateApiException.fromIo(e)
                    else -> DictateApiException(DictateApiException.Kind.UNKNOWN, e.message, e)
                }
                diagnosticLabel?.let { label ->
                    DictateHttpLog.warn(
                        "$label applicationAttempt=${attempt + 1} failedMs=${elapsedMillis(startedNanos)} " +
                            "kind=${mapped.kind}",
                    )
                }
                // Retries are for errors that come back fast: a refused connection, a reset, a 502, each
                // costing seconds. A request that has already taken as long as one attempt may take has
                // used up the wait the user agreed to, and another attempt only repeats it. A stalled
                // connection used to cost four full timeouts that way, eight minutes at the default (#438).
                // From here the resend chip is the retry, and the user decides whether to wait again.
                val withinBudget = elapsedMillis(firstStartedNanos) < attemptBudgetMillis
                if (mapped.isRetryable && attempt < maxRetries && withinBudget) {
                    attempt++
                    onRetry(attempt + 1) // report the upcoming attempt (2nd, 3rd, …)
                    delay(RETRY_DELAY_MS)
                } else {
                    throw mapped
                }
            }
        }
    }

    /**
     * Single HTTP call, suspending until the response arrives. Uses OkHttp's async [Call.enqueue] so that
     * cancelling the surrounding coroutine (the stop button) actually aborts the in-flight request via
     * [Call.cancel] — otherwise a blocking `execute()` would keep running server-side and the API would
     * still be billed even though the UI already returned to idle (issue #192). Throws
     * [DictateApiException] on non-2xx and [IOException] on transport errors.
     */
    private suspend fun executeOnce(request: Request): String = suspendCancellableCoroutine { cont ->
        val call = client.newCall(request)
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val outcome = runCatching {
                    response.use { resp ->
                        val body = resp.body.string()
                        if (!resp.isSuccessful) {
                            val error = parseError(body)
                            throw regionAware(
                                DictateApiException.fromHttp(
                                    status = resp.code,
                                    message = error?.message ?: body.take(500),
                                    code = error?.code,
                                    type = error?.type,
                                ),
                            )
                        }
                        body
                    }
                }
                if (!cont.isActive) return // cancelled while reading — drop the result
                outcome.fold(
                    onSuccess = { cont.resume(it) },
                    onFailure = { cont.resumeWithException(it) },
                )
            }
        })
    }

    /**
     * Reads a response that succeeded. Decoding happens *after* [executeForBody], outside the catch that
     * maps everything else onto [DictateApiException] — so an answer in an unexpected shape (a gateway's
     * HTML, a field that is suddenly an array) used to leave this client as a raw `SerializationException`
     * and reach the user as "unknown error" with a kotlinx message that never mentions what actually came
     * back (issue #284). Now it says so, and carries the beginning of the body as the detail.
     *
     * Only for bodies we expect to parse; [parseError] keeps its `runCatching`, since probing a body for
     * an error envelope is allowed to come up empty.
     */
    private fun <T> decode(serializer: DeserializationStrategy<T>, body: String): T =
        runCatching { json.decodeFromString(serializer, body) }.getOrElse { cause ->
            throw DictateApiException(
                DictateApiException.Kind.UNKNOWN,
                "Unreadable response from provider: ${body.take(300)}",
                cause,
            )
        }

    /**
     * Extracts the error detail from a non-2xx body. Tries the OpenAI-style `{ "error": { … } }` envelope
     * first, then xAI's flat one, where `error` is the sentence itself, then Soniox's flat
     * `{ error_type, message, status_code }` shape — which also reads Scaleway's gateway errors, flat with
     * a `message` of their own; null if the body is none of them (e.g. plain-text gateways).
     */
    private fun parseError(body: String): ErrorBodyDto? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        // The envelope is read field by field rather than into a typed class. Scaleway's model server puts
        // the HTTP status in `code` as a number (#423), and a String-typed field refused the whole envelope
        // over it — so the user was shown the raw JSON instead of the provider's sentence, and the sentence
        // that said "file size" never reached the classifier as one.
        (root?.get("error") as? JsonObject)?.let { error ->
            fun field(name: String) = (error[name] as? JsonPrimitive)?.contentOrNull
            return ErrorBodyDto(message = field("message"), code = field("code"), type = field("type"))
        }
        // xAI (#435): `{"code":"invalid-argument","error":"Incorrect API key provided. …"}`, the same on
        // `stt`, `models` and `chat/completions` (measured 2026-09-29). Unread, the user was shown that JSON
        // as the detail; the classifier found "api key" in it all the same, which is the only reason a
        // wrong key — a 400 here, not a 401 — was still reported as one. AssemblyAI answers in the same
        // shape without the `code` and gains its sentence too. Scaleway's gateway has a string `error` as
        // well, but it is a label ("FORBIDDEN") next to a `message` of its own, read further down.
        (root?.get("error") as? JsonPrimitive)
            ?.takeIf { it.isString && it.content.isNotBlank() && root["message"] == null }
            ?.let { sentence ->
                return ErrorBodyDto(message = sentence.content, code = (root["code"] as? JsonPrimitive)?.contentOrNull)
            }
        // AssemblyAI's LLM Gateway: `{"code":400,"message":"invalid request body","metadata":{"errors":[…]}}`.
        // The sentence alone names no field; the list under metadata does, so it travels with the message.
        val gatewayErrors = ((root?.get("metadata") as? JsonObject)?.get("errors") as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { e -> e.isNotBlank() } }
            .orEmpty()
        val flatMessage = (root?.get("message") as? JsonPrimitive)?.contentOrNull
        if (flatMessage != null && gatewayErrors.isNotEmpty()) {
            return ErrorBodyDto(
                message = flatMessage + ": " + gatewayErrors.joinToString("; "),
                code = (root["code"] as? JsonPrimitive)?.contentOrNull,
            )
        }
        return runCatching {
            val soniox = json.decodeFromString(SonioxErrorDto.serializer(), body)
            if (soniox.message.isNullOrBlank() && soniox.errorType.isNullOrBlank()) {
                null
            } else {
                ErrorBodyDto(message = soniox.message, code = soniox.errorType, type = soniox.errorType)
            }
        }.getOrNull()
    }

    private fun extractErrorMessage(body: String): String? = parseError(body)?.message

    /**
     * The longest one attempt may take: the same whole-call budget [buildClient] gives OkHttp. It is the
     * user's Request timeout for a dictation and the import's own, longer one for a shared file (#337).
     * [executeForBody] starts no further attempt once a request has been going for this long (#438).
     */
    private val attemptBudgetMillis: Long
        get() = TimeUnit.SECONDS.toMillis(config.callTimeoutSeconds ?: config.timeoutSeconds)

    internal fun buildClient(): OkHttpClient {
        val timeout = Duration.ofSeconds(config.timeoutSeconds)
        val builder = OkHttpClient.Builder()
            // The only budget that covers the whole journey, so the only one a long upload can exhaust
            // while everything is working perfectly (issue #337). Per-operation limits stay below.
            .callTimeout(Duration.ofMillis(attemptBudgetMillis))
            // Connection establishment needs a short budget per route. Uploading a long recording and
            // waiting for the model keep the full configured call/read/write timeout below.
            .connectTimeout(NETWORK_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            // OkHttp 5 Happy Eyeballs races IPv6/IPv4 routes 250 ms apart and keeps the first winner.
            .fastFallback(true)
            .readTimeout(timeout)
            .writeTimeout(timeout)
            .eventListenerFactory { call -> HttpCallDiagnostics.listenerFor(call.request()) }
        config.proxy?.let { proxy ->
            builder.proxy(proxy.toJavaProxy())
            if (proxy.type == Proxy.Type.HTTP && proxy.hasCredentials) {
                builder.proxyAuthenticator { _, response ->
                    response.request.newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(proxy.username!!, proxy.password!!))
                        .build()
                }
            }
            // SOCKS proxy authentication is not handled here (OkHttp limitation). Add a
            // java.net.Authenticator if SOCKS-with-credentials support is ever required.
        }
        if (config.trustUserCerts) {
            applyUserCertTrust(builder)
        }
        return builder.build()
    }

    /**
     * Makes this client trust user-installed CA certificates as well as system ones (issue #137).
     * Android's default trust manager (API 24+) honours only system CAs, but the `AndroidCAStore`
     * keystore exposes the combined system + user trust anchors, so we build an [X509TrustManager]
     * from it and install it on this client only. Best-effort: if the platform store is unavailable
     * for any reason, the default (system-CAs-only) trust configuration stays in place.
     */
    private fun applyUserCertTrust(builder: OkHttpClient.Builder) {
        runCatching {
            val keyStore = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
            val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: return@runCatching
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf(trustManager), null)
            }
            builder.sslSocketFactory(sslContext.socketFactory, trustManager)
        }
    }

    /**
     * What to call [file] on the wire. Both of these used to be extension keyed tables of their own,
     * disagreeing with each other and with a third one below; [AudioContainer] reads the actual bytes
     * and answers all three (issue #322).
     */
    private fun guessAudioMediaType(file: File): MediaType = audioMimeTypeOf(file).toMediaType()

    private fun guessAudioFormat(file: File): String = audioFormatOf(file)

    private fun base64EncodeFile(file: File): String {
        val out = Base64StringOutput(base64Capacity(file.length()))
        file.inputStream().use { input ->
            Base64.getEncoder().wrap(out).use { base64 ->
                input.copyTo(base64)
            }
        }
        return out.toString()
    }

    private fun base64Capacity(length: Long): Int {
        if (length <= 0L) return 16
        if (length >= (Int.MAX_VALUE.toLong() / 4L) * 3L) return Int.MAX_VALUE
        return (((length + 2L) / 3L) * 4L).toInt()
    }

    private class Base64StringOutput(initialCapacity: Int) : OutputStream() {
        private val builder = StringBuilder(initialCapacity)

        override fun write(b: Int) {
            builder.append((b and 0xff).toChar())
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            var i = offset
            val end = offset + length
            while (i < end) {
                builder.append((buffer[i].toInt() and 0xff).toChar())
                i++
            }
        }

        override fun toString(): String = builder.toString()
    }

    @Serializable
    private data class ChatCompletionRequestDto(
        val model: String,
        val messages: List<MessageDto>,
        val temperature: Double? = null,
        @SerialName("max_tokens") val maxTokens: Int? = null,
        // Omitted when null (encodeDefaults = false), so non-reasoning models are unaffected (issue #141).
        @SerialName("reasoning_effort") val reasoningEffort: String? = null,
        val fallbacks: List<FallbackDto>? = null,
    )

    @Serializable
    private data class FallbackDto(val model: String)

    @Serializable
    private data class MessageDto(val role: String, val content: String)

    @Serializable
    private data class ChatCompletionResponseDto(
        val choices: List<ChoiceDto> = emptyList(),
        val usage: UsageDto? = null,
    )

    @Serializable
    private data class ChoiceDto(
        val message: ResponseMessageDto? = null,
        /** Why the model stopped — `length` names a truncated (and therefore empty) answer (#284). */
        @SerialName("finish_reason") val finishReason: String? = null,
    )

    @Serializable
    private data class ResponseMessageDto(
        /** Plain text, or a list of chunks from Mistral's reasoning models (`thinking`, then `text`); read as [text]. */
        val content: JsonElement? = null,
        /**
         * The model's thinking, when the gateway hands it over. OpenRouter and most OpenAI-compatible
         * gateways call it `reasoning`, the DeepSeek-shaped ones `reasoning_content`.
         *
         * **Looked at, never used.** Thinking is not an answer and must never reach the user's text field;
         * it is here for one job only, telling apart the two ways a completion comes back empty (#304).
         * Hence [thought], a yes/no — the text is deliberately never extracted, so there is nothing to
         * accidentally commit.
         *
         * Typed as [JsonElement] and not [String] for the same reason it is only ever read as a boolean: a
         * gateway that answers with a *structured* reasoning (an array of blocks, say) would otherwise fail
         * the parse of the whole response, including every perfectly good answer that carries one.
         */
        val reasoning: JsonElement? = null,
        @SerialName("reasoning_content") val reasoningContent: JsonElement? = null,
    ) {
        /** The answer itself, without any thinking. */
        val text: String
            get() = when (content) {
                is JsonPrimitive -> content.contentOrNull.orEmpty()
                is JsonArray -> content.filter { it.chunkType() == "text" }
                    .joinToString("") { ((it as JsonObject)["text"] as? JsonPrimitive)?.contentOrNull.orEmpty() }
                else -> ""
            }

        /** Whether the model thought out loud, whatever shape the gateway put that in. */
        val thought: Boolean
            get() = reasoning.hasContent() || reasoningContent.hasContent() ||
                (content as? JsonArray).orEmpty().any { it.chunkType() == "thinking" }

        private fun JsonElement.chunkType(): String? = ((this as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull

        private fun JsonElement?.hasContent(): Boolean = when (this) {
            null, JsonNull -> false
            is JsonPrimitive -> content.isNotBlank()
            is JsonArray -> isNotEmpty()
            is JsonObject -> isNotEmpty()
        }
    }

    @Serializable
    private data class UsageDto(
        @SerialName("prompt_tokens") val promptTokens: Long = 0,
        @SerialName("completion_tokens") val completionTokens: Long = 0,
    )

    @Serializable
    private data class TranscriptionJsonRequestDto(
        val model: String,
        @SerialName("input_audio") val inputAudio: InputAudioDto,
        val language: String? = null,
        val temperature: Double? = null,
    )

    @Serializable
    private data class InputAudioDto(val data: String, val format: String)

    // Single-call multimodal chat request (issue #130): chat/completions with array content carrying a
    // text instruction + an input_audio part. `encodeDefaults = false` keeps the unused nullable out.
    @Serializable
    private data class ChatAudioRequestDto(
        val model: String,
        val messages: List<ChatAudioMessageDto>,
        // 0 → deterministic, accurate transcription (mirrors the Gemini generateContent path); max_tokens
        // is intentionally left unset so a long dictation is never truncated.
        val temperature: Double? = null,
    )

    @Serializable
    private data class ChatAudioMessageDto(
        val role: String,
        val content: List<ContentPartDto>,
    )

    @Serializable
    private data class ContentPartDto(
        val type: String,
        val text: String? = null,
        @SerialName("input_audio") val inputAudio: InputAudioDto? = null,
    )

    @Serializable
    private data class TranscriptionResponseDto(val text: String = "")

    /**
     * Mistral's answer with segment timestamps. Its own class rather than a field on
     * [TranscriptionResponseDto], which every OpenAI-shaped server shares: one of them sending a
     * `segments` list of some other shape must never be able to break the plain text.
     */
    @Serializable
    private data class MistralSegmentsDto(val segments: List<TimedSegmentDto> = emptyList())

    @Serializable
    private data class TimedSegmentDto(
        val text: String = "",
        val start: Double? = null,
        val end: Double? = null,
        @SerialName("speaker_id") val speakerId: String? = null,
    )

    @Serializable
    private data class ElevenLabsWordsDto(val words: List<ElevenLabsWordDto> = emptyList())

    @Serializable
    private data class ElevenLabsWordDto(
        val text: String = "",
        /** `word`, `spacing` or `audio_event`. */
        val type: String = "word",
        val start: Double? = null,
        val end: Double? = null,
        @SerialName("speaker_id") val speakerId: String? = null,
    )

    // --- Deepgram / AssemblyAI DTOs (issue #143) ---

    @Serializable
    private data class DeepgramResponseDto(val results: DeepgramResultsDto? = null)

    @Serializable
    private data class DeepgramResultsDto(val channels: List<DeepgramChannelDto> = emptyList())

    /** The `utterances` Deepgram adds with `utterances=true`, read apart from the transcript itself. */
    @Serializable
    private data class DeepgramUtterancesDto(val results: DeepgramUtteranceListDto? = null)

    @Serializable
    private data class DeepgramUtteranceListDto(val utterances: List<DeepgramUtteranceDto> = emptyList())

    @Serializable
    private data class DeepgramUtteranceDto(
        val start: Double = 0.0,
        val end: Double = 0.0,
        val transcript: String = "",
        val speaker: Int? = null,
    )

    @Serializable
    private data class DeepgramChannelDto(val alternatives: List<DeepgramAlternativeDto> = emptyList())

    @Serializable
    private data class DeepgramAlternativeDto(val transcript: String = "")

    @Serializable
    private data class DeepgramModelsDto(val stt: List<DeepgramModelDto> = emptyList())

    @Serializable
    private data class DeepgramModelDto(
        @SerialName("canonical_name") val canonicalName: String = "",
        /** Whether the model serves file uploads. Defaults to true so a changed catalog can't empty the list. */
        val batch: Boolean = true,
    )

    @Serializable
    private data class AssemblyUploadDto(@SerialName("upload_url") val uploadUrl: String)

    @Serializable
    private data class AssemblyCreateDto(
        @SerialName("audio_url") val audioUrl: String,
        // `speech_model` (singular) is deprecated; the current API takes a `speech_models` array (#143).
        @SerialName("speech_models") val speechModels: List<String>? = null,
        @SerialName("language_code") val languageCode: String? = null,
        @SerialName("language_detection") val languageDetection: Boolean? = null,
        @SerialName("speaker_labels") val speakerLabels: Boolean? = null,
        @SerialName("keyterms_prompt") val keytermsPrompt: List<String>? = null,
    )

    @Serializable
    private data class AssemblyTranscriptDto(
        val id: String = "",
        val status: String = "",
        val text: String? = null,
        val error: String? = null,
    )

    /** One entry per speaker turn, only with `speaker_labels`; times in milliseconds. */
    @Serializable
    private data class AssemblyUtterancesDto(val utterances: List<AssemblyUtteranceDto>? = null)

    @Serializable
    private data class AssemblyUtteranceDto(
        val speaker: String? = null,
        val text: String = "",
        val start: Long = 0,
        val end: Long = 0,
        val words: List<AssemblyWordDto> = emptyList(),
    )

    @Serializable
    private data class AssemblyWordDto(
        val text: String = "",
        val start: Long = 0,
        val end: Long = 0,
    )

    @Serializable
    private data class AssemblySyncConfigDto(
        @SerialName("language_codes") val languageCodes: List<String>? = null,
        @SerialName("keyterms_prompt") val keytermsPrompt: List<String>? = null,
    )

    @Serializable
    private data class AssemblySyncResponseDto(val text: String = "")

    @Serializable
    private data class GladiaUploadDto(@SerialName("audio_url") val audioUrl: String)

    @Serializable
    private data class GladiaLanguageConfigDto(val languages: List<String>)

    @Serializable
    private data class GladiaCreateDto(
        @SerialName("audio_url") val audioUrl: String,
        val model: String? = null,
        @SerialName("language_config") val languageConfig: GladiaLanguageConfigDto? = null,
        @SerialName("custom_vocabulary") val customVocabulary: Boolean? = null,
        @SerialName("custom_vocabulary_config") val customVocabularyConfig: GladiaVocabularyConfigDto? = null,
    )

    /** Plain strings; Gladia also takes objects with intensity and pronunciations, which nobody here sets. */
    @Serializable
    private data class GladiaVocabularyConfigDto(val vocabulary: List<String>)

    @Serializable
    private data class GladiaJobDto(
        val id: String = "",
        @SerialName("result_url") val resultUrl: String? = null,
        val status: String = "",
        @SerialName("error_code") val errorCode: Int? = null,
        val result: GladiaResultDto? = null,
    )

    @Serializable
    private data class GladiaResultDto(val transcription: GladiaTranscriptionDto? = null)

    @Serializable
    private data class GladiaTranscriptionDto(@SerialName("full_transcript") val fullTranscript: String = "")

    // --- Azure Fast Transcription DTOs (issue #349, see transcribeAzure) ---

    /**
     * The `definition` form part. Everything optional is nullable so `encodeDefaults = false` leaves it
     * out entirely; `enabled` and `model` carry no default precisely so they are always written.
     */
    @Serializable
    private data class AzureDefinitionDto(
        val locales: List<String>? = null,
        val enhancedMode: AzureEnhancedModeDto,
        val phraseList: AzurePhraseListDto? = null,
    )

    @Serializable
    private data class AzureEnhancedModeDto(
        val enabled: Boolean,
        val model: String,
        val modelOptions: AzureModelOptionsDto? = null,
    )

    @Serializable
    private data class AzureModelOptionsDto(val transcribeStyle: String)

    @Serializable
    private data class AzurePhraseListDto(val phrases: List<String>)

    /**
     * `combinedPhrases` is the whole transcript, and `phrases` the same words cut into timed pieces —
     * so the second is a fallback for a response shaped in a way the first does not cover, never an
     * addition to it.
     */
    @Serializable
    private data class AzureTranscriptionDto(
        val combinedPhrases: List<AzurePhraseTextDto> = emptyList(),
        val phrases: List<AzurePhraseTextDto> = emptyList(),
    )

    @Serializable
    private data class AzurePhraseTextDto(val text: String = "")

    /**
     * The transcript out of an Azure response.
     *
     * `combinedPhrases` is not one entry per response: Azure returns one per channel, and with
     * diarization or a language switch one per speaker or language too. A dictation is mono and
     * undiarized, so in practice there is exactly one — but reading `first()` would silently drop
     * half of a code-switched sentence, which is a thing MAI is specifically good at.
     */
    private fun azureTranscriptOf(response: AzureTranscriptionDto): String {
        val combined = response.combinedPhrases.joinToTranscript()
        return combined.ifEmpty { response.phrases.joinToTranscript() }
    }

    private fun List<AzurePhraseTextDto>.joinToTranscript(): String =
        mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }.joinToString(" ")

    // --- Gemini native generateContent DTOs (see transcribeGeminiGenerateContent) ---

    @Serializable
    private data class GeminiGenerateRequestDto(
        val contents: List<GeminiContentDto>,
        val generationConfig: GeminiGenerationConfigDto? = null,
    )

    @Serializable
    private data class GeminiContentDto(
        // Defaulted so the same shape parses the response, where a blocked candidate may omit `parts`.
        val parts: List<GeminiPartDto> = emptyList(),
        val role: String? = null,
    )

    @Serializable
    private data class GeminiPartDto(
        val text: String? = null,
        // Gemini's proto-JSON accepts the snake_case `inline_data` on input; responses only carry `text`.
        @SerialName("inline_data") val inlineData: GeminiInlineDataDto? = null,
    )

    @Serializable
    private data class GeminiInlineDataDto(
        @SerialName("mime_type") val mimeType: String,
        val data: String,
    )

    @Serializable
    private data class GeminiGenerationConfigDto(val temperature: Double? = null)

    @Serializable
    private data class GeminiGenerateResponseDto(
        val candidates: List<GeminiCandidateDto> = emptyList(),
    )

    @Serializable
    private data class GeminiCandidateDto(val content: GeminiContentDto? = null)

    // --- Gemini Interactions DTOs (dedicated STT models, see transcribeGeminiInteractions) ---
    // REST speaks snake_case in both directions here, unlike the camelCase generateContent surface above.

    @Serializable
    private data class GeminiInteractionRequestDto(
        val model: String,
        val input: List<GeminiInteractionInputDto>,
        @SerialName("generation_config") val generationConfig: GeminiInteractionConfigDto? = null,
    )

    @Serializable
    private data class GeminiInteractionInputDto(
        val type: String,
        val data: String,
        @SerialName("mime_type") val mimeType: String,
    )

    @Serializable
    private data class GeminiInteractionConfigDto(
        @SerialName("transcription_config") val transcriptionConfig: GeminiTranscriptionConfigDto,
    )

    @Serializable
    private data class GeminiTranscriptionConfigDto(
        val mode: GeminiTranscriptionModeDto,
        @SerialName("language_codes") val languageCodes: List<String>? = null,
        @SerialName("custom_vocabulary") val customVocabulary: List<String>? = null,
    )

    @Serializable
    private data class GeminiTranscriptionModeDto(val type: String)

    @Serializable
    private data class GeminiInteractionResponseDto(
        val steps: List<GeminiInteractionStepDto> = emptyList(),
        // Convenience field the SDKs synthesize; treated as a bonus, never as the source (see [transcriptOf]).
        @SerialName("output_text") val outputText: String? = null,
    )

    @Serializable
    private data class GeminiInteractionStepDto(
        val type: String? = null,
        val content: List<GeminiInteractionContentDto> = emptyList(),
    )

    @Serializable
    private data class GeminiInteractionContentDto(
        val type: String? = null,
        val text: String? = null,
    )

    @Serializable
    private data class ModelsResponseDto(val data: List<ModelEntryDto> = emptyList())

    // Each provider exposes audio-input capability differently in its /models response (verified against
    // the live APIs): OpenRouter under `architecture.input_modalities`, Groq as top-level
    // `input_modalities`/`output_modalities`, Mistral via a `capabilities` object. OpenAI and Gemini
    // report no modality info at all. See [isAudioInputChatModel] (issue #130/#132).
    @Serializable
    private data class ModelEntryDto(
        val id: String,
        val architecture: ArchitectureDto? = null, // OpenRouter
        @SerialName("input_modalities") val inputModalities: List<String>? = null, // Groq (top-level)
        @SerialName("output_modalities") val outputModalities: List<String>? = null, // Groq (top-level)
        val capabilities: CapabilitiesDto? = null, // Mistral
    )

    @Serializable
    private data class ArchitectureDto(
        @SerialName("input_modalities") val inputModalities: List<String> = emptyList(),
        // OpenRouter reports output modalities too; a dedicated STT model outputs "transcription" (#157).
        @SerialName("output_modalities") val outputModalities: List<String> = emptyList(),
    )

    @Serializable
    private data class CapabilitiesDto(
        val audio: Boolean = false,
        @SerialName("completion_chat") val completionChat: Boolean = false,
    )

    // --- Soniox async REST DTOs (see transcribeSonioxAsync) ---

    @Serializable
    private data class SonioxFileDto(val id: String)

    @Serializable
    private data class SonioxCreateDto(
        val model: String,
        @SerialName("file_id") val fileId: String,
        @SerialName("language_hints") val languageHints: List<String>? = null,
        /** A plain string, or the object form with `text` and `terms` (docs read 2026-12-10). */
        val context: JsonElement? = null,
    )

    @Serializable
    private data class SonioxTranscriptionDto(
        val id: String = "",
        val status: String = "",
        @SerialName("error_message") val errorMessage: String? = null,
    )

    @Serializable
    private data class SonioxTranscriptDto(val text: String = "")

    @Serializable
    private data class SonioxModelsDto(val models: List<SonioxModelDto> = emptyList())

    @Serializable
    private data class SonioxModelDto(
        val id: String,
        @SerialName("transcription_mode") val transcriptionMode: String = "",
    )

    @Serializable
    private data class SonioxErrorDto(
        @SerialName("error_type") val errorType: String? = null,
        val message: String? = null,
    )

    private data class ErrorBodyDto(
        val message: String? = null,
        // OpenAI-style machine-readable hints (e.g. code = "invalid_api_key", type = "insufficient_quota").
        // Whatever primitive the provider sent, as text — Scaleway's `400` arrives here as "400".
        val code: String? = null,
        val type: String? = null,
    )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val RETRY_DELAY_MS = 3000L
        internal const val OPENROUTER_TRANSCRIPTION_MAX_RETRIES = 0
        private const val OPENROUTER_TRANSCRIPTION_TEMPERATURE = 0.0
        internal const val NETWORK_CONNECT_TIMEOUT_SECONDS = 8L
        private val HTTP_CLIENTS = ConcurrentHashMap<HttpClientKey, OkHttpClient>()

        private data class HttpClientKey(
            val timeoutSeconds: Long,
            // Part of the key, not an afterthought: clients are cached and shared, so leaving it out
            // would hand the import the two-minute client the keyboard built first — or the other way
            // round (issue #337).
            val callTimeoutSeconds: Long?,
            val proxy: ProxyConfig?,
            val trustUserCerts: Boolean,
        )

        private fun sharedClientFor(key: HttpClientKey, build: () -> OkHttpClient): OkHttpClient {
            HTTP_CLIENTS[key]?.let { return it }
            val created = build()
            return HTTP_CLIENTS.putIfAbsent(key, created) ?: created
        }

        private fun elapsedMillis(startedNanos: Long): Long =
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos)

        private fun sanitizeForLog(value: String): String =
            value.replace('\r', '_').replace('\n', '_').take(160)

        /**
         * Endpoint+model+effort triples a provider refused (#184/#186), each with what goes out in its
         * place — a value the provider named, or null for no field. Remembered for the process lifetime so
         * the substitute goes out up-front and a rewording does not cost a doubled request every time.
         */
        private val reasoningEffortSubstitutes =
            java.util.Collections.synchronizedMap(HashMap<String, String?>())

        /** Every effort value this client knows of, least thinking first. */
        private val EFFORT_SCALE = listOf("none", "minimal", "low", "medium", "high", "xhigh", "max")

        /**
         * The value to ask again with after [rejected] was refused: the one nearest to it among those the
         * refusal names as supported, the lower one on a tie. Null when the refusal names none, or when
         * [rejected] is a value of the user's own that sits nowhere on [EFFORT_SCALE] — then the field is
         * left out, as it always was.
         *
         * The list is the provider's own answer, which is why it is read rather than assumed. Asked on
         * 2026-10-16, OpenAI refused `minimal` on gpt-6-luna with "Supported values are: 'none', 'low',
         * 'medium', 'high', and 'xhigh'.", and `none` as well as `minimal` on gpt-6.1-sol, whose list starts
         * at 'low'. Leaving the field out instead had turned a request for the least thinking into the
         * model's default, medium — the opposite of what was asked for.
         */
        internal fun nearestSupportedEffort(rejected: String, message: String?): String? {
            val want = EFFORT_SCALE.indexOf(rejected.trim().lowercase())
            // Only what follows the phrase: the refusal quotes the field and the rejected value first.
            val at = message?.indexOf("supported values", ignoreCase = true) ?: -1
            if (want < 0 || at < 0) return null
            val supported = Regex("""'([A-Za-z]+)'""").findAll(message!!.substring(at))
                .map { EFFORT_SCALE.indexOf(it.groupValues[1].lowercase()) }
                .filter { it >= 0 && it != want }
                .toList()
            val nearest = supported.minWithOrNull(compareBy({ kotlin.math.abs(it - want) }, { it }))
            return nearest?.let { EFFORT_SCALE[it] }
        }

        /**
         * The effort a retry asks for after a model answered with nothing but thinking (#304).
         *
         * "low" and not "minimal": minimal is effectively a gpt-5 word — Ollama rejected it outright in
         * #186 — while every model that speaks this dialect at all understands "low". A floor that the
         * provider refuses would turn the one useful retry into a second failure.
         */
        private const val THINKING_FLOOR = "low"

        /** Efforts with nothing left below them, so a retry would only repeat the same request. */
        private val THINKING_AT_FLOOR = setOf("low", "minimal", "none", "off")

        /** Soniox / AssemblyAI async polling: interval between status checks and the overall budget. */
        private const val SONIOX_POLL_INTERVAL_MS = 1500L
        private const val SONIOX_POLL_TIMEOUT_MS = 300_000L

        /** Answer budget for AssemblyAI's LLM Gateway, whose own default (1000 tokens) is too short. */
        private const val ASSEMBLY_GATEWAY_MAX_TOKENS = 16_000

        /** Gateway providers that are off until the account switches them on (assemblyai.com/docs/llm-gateway/providers). */
        private val ASSEMBLY_GATEWAY_OPT_IN_PROVIDERS = setOf("fireworks", "digital_ocean", "typesafe", "inception_labs")

        /** The gateway's words when the account (a free one) may not use its models at all. */
        private const val ASSEMBLY_GATEWAY_NO_ACCESS = "does not have access to this LLM Gateway model"

        /** The plain retry's budget: well inside every model's limit, still far above the gateway's 1000. */
        private const val ASSEMBLY_GATEWAY_PLAIN_MAX_TOKENS = 8_000

        /** The Gladia model that needs a pinned language (see [transcribeGladia]). */
        private const val GLADIA_SOLARIA_3 = "solaria-3"

        /** Transcription APIs with no model-list endpoint; listModels() returns curated ids (#143). */
        private val NO_MODELS_CATALOG_APIS = setOf(
            TranscriptionApi.ELEVENLABS_MULTIPART,
            TranscriptionApi.ASSEMBLYAI_ASYNC,
            TranscriptionApi.GLADIA_ASYNC,
            // Azure has a models endpoint the resource key opens, but it lists the wrong namespace —
            // per-locale custom-speech base models, none of which `enhancedMode.model` accepts. See
            // [ProviderRegistry.AZURE], which carries the measurement (#349).
            TranscriptionApi.AZURE_FAST_TRANSCRIPTION,
        )

        /**
         * The Azure Speech API version that introduced `enhancedMode` — the switch that selects MAI —
         * so it is not a version to keep current but the one this wire format is (read 2026-09-09).
         */
        private const val AZURE_API_VERSION = "2025-10-15"

        /** Azure's readable style: fillers, false starts and self-corrections dropped. See [transcribeAzure]. */
        private const val AZURE_TRANSCRIBE_STYLE_CLEAN = "clean"

        /**
         * Sentence-ending marks in the scripts this app dictates in — Latin, CJK, Arabic and Devanagari
         * — plus the ellipsis, which ends one just as firmly.
         */
        private val SENTENCE_END = Regex("[.!?。！？؟।…]+\\s+")

        /** The marks of [SENTENCE_END] one by one, for asking how a piece of text closes. */
        private const val SENTENCE_MARKS = ".!?。！？؟।…"

        /** The full-width marks among them: CJK punctuation that ends a sentence and never sits in a name. */
        private const val FULL_WIDTH_SENTENCE_MARKS = "。！？"

        /**
         * [text] from after the last sentence that ended inside it, or all of [text] when none did.
         *
         * The rule a term obeys and a sentence does not: a name has no full stop with a space behind
         * it. See [vocabularyFromPrompt], which is the only caller and carries the reasoning.
         */
        internal fun afterLastSentenceEnd(text: String): String =
            SENTENCE_END.findAll(text).lastOrNull()?.let { text.substring(it.range.last + 1) } ?: text

        /**
         * The bias term one comma-separated [piece] of a style hint holds, or null when it holds a
         * sentence instead. See [vocabularyFromPrompt], the only caller.
         *
         * [afterLastSentenceEnd] finds a term *behind* a sentence, which is where the glossary sits. It
         * cannot help when nothing is behind it: with no custom words the whole hint is the sample
         * sentence, `"Hallo. Vielen Dank."`, and its last sentence came through as the two-word term
         * `Vielen Dank.` — a bias phrase on every dictation with a pinned language and an empty glossary,
         * for Azure and Google before xAI's `keyterm` (#435) would have made it three. So what is left is
         * a sentence when it closes with a sentence mark and either followed one (the cut happened —
         * Thai and Lao write their thanks as one "word") or runs to several words, and whenever it holds
         * a full-width mark, which no name does. `Dr.` and `z.B.` stay terms; a name of several words
         * ending in a stop — `Acme Inc.` — is the price, and the rest of the glossary is not.
         */
        internal fun vocabularyTermOf(piece: String): String? {
            val whole = piece.trim()
            val term = afterLastSentenceEnd(whole).trim()
            if (term.isEmpty() || term.any { it in FULL_WIDTH_SENTENCE_MARKS }) return null
            val closes = term.last() in SENTENCE_MARKS
            val followedOne = term.length < whole.length
            return term.takeUnless { closes && (followedOne || term.contains(' ')) }
        }

        /**
         * The code to send xAI as `language`, or null to send none (issue #435).
         *
         * On xAI the field does not steer recognition — "the model transcribes speech in any of these
         * languages regardless of the language parameter" — it switches on number formatting, for the
         * 25 languages listed in [XAI_FORMATTING_LANGUAGES]. A code outside that list is not sent: nobody
         * has measured whether it is refused or ignored, and the transcript is the same either way, so
         * there is nothing to win by finding out on somebody's dictation. The region goes (`pt-BR` is
         * `pt`), and the app's Tagalog, `tl` in Whisper's catalog, is the Filipino xAI calls `fil`.
         */
        internal fun xaiLanguage(language: String?): String? {
            val base = language
                ?.takeIf { it.isNotEmpty() && it != "detect" }
                ?.substringBefore('-')
                ?.lowercase()
                ?: return null
            return (if (base == "tl") "fil" else base).takeIf { it in XAI_FORMATTING_LANGUAGES }
        }

        /** xAI's formatting languages, from the speech-to-text guide's table (read 2026-09-29). */
        private val XAI_FORMATTING_LANGUAGES = setOf(
            "ar", "cs", "da", "nl", "en", "fil", "fr", "de", "hi", "id", "it", "ja", "ko",
            "mk", "ms", "fa", "pl", "pt", "ro", "ru", "es", "sv", "th", "tr", "vi",
        )

        /** xAI's documented limit per `keyterm` (up to 100 of them, which [vocabularyFromPrompt] already caps). */
        private const val XAI_KEYTERM_MAX_CHARS = 50

        /** Statuses a provider answers a request body it will not take with; see [transcribe]. */
        private val KEYTERM_REFUSED_STATUSES = setOf(400, 422)

        private const val LIVE_CHECK_TIMEOUT_MS = 8_000L

        /** Statuses a region answers a model with that it does not serve; see [regionAware]. */
        private val MODEL_REFUSED_STATUSES = setOf(400, 403, 404, 422)

        /** A query value, with spaces as `%20` rather than the form encoding's `+`. */
        private fun urlEncode(value: String): String =
            java.net.URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

        /**
         * The single language to pin for Azure, or null to let MAI detect it.
         *
         * MAI's language table is written in bare codes (`de`, `zh`, `yue`) and its own example pins
         * `["en"]`, while the app offers `zh-CN`/`zh-TW`/`yue-CN`/`yue-HK` for the providers that tell
         * those apart. Sending a code the table does not hold is worse than sending none, so the region
         * is dropped rather than passed on — MAI transcribes Chinese either way, and the script it
         * writes is not something this field decides.
         */
        internal fun azureLocale(language: String?): String? = language
            ?.takeIf { it.isNotEmpty() && it != "detect" }
            ?.substringBefore('-')
            ?.takeIf { it.isNotEmpty() }

        /**
         * Whether [model] takes `modelOptions.transcribeStyle`.
         *
         * Microsoft documents the option for MAI-Transcribe-2 alone, and says nothing about the 1.5
         * generation either way. Phrased as "everything except the older generations" rather than a
         * list of one, so a future MAI-Transcribe-3 inherits it instead of quietly losing the clean
         * transcript that is the point of this provider.
         */
        internal fun azureSupportsTranscribeStyle(model: String): Boolean {
            val normalized = model.trim().lowercase()
            return !normalized.startsWith("mai-transcribe-1")
        }

        /** Builds a client from a registry [preset] plus the user's key/proxy. */
        fun from(
            preset: ProviderPreset,
            apiKey: String,
            baseUrlOverride: String? = null,
            proxy: ProxyConfig? = null,
            useChatAudio: Boolean = false,
            trustUserCerts: Boolean = false,
            /** Per-read/write limit, which also caps how long the model may stay silent — see [ProviderConfig.timeoutSeconds]. */
            timeoutSeconds: Long = ProviderConfig.DEFAULT_TIMEOUT_SECONDS,
            /** Whole-call budget where the default two minutes is too short — see [ProviderConfig.callTimeoutSeconds]. */
            callTimeoutSeconds: Long? = null,
        ): OpenAiCompatibleClient = OpenAiCompatibleClient(
            ProviderConfig(
                baseUrl = baseUrlOverride ?: preset.baseUrl,
                apiKey = apiKey,
                extraHeaders = preset.extraHeaders,
                proxy = proxy,
                timeoutSeconds = timeoutSeconds,
                callTimeoutSeconds = callTimeoutSeconds,
                transcriptionApi = preset.transcriptionApi,
                useChatAudio = useChatAudio,
                trustUserCerts = trustUserCerts,
                curatedModels = (preset.curatedTranscriptionModels + preset.curatedChatModels).distinct(),
                chatFallbackModel = preset.chatFallbackModel,
                providerId = preset.id,
            )
        )
    }
}
