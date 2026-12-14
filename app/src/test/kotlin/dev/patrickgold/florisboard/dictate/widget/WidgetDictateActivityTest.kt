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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WidgetDictateActivityTest {
    @Test
    fun `a finished dictation becomes the note, trimmed`() {
        assertEquals("Hallo Welt.", WidgetDictateActivity.noteText(true, listOf("  Hallo Welt.\n")))
    }

    @Test
    fun `a cancelled popup leaves no note, even with text`() {
        assertNull(WidgetDictateActivity.noteText(false, listOf("Hallo")))
    }

    @Test
    fun `no text, empty text or blank text leaves no note`() {
        assertNull(WidgetDictateActivity.noteText(true, null))
        assertNull(WidgetDictateActivity.noteText(true, emptyList()))
        assertNull(WidgetDictateActivity.noteText(true, listOf("   ")))
    }
}
