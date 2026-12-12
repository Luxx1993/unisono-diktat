/*
 * Copyright (C) 2026 Luxx1993 (diktat)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.main

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WhatsNewTest {
    private val all = listOf(WhatsNewEntry(1, 0, 0), WhatsNewEntry(2, 0, 0), WhatsNewEntry(3, 0, 0))

    @Test
    fun `a fresh install is shown nothing`() {
        assertTrue(WhatsNew.pending(seen = -1, freshInstall = true, all = all).isEmpty())
    }

    @Test
    fun `an existing install that never decided is shown everything, newest first`() {
        assertEquals(listOf(3, 2, 1), WhatsNew.pending(seen = -1, freshInstall = false, all = all).map { it.id })
    }

    @Test
    fun `only entries newer than the last seen one`() {
        assertEquals(listOf(3), WhatsNew.pending(seen = 2, freshInstall = false, all = all).map { it.id })
        assertTrue(WhatsNew.pending(seen = 3, freshInstall = false, all = all).isEmpty())
        // Once decided, a later update announces its entries even to an install made at that build.
        assertEquals(listOf(3), WhatsNew.pending(seen = 2, freshInstall = true, all = all).map { it.id })
    }

    @Test
    fun `fresh means installed at this build or not yet marked`() {
        assertTrue(WhatsNew.isFreshInstall("0.0.0", "6.4.0+abc"))
        assertTrue(WhatsNew.isFreshInstall("6.4.0+abc", "6.4.0+abc"))
        assertFalse(WhatsNew.isFreshInstall("6.4.0+old", "6.4.0+abc"))
    }

    @Test
    fun `ids are unique and the registry is not empty`() {
        val ids = WhatsNew.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue(ids.isNotEmpty())
    }
}
