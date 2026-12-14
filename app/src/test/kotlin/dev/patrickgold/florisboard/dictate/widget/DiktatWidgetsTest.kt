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

import dev.patrickgold.florisboard.dictate.widget.DiktatWidgets.Kind
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class DiktatWidgetsTest {
    @Test
    fun `usual phone sizes get their own layout`() {
        assertEquals(Kind.ROW, DiktatWidgets.layoutFor(360, 80)) // 4x1
        assertEquals(Kind.SMALL, DiktatWidgets.layoutFor(170, 170)) // 2x2
        assertEquals(Kind.MEDIUM, DiktatWidgets.layoutFor(360, 170)) // 4x2
        assertEquals(Kind.MEDIUM, DiktatWidgets.layoutFor(360, 250)) // 4x3
        assertEquals(Kind.MEDIUM, DiktatWidgets.layoutFor(260, 170))
        assertEquals(Kind.KEY, DiktatWidgets.layoutFor(280, 80)) // too narrow for the row with four keys
        assertEquals(Kind.LARGE, DiktatWidgets.layoutFor(360, 360)) // 4x4
    }

    @Test
    fun `narrow sizes fall back to the single key`() {
        assertEquals(Kind.KEY, DiktatWidgets.layoutFor(170, 80)) // 2x1
        assertEquals(Kind.KEY, DiktatWidgets.layoutFor(110, 300))
        assertEquals(Kind.KEY, DiktatWidgets.layoutFor(80, 40))
        assertEquals(Kind.SMALL, DiktatWidgets.layoutFor(170, 360)) // 2x4
    }

    @Test
    fun `a size not reported yet keeps the row`() {
        assertEquals(Kind.ROW, DiktatWidgets.layoutFor(0, 0))
        assertEquals(Kind.LARGE, DiktatWidgets.layoutFor(0, 0, Kind.LARGE))
    }

    @Test
    fun `each entry of the widget list starts with its own layout`() {
        assertEquals(listOf(Kind.ROW, Kind.SMALL, Kind.MEDIUM, Kind.LARGE), DiktatWidgets.Entry.entries.map { it.kind })
    }

    @Test
    fun `widget layouts use only views a home screen widget may show`() {
        // A launcher refuses a RemoteViews layout with any other view ("Widget konnte nicht hinzugefügt werden"),
        // a plain <View> spacer included.
        val allowed = setOf("LinearLayout", "FrameLayout", "ImageView", "TextView")
        val layouts = File("src/main/res/layout").listFiles { f -> f.name.startsWith("widget_diktat") }.orEmpty()
        assertTrue(layouts.size >= 4)
        layouts.forEach { file ->
            val tags = Regex("<([A-Za-z.]+)").findAll(file.readText()).map { it.groupValues[1] }.toSet()
            assertTrue(allowed.containsAll(tags), "${file.name}: ${tags - allowed}")
        }
    }
}
