/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.widget

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.dictate.data.notes.DictateNotesStore
import dev.patrickgold.florisboard.dictate.recognition.RecognitionActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Diktieren" on the diktat widget: an invisible screen that opens the voice popup ([RecognitionActivity])
 * and keeps what comes back as a note and on the clipboard, the same as a note dictated with the button.
 *
 * It exists because the home screen is no text field: the popup normally hands its text to whoever opened
 * it, and here that is this screen. Cancelling the popup closes it without a note.
 */
class WidgetDictateActivity : ComponentActivity() {

    private val recognize = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val text = noteText(
            result.resultCode == RESULT_OK,
            result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS),
        )
        if (text == null) {
            finish()
            return@registerForActivityResult
        }
        val app = applicationContext
        runCatching {
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("diktat", text))
        }
        lifecycleScope.launch {
            // The note is written even if the screen goes away first: it is the only copy besides the clipboard.
            withContext(NonCancellable + Dispatchers.IO) { DictateNotesStore.add(app, text) }
            Toast.makeText(app, R.string.widget__note_saved, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // After a rotation the popup is still open and its result still comes here: start it only once.
        if (savedInstanceState == null) {
            recognize.launch(
                Intent(this, RecognitionActivity::class.java).setAction(RecognizerIntent.ACTION_RECOGNIZE_SPEECH),
            )
        }
    }

    companion object {
        /** The text to keep from the popup's answer, or null when there is none (cancelled, empty). */
        fun noteText(ok: Boolean, results: List<String>?): String? =
            if (!ok) null else results?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
