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

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.patrickgold.florisboard.BuildConfig
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.app.apptheme.LocalUnisono
import dev.patrickgold.florisboard.app.apptheme.Unisono
import dev.patrickgold.florisboard.lib.util.VersionName
import kotlinx.coroutines.launch
import org.florisboard.lib.compose.stringRes

/** One entry of the "Neu in diktat" pop-up. */
internal data class WhatsNewEntry(val id: Int, val title: Int, val text: Int)

/**
 * What an update brings, told once after it is installed (December 2026).
 *
 * Only what is listed here is announced: a fix gets no entry, so an update with nothing new stays silent.
 * Ids only ever grow, and an entry is never renumbered. The pop-up shows every entry newer than the last
 * one this install has seen; "Neuigkeiten" in the settings shows them all again.
 */
internal object WhatsNew {
    val entries = listOf(
        WhatsNewEntry(1, R.string.whats_new__speakers_title, R.string.whats_new__speakers_text),
        WhatsNewEntry(2, R.string.whats_new__keyterms_title, R.string.whats_new__keyterms_text),
        WhatsNewEntry(3, R.string.whats_new__minutes_title, R.string.whats_new__minutes_text),
        WhatsNewEntry(4, R.string.whats_new__word_list_title, R.string.whats_new__word_list_text),
        WhatsNewEntry(5, R.string.whats_new__account_title, R.string.whats_new__account_text),
        WhatsNewEntry(6, R.string.whats_new__widgets_title, R.string.whats_new__widgets_text),
        WhatsNewEntry(7, R.string.whats_new__widget_pin_title, R.string.whats_new__widget_pin_text),
        WhatsNewEntry(8, R.string.whats_new__voxtral_title, R.string.whats_new__voxtral_text),
        WhatsNewEntry(9, R.string.whats_new__sealed_keys_title, R.string.whats_new__sealed_keys_text),
        WhatsNewEntry(10, R.string.whats_new__mistral_region_title, R.string.whats_new__mistral_region_text),
    )

    val latestId: Int get() = entries.maxOf { it.id }

    /**
     * The entries to show now, newest first. A fresh install has nothing to catch up on, so an install
     * that has never decided ([seen] < 0) and was installed at this very build is shown nothing.
     */
    fun pending(seen: Int, freshInstall: Boolean, all: List<WhatsNewEntry> = entries): List<WhatsNewEntry> =
        if (seen < 0 && freshInstall) emptyList() else all.filter { it.id > seen }.sortedByDescending { it.id }

    /** Installed at this build: the install mark is this version, or not written yet on the first start. */
    fun isFreshInstall(versionOnInstall: String, currentVersion: String = BuildConfig.VERSION_NAME): Boolean =
        versionOnInstall == VersionName.DEFAULT_RAW || versionOnInstall == currentVersion
}

/** Shows the pop-up once when an update brought something listed in [WhatsNew]. */
@Composable
internal fun WhatsNewOnUpdate() {
    val prefs by FlorisPreferenceStore
    val scope = rememberCoroutineScope()
    var shown by remember { mutableStateOf<List<WhatsNewEntry>>(emptyList()) }

    LaunchedEffect(Unit) {
        val seen = prefs.internal.whatsNewSeen.get()
        val pending = WhatsNew.pending(seen, WhatsNew.isFreshInstall(prefs.internal.versionOnInstall.get()))
        if (pending.isEmpty()) {
            // A fresh install starts at the newest entry, so only what comes later is ever announced.
            if (seen < WhatsNew.latestId) prefs.internal.whatsNewSeen.set(WhatsNew.latestId)
        } else {
            shown = pending
        }
    }

    if (shown.isNotEmpty()) {
        WhatsNewDialog(shown) {
            shown = emptyList()
            scope.launch { prefs.internal.whatsNewSeen.set(WhatsNew.latestId) }
        }
    }
}

/** The list itself, newest first: a title and a few sentences each. */
@Composable
internal fun WhatsNewDialog(entries: List<WhatsNewEntry>, onDismiss: () -> Unit) {
    val c = LocalUnisono.current
    UDialog(
        title = stringRes(R.string.whats_new__title),
        onDismiss = onDismiss,
        doneLabel = stringRes(R.string.whats_new__done),
    ) {
        Column(
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            for (entry in entries) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        stringRes(entry.title),
                        style = Unisono.Body.copy(fontWeight = FontWeight.Bold),
                        color = c.textPrimary,
                    )
                    Text(
                        stringRes(entry.text),
                        style = Unisono.Label.copy(lineHeight = 19.sp),
                        color = c.textSecondary,
                    )
                }
            }
        }
    }
}
