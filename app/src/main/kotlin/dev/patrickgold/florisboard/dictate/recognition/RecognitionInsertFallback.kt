/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.recognition

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.inputmethod.InputMethodManager
import dev.patrickgold.florisboard.dictate.DiagLog
import dev.patrickgold.florisboard.dictate.overlay.DictateAccessibilityService
import dev.patrickgold.florisboard.dictate.transcriptSeparatorBefore
import kotlin.concurrent.thread

/**
 * Makes sure a dictation started from a keyboard's mic key ends up in the field.
 *
 * [RecognitionActivity] hands the text back as its activity result, and the keyboard is supposed to insert
 * it. SwiftKey received a correct result and inserted nothing (diagnostics log 2026-12-01: `results len=129`,
 * then no text). When the keyboard leaves the field untouched, diktat writes the text in itself through its
 * accessibility service, the same way the floating button does.
 *
 * It only steps in when all of this holds: the caller is an enabled keyboard (an app using the popup for a
 * search, say, keeps the text for itself), the accessibility service runs, a text field that is not a
 * password field has the focus again, and neither the platform reports text added since the result went
 * out nor the field already ends with the dictation. A keyboard that does insert, only later than
 * [FIRST_CHECK_MS], would get the text twice; Google's and SwiftKey's own voice input insert within a few
 * hundred milliseconds.
 *
 * A keyboard seen leaving the text alone is remembered, and the next time diktat writes as soon as the
 * field has the focus back ([KNOWN_FIRST_CHECK_MS]) instead of giving it the full wait again: with SwiftKey
 * that wait was about 1.5 s on every dictation. One that is seen inserting is forgotten again.
 *
 * The text gets the same separator the floating button puts in front of a dictation (a space after a word,
 * none after a line break), since the keyboard that would have joined it is not doing so.
 */
object RecognitionInsertFallback {
    /** Give the keyboard this long to insert the text itself. */
    private const val FIRST_CHECK_MS = 1_500L

    /** The same for a keyboard already seen not to insert: only long enough for the field to be back. */
    private const val KNOWN_FIRST_CHECK_MS = 300L

    private const val PREFS = "diktat_recognition"
    private const val KEY_NON_INSERTING = "keyboards_without_insert"

    /** Stop waiting for a focused field after this long. */
    private const val LAST_CHECK_MS = 4_000L
    private const val POLL_MS = 250L

    /** How much of the dictation's end must be found before the cursor to count as already inserted. */
    private const val TAIL_CHARS = 24

    /** Whether [packageName] is one of the enabled input methods (keyboards). */
    fun isKeyboard(context: Context, packageName: String?): Boolean {
        if (packageName.isNullOrEmpty()) return false
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return false
        return runCatching { imm.enabledInputMethodList.any { it.packageName == packageName } }.getOrDefault(false)
    }

    /** Called right after the result went to the keyboard; checks back and inserts [text] when it did not. */
    fun watch(context: Context, text: String, caller: String?) {
        if (text.isBlank()) return
        if (!DictateAccessibilityService.isRunning) {
            DiagLog.i("InsertFallback", "skipped: accessibility service off (caller=$caller)")
            return
        }
        val appContext = context.applicationContext
        val known = caller != null && caller in nonInserting(appContext)
        val firstCheckMs = if (known) KNOWN_FIRST_CHECK_MS else FIRST_CHECK_MS
        val since = SystemClock.uptimeMillis()
        val handler = Handler(Looper.getMainLooper())
        lateinit var check: () -> Unit
        check = check@{
            val elapsed = SystemClock.uptimeMillis() - since
            if (DictateAccessibilityService.anyTextAddedSince(since)) {
                DiagLog.i("InsertFallback", "keyboard inserted the text after ${elapsed} ms")
                remember(appContext, caller, inserts = true)
                return@check
            }
            if (elapsed < firstCheckMs || !DictateAccessibilityService.editableFocused.value) {
                if (elapsed >= LAST_CHECK_MS) {
                    DiagLog.i("InsertFallback", "gave up: no text field focused after ${elapsed} ms")
                } else {
                    handler.postDelayed({ check() }, POLL_MS)
                }
                return@check
            }
            // Off the main thread, like the floating button's writes: reading the field and the verified
            // write can wait up to ~1.3 s, and the accessibility events the write is checked against are
            // delivered on the main thread — blocking it would also hold back that very evidence.
            thread(name = "diktat-insert-fallback") {
                if (DictateAccessibilityService.focusedFieldIsPassword()) {
                    DiagLog.i("InsertFallback", "skipped: password field")
                    return@thread
                }
                val before = DictateAccessibilityService.textBeforeCursor(text.length + 16)
                if (before != null && alreadyThere(before, text)) {
                    DiagLog.i("InsertFallback", "text already in the field (no text event)")
                    remember(appContext, caller, inserts = true)
                    return@thread
                }
                val lead = appContext.transcriptSeparatorBefore(before?.takeLast(1), text)
                val ok = DictateAccessibilityService.injectText(lead + text, verify = true)
                remember(appContext, caller, inserts = false)
                DiagLog.i(
                    "InsertFallback",
                    "keyboard did not insert; diktat inserted len=${text.length} ok=$ok " +
                        "after ${SystemClock.uptimeMillis() - since} ms (known=$known)",
                )
            }
        }
        handler.postDelayed({ check() }, POLL_MS)
    }

    private fun nonInserting(context: Context): Set<String> = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet(KEY_NON_INSERTING, emptySet())
            ?.toSet().orEmpty()
    }.getOrDefault(emptySet())

    /** Notes whether [caller] inserted the result itself this time. */
    private fun remember(context: Context, caller: String?, inserts: Boolean) {
        if (caller.isNullOrEmpty()) return
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val current = prefs.getStringSet(KEY_NON_INSERTING, emptySet())?.toSet().orEmpty()
            val next = if (inserts) current - caller else current + caller
            if (next != current) prefs.edit().putStringSet(KEY_NON_INSERTING, next).apply()
        }
    }

    /** Whether [fieldBeforeCursor] already ends with [text], ignoring case and spacing. Pure, for tests. */
    internal fun alreadyThere(fieldBeforeCursor: String, text: String): Boolean {
        val field = normalize(fieldBeforeCursor)
        val tail = normalize(text).takeLast(TAIL_CHARS)
        return tail.isNotEmpty() && field.contains(tail)
    }

    private fun normalize(s: String): String = s.lowercase().filter { !it.isWhitespace() }
}
