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

import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.app.apptheme.FlorisAppTheme
import dev.patrickgold.florisboard.dictate.DiagLog
import dev.patrickgold.florisboard.dictate.DictateController
import dev.patrickgold.florisboard.dictate.ui.AudioReactiveCloudOrbView
import dev.patrickgold.florisboard.dictate.ui.CloudPalette
import androidx.compose.ui.graphics.toArgb

/**
 * The classic voice-input popup — `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (issue #67). Many keyboards
 * and apps launch this intent for their mic button (rather than binding [DictateRecognitionService]), so
 * this covers the broad case. Styled like Dictate itself: the audio-reactive cloud orb over an accent
 * glow, on the app's theme. It records + transcribes through the shared [RecognitionSession] and returns
 * the text via [RecognizerIntent.EXTRA_RESULTS]; the caller inserts it.
 */
class RecognitionActivity : ComponentActivity() {

    private var session: RecognitionSession? = null
    private var orb: AudioReactiveCloudOrbView? = null
    private var finished = false
    private var callerIsKeyboard = false

    /** The words so far, while realtime transcription streams (empty in batch mode or with "only when stopping"). */
    private val liveText = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagLog.i(
            "VoicePopup",
            "open caller=${callingPackage} state=${DictateController.state.value.javaClass.simpleName} " +
                "extras=${intent?.extras?.keySet()?.sorted()?.joinToString(",") { it.substringAfterLast('.') }}",
        )
        callerIsKeyboard = RecognitionInsertFallback.isKeyboard(this, callingPackage)
        val cloud = AudioReactiveCloudOrbView(this)
        orb = cloud
        // The same cloud as the floating button, in the palette chosen for it.
        val orbPrefs by FlorisPreferenceStore
        runCatching { orbPrefs.dictate.floatingButtonColor.get() }.getOrNull()?.let {
            cloud.setColors(CloudPalette.forColor(it.toArgb()))
        }
        // Ended with a tap, never by a pause: thinking for a moment must not send half a sentence.
        session = RecognitionSession(applicationContext, host, endOnSilence = false).also { it.start() }

