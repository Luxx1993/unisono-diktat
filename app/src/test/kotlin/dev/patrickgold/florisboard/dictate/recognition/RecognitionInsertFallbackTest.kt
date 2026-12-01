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

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecognitionInsertFallbackTest {
    private val dictation = "Ich komme heute etwas später, weil der Zug ausgefallen ist."

    @Test
    fun `a field ending with the dictation counts as inserted`() {
        assertTrue(RecognitionInsertFallback.alreadyThere("Hallo Anna, $dictation", dictation))
    }

    @Test
    fun `case and spacing changes by the keyboard still count`() {
        val reformatted = "hallo anna,  ich komme heute etwas später, weil der zug  ausgefallen ist. "
        assertTrue(RecognitionInsertFallback.alreadyThere(reformatted, dictation))
    }

    @Test
    fun `a field without the dictation does not`() {
        assertFalse(RecognitionInsertFallback.alreadyThere("Hallo Anna, ", dictation))
        assertFalse(RecognitionInsertFallback.alreadyThere("", dictation))
    }

    @Test
    fun `an empty dictation never counts as found`() {
        assertFalse(RecognitionInsertFallback.alreadyThere("irgendein Text", "   "))
    }
}
