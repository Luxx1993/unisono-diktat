/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.recognition

import android.content.Context
import android.speech.SpeechRecognizer
import dev.patrickgold.florisboard.dictate.DictateController
import dev.patrickgold.florisboard.dictate.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * One voice-input request (issue #67), shared by both entry points — the system [DictateRecognitionService]
 * and the [RecognitionActivity]. It drives the normal recording/transcription pipeline via
 * [DictateController] (which routes output through [RecognitionSink] → [RecognitionBridge]) and adds the
 * one thing those entry points need on top: **endpointing** — deciding when to stop recording.
 *
 * Recording stops on the first of:
 *  - the user going quiet for [END_SILENCE_MS] after speech was detected (amplitude-based, via
 *    [DictateController.audioLevel]),
 *  - the caller calling [stop] (e.g. a "done" button / `onStopListening`),
 *  - [NO_SPEECH_TIMEOUT_MS] with no speech at all (→ [SpeechRecognizer.ERROR_SPEECH_TIMEOUT]),
 *  - the [MAX_RECORDING_MS] hard cap.
 *
 * All host callbacks are invoked on the main thread. Terminal outcomes ([Host.onResults]/[Host.onError])
 * fire exactly once.
 */
class RecognitionSession(
    private val appContext: Context,
    private val host: Host,
    /** The caller's field is a password or incognito field: keep the dictation out of the history (#383). */
    private val sensitiveField: Boolean = false,
    /**
     * True: stop by itself after [END_SILENCE_MS] of quiet once speech was heard, as a system recognizer
     * is expected to (callers of [DictateRecognitionService] may never say stop). False, for the popup
     * the user ends with a tap: pauses to think never end the recording; the silence is cut out before
     * the upload instead ("Stille kürzen"). Only the generous [UserEndedLimits] still apply.
     */
    private val endOnSilence: Boolean = true,
) {
    /** Receives lifecycle + result callbacks; the service maps these to its `RecognitionService.Callback`,
     *  the activity updates its UI and returns an activity result. Only [onResults]/[onError] are required. */
    interface Host {
        fun onBeginningOfSpeech() {}
        fun onEndOfSpeech() {}
        fun onRmsChanged(rmsdB: Float) {}
        fun onPartial(text: String) {}
        fun onResults(text: String)
        fun onError(code: Int)
    }

    private val noSpeechTimeoutMs = if (endOnSilence) NO_SPEECH_TIMEOUT_MS else UserEndedLimits.NO_SPEECH_TIMEOUT_MS
    private val maxRecordingMs = if (endOnSilence) MAX_RECORDING_MS else UserEndedLimits.MAX_RECORDING_MS

    private val buffer = StringBuilder()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private var watchdog: Job? = null
    private var beginningSent = false
    private var stopping = false
    private var completed = false

    /**
     * A stop that came while the controller was still starting the recorder (audio focus, a Bluetooth
     * headset switching to its microphone). [DictateController.stopRecognition] only stops a running
     * recording, so a tap in that moment used to be lost: the watchdog was cancelled, later taps were
     * ignored as "already stopping", and the recording ran on with no limit. Now the watchdog delivers
     * the stop as soon as the recorder runs.
     */
    private var stopWhenRecording = false

    fun start() {
        DiagLog.i("Recognition", "session start host=${host.javaClass.name.substringAfterLast('.')}")
        RecognitionBridge.register(this)
        DictateController.startRecognition(appContext, sensitiveField)
        watchdog = scope.launch {
            val startedMs = System.currentTimeMillis()
            var speechStarted = false
            var lastLoudMs = 0L
            var loudPolls = 0
            // Poll the level rather than collecting it: audioLevel is a StateFlow, and once the user goes
            // quiet it settles on a constant value (exactly 0f) and stops emitting — so a collect-driven
            // check would freeze exactly when the silence timer needs to run.
            while (isActive && !completed && !stopping) {
                if (stopWhenRecording && DictateController.state.value is DictateController.UiState.Recording) {
                    DiagLog.i("Recognition", "deferred stop delivered")
                    stop(); return@launch
                }
                val level = DictateController.audioLevel.value
                val now = System.currentTimeMillis()
                host.onRmsChanged(level * 10f - 2f) // rough dB-ish for the caller's level meter
                if (level < SPEECH_LEVEL && !speechStarted) {
                    loudPolls = 0 // in a row, so three separate clicks do not add up to speech
                } else if (level >= SPEECH_LEVEL) {
                    loudPolls++
                    // Speech, not a click: a single loud sample (the key tap, the popup opening, a cough)
                    // used to start the 3-second end timer, which then stopped the recording before the
                    // user had said a word (diagnostics log 2026-12-01: 4 s, "no spoken audio").
                    if (!speechStarted && loudPolls >= SPEECH_MIN_POLLS) {
                        speechStarted = true
                        markBeginning()
                    }
                    lastLoudMs = now
                }
                val elapsed = now - startedMs
                when {
                    endOnSilence && speechStarted && now - lastLoudMs >= END_SILENCE_MS -> {
                        DiagLog.i("Recognition", "auto-stop after silence")
                        stop(); return@launch
                    }
                    !speechStarted && elapsed >= noSpeechTimeoutMs -> {
                        DiagLog.i("Recognition", "no speech detected for ${noSpeechTimeoutMs / 1000} s (level never reached $SPEECH_LEVEL)")
                        failAndCancel(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                        return@launch
                    }
                    elapsed >= maxRecordingMs -> {
                        DiagLog.i("Recognition", "stopped at the ${maxRecordingMs / 60_000} min limit")
                        stop(); return@launch
                    }
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    /**
     * Re-sends the audio kept from a failed attempt instead of capturing a new one (issue #409), so the
     * voice-input surfaces can offer the retry the keyboard's error chip already has. No endpointing
     * watchdog runs — nothing is being recorded — and the outcome still arrives through [onOutcome], so
     * the host sees the same callbacks a spoken attempt produces. Returns false when nothing is kept.
     */
    fun resend(): Boolean {
        RecognitionBridge.register(this)
        if (!DictateController.resendRecognition(appContext)) {
            RecognitionBridge.unregister(this)
            return false
        }
        // The recording is already over; a host drawing a level meter must not be left waiting for speech.
        host.onEndOfSpeech()
        return true
    }

    /** Stop capturing and transcribe; the outcome arrives asynchronously via [onOutcome]. */
    fun stop() {
        DiagLog.i("Recognition", "session stop stopping=$stopping completed=$completed")
        if (stopping || completed) return
        if (!recorderStarted()) {
            // Too early: nothing records yet. Keep the watchdog, it stops the recording once it runs.
            stopWhenRecording = true
            return
        }
        stopping = true
        watchdog?.cancel()
        host.onEndOfSpeech()
        DictateController.stopRecognition(appContext)
    }

    /** Whether this request got past the start: recording now, or already transcribing what was recorded. */
    private fun recorderStarted(): Boolean = when (DictateController.state.value) {
        is DictateController.UiState.Recording,
        is DictateController.UiState.Transcribing,
        is DictateController.UiState.Rewording -> true
        else -> false
    }

    /** Abandon the recording without transcribing (the caller cancelled / went away). */
    fun cancel() {
        DiagLog.i("Recognition", "session cancel completed=$completed")
        if (completed) return
        completed = true
        watchdog?.cancel()
        scope.cancel()
        RecognitionBridge.unregister(this)
        DictateController.cancelRecognition()
    }

    // --- RecognitionBridge callbacks -------------------------------------------------------------

    internal fun onResultText(text: String) {
        DiagLog.i("Recognition", "result text len=${text.length}")
        buffer.append(text)
    }

    internal fun onPartialText(text: String) {
        if (completed) return
        markBeginning()
        host.onPartial(text)
    }

    internal fun onOutcome(outcome: String) {
        DiagLog.i("Recognition", "outcome=$outcome bufferLen=${buffer.length} completed=$completed")
        if (completed) return
        completed = true
        watchdog?.cancel()
        scope.cancel()
        RecognitionBridge.unregister(this)
        when (outcome) {
            "success" -> {
                val text = buffer.toString().trim()
                if (text.isNotEmpty()) host.onResults(text) else host.onError(SpeechRecognizer.ERROR_NO_MATCH)
            }
            "noSpeech", "promptEcho" -> host.onError(SpeechRecognizer.ERROR_NO_MATCH)
            "apiError" -> host.onError(SpeechRecognizer.ERROR_NETWORK)
            "cancelled" -> Unit // the caller aborted; nothing to deliver
            else -> host.onError(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    private fun markBeginning() {
        if (!beginningSent) {
            beginningSent = true
            host.onBeginningOfSpeech()
        }
    }

    private fun failAndCancel(code: Int) {
        if (completed) return
        completed = true
        watchdog?.cancel()
        scope.cancel()
        RecognitionBridge.unregister(this)
        DictateController.cancelRecognition()
        host.onError(code)
    }

    companion object {
        /** How often the endpointing watchdog samples the level (the controller updates it every 50 ms). */
        private const val POLL_INTERVAL_MS = 100L

        /** Audio level (0..1, from [DictateController.audioLevel]) above which we count "speech". */
        private const val SPEECH_LEVEL = 0.10f

        /** Loud samples (of [POLL_INTERVAL_MS] each) needed before the level counts as speech. */
        private const val SPEECH_MIN_POLLS = 3

        /** Auto-stop this long after the user stops speaking (endpointing). */
        private const val END_SILENCE_MS = 3_000L

        /** If nothing is ever said, give up after this long. */
        private const val NO_SPEECH_TIMEOUT_MS = 8_000L

        /** Hard cap on a single recognition recording (3 minutes). */
        private const val MAX_RECORDING_MS = 180_000L
    }

    /** Limits for a recording the user ends with a tap (`endOnSilence = false`). */
    private object UserEndedLimits {
        /** A popup opened by mistake must not record forever: nothing said for this long ends it. */
        const val NO_SPEECH_TIMEOUT_MS = 30_000L

        /** Hard cap, as for the floating button's long dictations (10 minutes). */
        const val MAX_RECORDING_MS = 600_000L
    }
}