        setContent {
            val prefs by FlorisPreferenceStore
            // Read once — theme/accent don't change during the few seconds this popup is open (and this
            // avoids the jetpref collectAsState clashing by name with the runtime one used for the flows).
            val theme = remember { prefs.other.settingsTheme.get() }
            val accent = remember { prefs.other.accentColor.get() }
            FlorisAppTheme(theme) {
                RecognitionPopup(cloud, accent)
            }
        }
    }

    @Composable
    private fun RecognitionPopup(cloud: AudioReactiveCloudOrbView, accent: Color) {
        val state by DictateController.state.collectAsState()
        val level by DictateController.audioLevel.collectAsState()

        val statusRes = when (state) {
            is DictateController.UiState.Transcribing, is DictateController.UiState.Rewording ->
                R.string.dictate__voice_input_transcribing
            // Before the recorder runs (audio focus, a Bluetooth headset switching to its microphone):
            // "listening" here made people start talking into a microphone that was not open yet.
            is DictateController.UiState.Idle -> R.string.dictate__voice_input_preparing
            else -> R.string.dictate__voice_input_listening
        }
        val orbMode = when (state) {
            is DictateController.UiState.Transcribing, is DictateController.UiState.Rewording ->
                AudioReactiveCloudOrbView.Mode.THINKING
            is DictateController.UiState.Error -> AudioReactiveCloudOrbView.Mode.ERROR
            else -> AudioReactiveCloudOrbView.Mode.LISTENING
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { cancelAndFinish() },
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(32.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 3.dp,
                shadowElevation = 16.dp,
                modifier = Modifier
                    .padding(32.dp)
                    // Tap the card/orb to send now; auto-stop on silence still applies.
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                    ) { session?.stop() },
            ) {
                Column(
                    modifier = Modifier.padding(start = 32.dp, top = 28.dp, end = 32.dp, bottom = 40.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(200.dp)) {
                        // Accent halo behind the orb.
                        Box(
                            modifier = Modifier
                                .size(200.dp)
                                .clip(RoundedCornerShape(100.dp))
                                .background(
                                    Brush.radialGradient(
                                        colors = listOf(accent.copy(alpha = 0.35f), Color.Transparent),
                                    ),
                                ),
                        )
                        AndroidView(
                            factory = { cloud },
                            modifier = Modifier.size(150.dp),
                            update = {
                                it.setMode(orbMode)
                                it.setLevel(level)
                            },
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = stringResource(statusRes),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = stringResource(R.string.dictate__voice_input_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    // Realtime: what has been understood so far, the latest words in view. The field itself
                    // is behind this popup; the finished text goes there when it closes.
                    val live = liveText.value
                    if (live.isNotBlank()) {
                        Spacer(Modifier.height(14.dp))
                        Text(
                            text = if (live.length > LIVE_TEXT_MAX) "…" + live.takeLast(LIVE_TEXT_MAX) else live,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 5,
                            overflow = TextOverflow.Clip,
                        )
                    }
                }
            }
        }
    }

    private val host = object : RecognitionSession.Host {
        override fun onPartial(text: String) {
            liveText.value = text.trim()
        }

        override fun onResults(text: String) {
            DiagLog.i("VoicePopup", "results len=${text.length} finished=$finished")
            if (finished) return
            finished = true
            // Like Google's recognizer: the text plus one confidence per entry. Callers that read the
            // scores without checking for them get nothing to insert when the array is missing.
            val data = Intent()
                .putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, arrayListOf(text))
                .putExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES, floatArrayOf(1f))
            // RecognizerIntent: the PendingIntent is the *alternative* to the activity result. A caller that
            // passed one and also waits for a result would otherwise get the text twice.
            if (deliverViaPendingIntent(data)) setResult(RESULT_OK) else setResult(RESULT_OK, data)
            if (callerIsKeyboard) RecognitionInsertFallback.watch(applicationContext, text, callingPackage)
            finish()
        }

        override fun onError(code: Int) {
            DiagLog.i("VoicePopup", "error code=$code finished=$finished")
            if (finished) return
            finished = true
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    /**
     * A caller may ask for the result through a [PendingIntent][android.app.PendingIntent]
     * ([RecognizerIntent.EXTRA_RESULTS_PENDINGINTENT]) instead of the activity result, typically one that
     * is not an activity itself. Returns whether the results went out that way.
     */
    private fun deliverViaPendingIntent(data: Intent): Boolean {
        val extras = intent?.extras ?: return false
        val pending = androidx.core.os.BundleCompat.getParcelable(
            extras,
            RecognizerIntent.EXTRA_RESULTS_PENDINGINTENT,
            android.app.PendingIntent::class.java,
        ) ?: return false
        val fillIn = Intent(data)
        androidx.core.os.BundleCompat.getParcelable(
            extras,
            RecognizerIntent.EXTRA_RESULTS_PENDINGINTENT_BUNDLE,
            Bundle::class.java,
        )?.let { fillIn.putExtras(it) }
        return runCatching { pending.send(this, RESULT_OK, fillIn) }
            .onSuccess { DiagLog.i("VoicePopup", "results sent via PendingIntent") }
            .onFailure { DiagLog.i("VoicePopup", "PendingIntent failed: ${it.javaClass.simpleName}") }
            .isSuccess
    }

    private fun cancelAndFinish() {
        DiagLog.i("VoicePopup", "cancelled by tap outside or back finished=$finished")
        if (finished) return
        finished = true
        session?.cancel()
        setResult(RESULT_CANCELED)
        finish()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        cancelAndFinish()
    }

    override fun onDestroy() {
        if (!finished) session?.cancel()
        session = null
        orb?.stop()
        orb = null
        super.onDestroy()
    }

    private companion object {
        /** Characters of live text shown in the popup: the tail, so the newest words stay visible. */
        const val LIVE_TEXT_MAX = 220
    }
}
