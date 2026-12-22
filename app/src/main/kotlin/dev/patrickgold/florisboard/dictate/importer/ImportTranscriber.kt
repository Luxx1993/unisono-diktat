/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.importer

import android.content.Context
import android.util.Log
import dev.patrickgold.florisboard.app.FlorisPreferenceModel
import dev.patrickgold.florisboard.dictate.DictateLanguages
import dev.patrickgold.florisboard.dictate.TranscriptJoin
import dev.patrickgold.florisboard.dictate.audio.AudioConvert
import dev.patrickgold.florisboard.dictate.audio.AudioDecode
import dev.patrickgold.florisboard.dictate.audio.AudioWav
import dev.patrickgold.florisboard.dictate.audio.AudioSpeedUp
import dev.patrickgold.florisboard.dictate.audio.SpeechGate
import dev.patrickgold.florisboard.dictate.data.prompts.CustomWordList
import dev.patrickgold.florisboard.dictate.data.prompts.DictatePromptDefaults
import dev.patrickgold.florisboard.dictate.dictateProxyConfig
import dev.patrickgold.florisboard.dictate.provider.DictateApiException
import dev.patrickgold.florisboard.dictate.provider.KeytermSupport
import dev.patrickgold.florisboard.dictate.provider.Keyterms
import dev.patrickgold.florisboard.dictate.provider.LocalTranscriptionProvider
import dev.patrickgold.florisboard.dictate.provider.OpenAiCompatibleClient
import dev.patrickgold.florisboard.dictate.provider.ProviderAccount
import dev.patrickgold.florisboard.dictate.provider.ProviderRegistry
import dev.patrickgold.florisboard.dictate.provider.TranscriptionApi
import dev.patrickgold.florisboard.dictate.provider.TranscriptSegment
import dev.patrickgold.florisboard.dictate.provider.TranscriptSegments
import dev.patrickgold.florisboard.dictate.provider.TranscriptionRequest
import dev.patrickgold.florisboard.dictate.provider.TranscriptionResult
import dev.patrickgold.florisboard.dictate.provider.fileTranscriptionModel
import dev.patrickgold.florisboard.dictate.provider.keytermSupport
import dev.patrickgold.florisboard.dictate.provider.supportsSpeakerSegments
import dev.patrickgold.florisboard.dictate.transcriptTighteningSymbols
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Transcribing a file the user shared or picked (issue #301).
 *
 * A sibling of `wear/PhoneTranscriber`, and stateless for the same reason: `DictateController` is a
 * process-wide singleton with one state and one latched output target, so a share screen running
 * through it would fight the keyboard for both — its stop button would cancel our work, and its
 * commit could land in whatever field it happens to be attached to (see #293). The screen writes
 * into no editor at all, so it needs none of that machinery.
 */
object ImportTranscriber {

    private const val LOG_TAG = "DictateImport"

    /** Header plus a little slack, so a chunk that fills its budget still fits after packaging. */
    private const val WAV_OVERHEAD_BYTES = 8 * 1024

    /**
     * Whole-call budget for one piece of an import (issue #337).
     *
     * Fifteen minutes, against two for a dictation, and the difference is not a guess about how slow
     * providers are: a piece may be 25 MB of audio, the per-operation timeouts still catch a dead
     * connection in two minutes, and this screen has visible progress and a cancel button — the
     * reasons a keyboard needs a short leash all point the other way here.
     */
    private const val IMPORT_CALL_TIMEOUT_SECONDS = 900L

    /**
     * How long a provider may stay silent during an import before the connection counts as dead.
     *
     * The call budget above is not enough on its own: while a model works through a piece of audio it
     * sends nothing at all, and that silence is a single read. At the dictation's two minutes, a ten
     * minute piece would be cut off mid-thought however generous the whole-call budget was. Five
     * minutes covers every cloud provider measured so far with room to spare; a self-hosted engine on
     * a slow machine can still outlast it, which is an argument for letting that be configurable
     * rather than for guessing higher here.
     */
    private const val IMPORT_OPERATION_TIMEOUT_SECONDS = 300L

    /** Cache directory holding the copy of the shared file, out of reach of the expiring grant. */
    const val SHARE_DIR = "dictate_share"

    /** Cache directory holding the pieces a long file was cut into. */
    const val PARTS_DIR = "dictate_share_parts"

    class NoSpeechException : Exception()

    /**
     * What an import produced.
     *
     * [segments] are the timed paragraphs with speakers numbered `1`, `2`, … across the whole file;
     * empty when the provider has none to give, and then [text] is the transcript. [speakersSupported]
     * says whether the provider could have given them at all, which is what decides whether the screen
     * explains their absence.
     */
    data class ImportResult(
        val text: String,
        val segments: List<TranscriptSegment>,
        val speakersSupported: Boolean,
    )

    /** One piece of a file and where it starts in it, in seconds. */
    private data class Piece(val file: File, val offsetSeconds: Double)

    /**
     * Throws away everything an import left in the cache.
     *
     * Called when the screen is finished with, because the copy is only ever for this screen —
     * playback, a retry, and the history entry, which keeps a copy of its own in `filesDir`. A shared
     * video can be a hundred megabytes; leaving it lying around until the next cold start (when
     * `FlorisApplication` wipes the cache anyway) is a lot of somebody's storage for nothing.
     */
    fun clearCache(context: Context) {
        runCatching { File(context.cacheDir, SHARE_DIR).deleteRecursively() }
        runCatching { File(context.cacheDir, PARTS_DIR).deleteRecursively() }
    }

    /**
     * Transcribes [audio], splitting it first when it cannot be sent in one piece.
     *
     * [onProgress] names the stage the import is in, so the screen can say which of them is running
     * instead of calling all of it "Preparing…" (issue #337). The stages reported here are the ones
     * this function owns — preparing, uploading, waiting for the answer; the copy before it and the
     * history entry after it belong to the caller. Cancellation is cooperative: the coroutine is
     * checked between pieces, so stopping a ten-part job never costs more than the part in flight.
     *
     * [extraTerms] are this recording's own keyterms, sent after the Wörterbuch's — see [keytermsFor].
     */
    suspend fun transcribe(
        context: Context,
        prefs: FlorisPreferenceModel,
        audio: File,
        onProgress: (ImportProgress) -> Unit = {},
        extraTerms: List<String> = emptyList(),
    ): ImportResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val account = accountFor(prefs)
        val preset = presetFor(account)
        val onDevice = preset.transcriptionApi == TranscriptionApi.LOCAL_ONDEVICE
        val model = modelFor(account, preset)
        // Speakers and timestamps are asked for wherever the provider has them: a shared file is a
        // voice message or a meeting, and for a meeting "who said what, when" is the transcript.
        val speakersSupported = !onDevice &&
            supportsSpeakerSegments(preset.transcriptionApi, baseUrlFor(account, preset), model)
        val terms = keytermsFor(prefs, extraTerms)
        // Where the provider has no field for them, the same glossary the keyboard sends as its prompt.
        val termPrompt = if (keytermSupport(preset.transcriptionApi, baseUrlFor(account, preset), model) ==
            KeytermSupport.PROMPT
        ) {
            DictatePromptDefaults.appendCustomWords(null, terms.joinToString(", "))
        } else {
            null
        }

        // Only announced when it is really about to happen: a short voice note has nothing to unpack,
        // and naming a step that takes no time is how "Preparing…" got its reputation.
        if (preparesFor(audio, account.providerId, onDevice)) {
            onProgress(ImportProgress(ImportStage.PREPARE))
        }
        val pieces = split(appContext, audio, account.providerId, onDevice)
        val parts = ArrayList<String>(pieces.size)
        val pieceSegments = ArrayList<List<TranscriptSegment>>(pieces.size)
        var anySegments = false
        var nextSpeaker = 1
        try {
            for ((index, piece) in pieces.withIndex()) {
                val part = index + 1
                val partCount = pieces.size
                // Reporting the upload as it goes, and the moment its last byte is out the wait for the
                // answer begins — which is the other half of the honesty here: 100 % uploaded is not
                // 100 % transcribed, and saying so is the difference between waiting and wondering.
                val onUpload: ((Long, Long) -> Unit)? = if (onDevice) null else { sent, total ->
                    val stage = if (total > 0L && sent >= total) ImportStage.TRANSCRIBE else ImportStage.UPLOAD
                    onProgress(
                        ImportProgress(
                            stage = stage,
                            fraction = if (stage == ImportStage.UPLOAD && total > 0L) {
                                (sent.toFloat() / total).coerceIn(0f, 1f)
                            } else {
                                null
                            },
                            part = part,
                            partCount = partCount,
                        )
                    )
                }
                onProgress(
                    ImportProgress(
                        stage = if (onDevice) ImportStage.TRANSCRIBE else ImportStage.UPLOAD,
                        fraction = if (onDevice) null else 0f,
                        part = part,
                        partCount = partCount,
                    )
                )
                val result = transcribeOne(
                    appContext, prefs, account, preset, model, piece.file, onDevice, onUpload, speakersSupported,
                    terms, termPrompt,
                )
                val text = result.text.trim()
                if (text.isBlank()) continue
                parts.add(text)
                // Onto the file's clock, and numbered on from the speakers the earlier pieces found.
                val (numbered, next) = TranscriptSegments.numberSpeakers(
                    TranscriptSegments.shift(result.segments, piece.offsetSeconds),
                    first = nextSpeaker,
                )
                nextSpeaker = next
                if (numbered.isNotEmpty()) anySegments = true
                // A piece that came back without segments (its retry dropped them) still has to be in
                // the paragraphs, or the view would quietly leave its words out: one paragraph, no
                // speaker, at the moment the piece starts.
                pieceSegments.add(numbered.ifEmpty { listOf(TranscriptSegment(piece.offsetSeconds, piece.offsetSeconds, null, text)) })
            }
        } finally {
            // Only the pieces we made ourselves; the original belongs to the caller, which still needs
            // it for playback and for the history entry.
            for (piece in pieces) if (piece.file != audio) piece.file.delete()
        }
        // A cut runs through the middle of a sentence, so the next chunk can perfectly well open with the
        // mark that closes the previous one (issue #356).
        val tightening = appContext.transcriptTighteningSymbols()
        val joined = parts
            .fold(StringBuilder()) { acc, part -> TranscriptJoin.appendPiece(acc, part, tightening) }
            .toString()
            .trim()
        if (joined.isEmpty()) throw NoSpeechException()
        ImportResult(
            text = joined,
            segments = if (anySegments) pieceSegments.flatten() else emptyList(),
            speakersSupported = speakersSupported,
        )
    }

    /**
     * Whether [audio] gets decoded and cut before it goes to [providerId] — the preparing step.
     *
     * Lives here rather than in the screen because the conditions are this object's: the upload cap it
     * asks the registry for, and the rule in [split] that decides whether anything has to be unpacked
     * or cut at all.
     */
    fun preparesFor(audio: File, providerId: String, onDevice: Boolean): Boolean = ImportStages.prepares(
        isVideo = ImportStages.looksLikeVideo(audio.name),
        sizeBytes = audio.length(),
        uploadLimitBytes = ProviderRegistry.maxUploadBytes(providerId),
        onDevice = onDevice,
    )

    /**
     * The whole file as one piece, or several written to the cache.
     *
     * Video always goes through the decoder: a provider that accepts audio has no reason to accept an
     * MP4, and the track we want is in there either way.
     */
    private suspend fun split(
        appContext: Context,
        audio: File,
        providerId: String,
        onDevice: Boolean,
    ): List<Piece> {
        val limit = ProviderRegistry.maxUploadBytes(providerId)
        // 0 means "unknown", never "unlimited" — the one trap in this function. An unknown limit is
        // left to the provider to enforce; the error surfaces it.
        val overLimit = limit > 0L && audio.length() > limit
        val isVideo = ImportStages.looksLikeVideo(audio.name)
        // On-device has no upload at all, so nothing has to be cut for size — but a decode is still
        // what the engine wants, and a video still has to be unpacked.
        if (!overLimit && !isVideo) return listOf(Piece(audio, 0.0))
        if (onDevice && !isVideo) return listOf(Piece(audio, 0.0))

        val analysis = SpeechGate.analyze(appContext, audio)
        if (analysis == null) {
            // The VAD could not run (no model, or the decode failed). Nothing is guessed here: a file
            // that is merely large is handed over as it is and the provider decides.
            Log.i(LOG_TAG, "import split: no analysis, passing through (overLimit=$overLimit)")
            return listOf(Piece(audio, 0.0))
        }
        if (!analysis.hasSpeech) return emptyList()

        // Budget in samples, from the byte budget: 16 kHz mono PCM16 is two bytes a sample. Without a
        // known limit the file is only being split because it is a video, so one piece is right.
        val budgetBytes = if (limit > 0L) limit - WAV_OVERHEAD_BYTES else Long.MAX_VALUE
        val maxSamples = if (budgetBytes >= Int.MAX_VALUE.toLong() * 2) Int.MAX_VALUE
        else (budgetBytes / 2).toInt().coerceAtLeast(AudioDecode.TARGET_SAMPLE_RATE)
        val ranges = ImportChunkPlanner.plan(analysis.segments, analysis.samples.size, maxSamples)
        if (ranges.isEmpty()) return emptyList()

        val dir = File(appContext.cacheDir, PARTS_DIR).apply { deleteRecursively(); mkdirs() }
        val out = ArrayList<Piece>(ranges.size)
        for ((i, range) in ranges.withIndex()) {
            val file = File(dir, "part_${i + 1}.wav")
            // Each slice is one unbroken stretch of the decoded track, so its own clock is the file's
            // clock moved by where it starts — which is what puts a timestamp in piece three right.
            if (writeSlice(analysis.samples, analysis.sampleRate, range, file)) {
                out.add(Piece(file, range.first.toDouble() / analysis.sampleRate))
            }
        }
        Log.i(LOG_TAG, "import split: ${out.size} piece(s) from ${audio.length()} bytes, limit=$limit")
        return out.ifEmpty { listOf(Piece(audio, 0.0)) }
    }

    /** Writes one sample range as 16 kHz mono PCM16 WAV. */
    private fun writeSlice(samples: FloatArray, sampleRate: Int, range: IntRange, outFile: File): Boolean =
        AudioWav.write(samples, sampleRate, outFile, listOf(intArrayOf(range.first, range.last + 1)))

    private suspend fun transcribeOne(
        appContext: Context,
        prefs: FlorisPreferenceModel,
        account: ProviderAccount,
        preset: dev.patrickgold.florisboard.dictate.provider.ProviderPreset,
        model: String,
        audio: File,
        onDevice: Boolean,
        onUpload: ((sent: Long, total: Long) -> Unit)?,
        diarize: Boolean,
        keyterms: List<String>,
        termPrompt: String?,
    ): TranscriptionResult {
        // Time compression (issue #272), on the user's own setting and nothing else. It belongs here for
        // the same reason it belongs in the keyboard — every provider bills by duration — except that an
        // import is where the minutes actually add up: a dictation is a sentence, a shared recording is
        // a meeting. It stays off unless it was switched on, because of the three ways this app shortens
        // an upload it is the only one that changes what the model hears.
        //
        // Per piece rather than over the whole file: a piece is bounded by the upload limit, and this
        // decodes what it is given into memory. On-device is skipped exactly as in the dictation path —
        // nothing is billed there, and the trade would be accuracy for nothing.
        val speedPercent = prefs.dictate.audioSpeedUpPercent.get()
        val spedUp = if (!onDevice && speedPercent > AudioSpeedUp.MIN_PERCENT) {
            AudioSpeedUp.process(
                audio,
                File(appContext.cacheDir, "spd_${audio.nameWithoutExtension}.wav"),
                speedPercent / 100f,
            )
        } else {
            null
        }
        val source = spedUp ?: audio
        // The container the user brought is the whole point of this screen, so it is also where a
        // provider is most likely to be handed something it does not take (issue #322). A slice this
        // function made is already WAV and passes straight through; a file small enough to go up whole
        // is whatever the sharing app wrote. On-device decodes anything and needs no conversion.
        val converted = if (onDevice) null else {
            AudioConvert.toAccepted(appContext.cacheDir, source, preset.acceptedAudioContainers)
        }
        try {
            val result = transcribeFile(
                appContext, prefs, account, preset, model, converted ?: source, onDevice, onUpload, diarize,
                keyterms, termPrompt,
            )
            // The provider timed the faster copy; its seconds are worth `rate` of the original's.
            return if (spedUp != null) {
                result.copy(segments = TranscriptSegments.shift(result.segments, 0.0, rate = speedPercent / 100.0))
            } else {
                result
            }
        } finally {
            converted?.let { runCatching { it.delete() } }
            // Never the original: it is the caller's, and the history entry is made from it.
            spedUp?.let { runCatching { it.delete() } }
        }
    }

    private suspend fun transcribeFile(
        appContext: Context,
        prefs: FlorisPreferenceModel,
        account: ProviderAccount,
        preset: dev.patrickgold.florisboard.dictate.provider.ProviderPreset,
        model: String,
        audio: File,
        onDevice: Boolean,
        onUpload: ((sent: Long, total: Long) -> Unit)?,
        diarize: Boolean,
        keyterms: List<String>,
        termPrompt: String?,
    ): TranscriptionResult {
        val request = TranscriptionRequest(
            audioFile = audio,
            model = model,
            onUpload = onUpload,
            language = prefs.dictate.activeInputLanguage.get().takeIf { it != DictateLanguages.DETECT },
            // The same list-shaped hint the keyboard sends (#99), so an import is recognised in the
            // languages the user actually speaks.
            expectedLanguages = DictateLanguages.expectedLanguages(
                activeCode = prefs.dictate.activeInputLanguage.get(),
                selectionRaw = prefs.dictate.inputLanguages.get(),
            ),
            diarize = diarize,
            // The client sends these in the provider's own field and, should the provider refuse the
            // list, asks once more without it.
            keyterms = if (onDevice) emptyList() else keyterms,
            prompt = termPrompt,
        )
        return if (onDevice) {
            LocalTranscriptionProvider(
                LocalTranscriptionProvider.modelDir(appContext, model),
                // Bounded like every other on-device decode (#354), on the same upwards-only terms as the
                // cloud branch below: a piece of a shared file is a bigger job than a dictation, so the
                // default two minutes would cut short work that is going perfectly well.
                timeoutMillis = maxOf(
                    IMPORT_CALL_TIMEOUT_SECONDS,
                    prefs.dictate.requestTimeout.get().toLong(),
                ) * 1000L,
                tighteningSymbols = appContext.transcriptTighteningSymbols(),
            ).transcribe(request)
        } else {
            val client = OpenAiCompatibleClient.from(
                preset,
                account.apiKey,
                baseUrlOverride = baseUrlOverrideFor(account, preset),
                proxy = prefs.dictate.dictateProxyConfig(),
                trustUserCerts = account.trustUserCerts,
                // The user's own limit applies here too, but only upwards: someone who raised it for a
                // slow machine of their own means it here as well, while the default two minutes is
                // shorter than a file this size can honestly need.
                timeoutSeconds = maxOf(
                    IMPORT_OPERATION_TIMEOUT_SECONDS,
                    prefs.dictate.requestTimeout.get().toLong(),
                ),
                callTimeoutSeconds = maxOf(
                    IMPORT_CALL_TIMEOUT_SECONDS,
                    prefs.dictate.requestTimeout.get().toLong(),
                ),
            )
            try {
                client.transcribe(request)
            } catch (e: DictateApiException) {
                // Speakers are an extra, never the price of the transcript: should a provider refuse
                // the diarization fields themselves (a renamed field, a model without it), the same
                // piece is asked for once more as plain text.
                if (!diarize || e.httpStatus !in REFUSED_REQUEST_STATUSES ||
                    e.kind == DictateApiException.Kind.MODEL_NOT_IN_REGION
                ) {
                    throw e
                }
                Log.i(LOG_TAG, "import: diarization refused (${e.httpStatus}), retrying without")
                client.transcribe(request.copy(diarize = false))
            }
        }
    }

    /** HTTP answers that mean "this request is malformed", the ones a request without extras can fix. */
    private val REFUSED_REQUEST_STATUSES = setOf(400, 422)

    /** The base URL this account's requests go to, when it is not the preset's own. */
    private fun baseUrlOverrideFor(
        account: ProviderAccount,
        preset: dev.patrickgold.florisboard.dictate.provider.ProviderPreset,
    ): String? = if (account.isCustom || preset.allowsCustomBaseUrl) {
        account.customBaseUrl.takeIf { it.isNotBlank() }
    } else null

    private fun baseUrlFor(
        account: ProviderAccount,
        preset: dev.patrickgold.florisboard.dictate.provider.ProviderPreset,
    ): String = baseUrlOverrideFor(account, preset) ?: preset.baseUrl

    /**
     * The keyterms a file goes out with: the Wörterbuch, then the recording's own, each once. The
     * Wörterbuch is the global list the keyboard sends too; [extra] is what the screen adds for one file.
     */
    fun keytermsFor(prefs: FlorisPreferenceModel, extra: List<String>): List<String> =
        Keyterms.clean(CustomWordList.parse(prefs.dictate.customWords.get()) + extra)

    /** How the configured provider takes keyterms, for the screen's note under the list. */
    fun keytermSupportFor(prefs: FlorisPreferenceModel): KeytermSupport {
        val account = accountFor(prefs)
        val preset = presetFor(account)
        return keytermSupport(preset.transcriptionApi, baseUrlFor(account, preset), modelFor(account, preset))
    }

    /** The configured transcription model, as a file sends it ([fileTranscriptionModel]). */
    fun modelFor(
        account: ProviderAccount,
        preset: dev.patrickgold.florisboard.dictate.provider.ProviderPreset,
    ): String = fileTranscriptionModel(
        preset.transcriptionApi,
        account.transcriptionModel.ifBlank { preset.defaultTranscriptionModel ?: "" },
        baseUrlFor(account, preset),
    )

    /** The provider this import uses: the one configured for transcription, like every other path. */
    fun accountFor(prefs: FlorisPreferenceModel): ProviderAccount =
        prefs.dictate.providerAccounts.get().getOrEmpty(prefs.dictate.transcriptionProviderId.get())

    fun presetFor(account: ProviderAccount) = when {
        account.isCustom -> ProviderRegistry.custom(account.customBaseUrl, realtime = account.customRealtime)
        else -> ProviderRegistry.byId(account.providerId) ?: ProviderRegistry.OPENAI
    }
}
