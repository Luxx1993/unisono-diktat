/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoSpeechRefusalTest {
    @Test
    fun `ElevenLabs refusing a silent file counts as no speech`() {
        assertTrue(
            DictateController.isNoSpeechRefusal(
                "language_detection cannot be performed on files with no spoken audio.",
            ),
        )
    }

    @Test
    fun `real failures do not`() {
        assertFalse(DictateController.isNoSpeechRefusal("Bad gateway"))
        assertFalse(DictateController.isNoSpeechRefusal("invalid api key"))
        assertFalse(DictateController.isNoSpeechRefusal(null))
    }
}
