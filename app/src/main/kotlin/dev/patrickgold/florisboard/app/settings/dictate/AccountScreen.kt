/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.dictate

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.apptheme.LocalUnisono
import dev.patrickgold.florisboard.app.apptheme.Unisono
import dev.patrickgold.florisboard.app.main.UCard
import dev.patrickgold.florisboard.app.main.UDivider
import dev.patrickgold.florisboard.app.main.UGroupLabel
import dev.patrickgold.florisboard.app.main.UNavRow
import dev.patrickgold.florisboard.app.main.USwitchRow
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.jetpref.datastore.model.collectAsState
import dev.patrickgold.florisboard.app.main.UnisonoPage
import dev.patrickgold.florisboard.dictate.account.KeyVaultCrypto
import dev.patrickgold.florisboard.dictate.account.UnisonoAccount
import dev.patrickgold.florisboard.dictate.account.UnisonoAccount.Problem
import kotlinx.coroutines.launch
import org.florisboard.lib.compose.stringRes

/**
 * The Unisono account: sign in, then keep the API keys in step with Unisono Desktop through the encrypted
 * vault, and the history with Unisono Web and the R1 (text only). Dictionary, styles and settings stay on
 * the phone.
 */
@Composable
fun AccountScreen() = UnisonoPage(
    title = stringRes(R.string.account__title),
    subtitle = stringRes(R.string.account__intro),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by UnisonoAccount.state.collectAsState()

    LaunchedEffect(Unit) {
        UnisonoAccount.load(context)
        UnisonoAccount.clearMessage()
        if (UnisonoAccount.state.value.signedIn) UnisonoAccount.refresh(context)
    }

    Message(state)

    if (!state.signedIn) {
        SignIn(state.busy)
        return@UnisonoPage
    }

    UCard {
        UNavRow(
            title = stringRes(R.string.account__signed_in_as, "email" to state.email.orEmpty()),
            subtitle = stringRes(R.string.account__sign_out_summary),
            trailing = { Text(stringRes(R.string.account__sign_out), style = Unisono.Caption, color = LocalUnisono.current.textSecondary) },
            onClick = { scope.launch { UnisonoAccount.signOut(context) } },
        )
    }

    UGroupLabel(stringRes(R.string.account__keys_title))
    when (state.vault) {
        UnisonoAccount.Vault.UNKNOWN -> Hint(stringRes(R.string.account__keys_loading))
        UnisonoAccount.Vault.NONE -> SetUp(state.busy)
        UnisonoAccount.Vault.LOCKED -> Unlock(state.busy)
        UnisonoAccount.Vault.UNLOCKED -> Unlocked(state)
    }
    HistoryToggle()
    Hint(stringRes(R.string.account__what_syncs))
}

/**
 * The history half of the account (HistorySync): dictations both ways as text, transcripts of Unisono and
 * the R1 in to be read. Needs the history itself, so the switch is off while the history is.
 */
@Composable
private fun HistoryToggle() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs by FlorisPreferenceStore
    val on by prefs.dictate.accountHistorySync.collectAsState()
    val historyOn by prefs.dictate.historyEnabled.collectAsState()
    UGroupLabel(stringRes(R.string.account__history_title))
    UCard {
        USwitchRow(
            title = stringRes(R.string.account__history_sync),
            subtitle = stringRes(
                if (historyOn) R.string.account__history_sync_summary else R.string.account__history_sync_needs_history,
            ),
            checked = on && historyOn,
            enabled = historyOn,
            onCheckedChange = { value ->
                scope.launch {
                    prefs.dictate.accountHistorySync.set(value)
                    if (value) UnisonoAccount.syncHistoryQuietly(context)
                }
            },
        )
    }
}

@Composable
private fun SignIn(busy: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    AccountButton(stringRes(R.string.account__google), primary = true, enabled = !busy) {
        UnisonoAccount.startGoogle(context)
    }
    UGroupLabel(stringRes(R.string.account__or_email))
    Field(email, { email = it }, stringRes(R.string.account__email), keyboard = KeyboardType.Email)
    Field(password, { password = it }, stringRes(R.string.account__password), secret = true)
    AccountButton(
        if (busy) stringRes(R.string.account__wait) else stringRes(R.string.account__sign_in),
        enabled = !busy && email.isNotBlank() && password.isNotEmpty(),
    ) {
        scope.launch { UnisonoAccount.signInWithPassword(context, email, password) }
    }
    Hint(stringRes(R.string.account__no_account))
}

@Composable
private fun SetUp(busy: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    Hint(stringRes(R.string.account__keys_none))
    Field(password, { password = it }, stringRes(R.string.account__sync_password), secret = true)
    Field(repeat, { repeat = it }, stringRes(R.string.account__sync_password_repeat), secret = true)
    Hint(stringRes(R.string.account__sync_password_hint, "min" to KeyVaultCrypto.MIN_PASSWORD_LENGTH))
    AccountButton(
        if (busy) stringRes(R.string.account__wait) else stringRes(R.string.account__set_up),
        primary = true,
        enabled = !busy && password.isNotEmpty(),
    ) {
        scope.launch {
            UnisonoAccount.setUp(context, password, repeat)
            if (UnisonoAccount.state.value.vault == UnisonoAccount.Vault.UNLOCKED) { password = ""; repeat = "" }
        }
    }
}

@Composable
private fun Unlock(busy: Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    Hint(stringRes(R.string.account__keys_locked))
    Field(password, { password = it }, stringRes(R.string.account__sync_password), secret = true)
    AccountButton(
        if (busy) stringRes(R.string.account__wait) else stringRes(R.string.account__unlock),
        primary = true,
        enabled = !busy && password.isNotEmpty(),
    ) {
        scope.launch {
            UnisonoAccount.unlock(context, password)
            if (UnisonoAccount.state.value.vault == UnisonoAccount.Vault.UNLOCKED) password = ""
        }
    }
}

@Composable
private fun Unlocked(state: UnisonoAccount.State) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    UCard {
        UNavRow(
            title = stringRes(R.string.account__keys_unlocked, "count" to state.keyCount),
            subtitle = if (state.lastSyncAt > 0) {
                stringRes(
                    R.string.account__keys_last_sync,
                    "time" to DateUtils.getRelativeTimeSpanString(state.lastSyncAt).toString(),
                )
            } else {
                null
            },
            trailing = {
                Text(
                    if (state.busy) stringRes(R.string.account__wait) else stringRes(R.string.account__sync_now),
                    style = Unisono.Caption,
                    color = LocalUnisono.current.textPrimary,
                )
            },
            onClick = { if (!state.busy) scope.launch { UnisonoAccount.sync(context) } },
        )
        UDivider()
        UNavRow(
            title = stringRes(R.string.account__forget),
            subtitle = stringRes(R.string.account__forget_summary),
            trailing = {},
            onClick = { scope.launch { UnisonoAccount.forgetHere(context) } },
        )
    }
    Hint(stringRes(R.string.account__change_hint))
}

@Composable
private fun Message(state: UnisonoAccount.State) {
    val min = KeyVaultCrypto.MIN_PASSWORD_LENGTH
    val problem = when (state.problem) {
        null -> null
        Problem.OFFLINE -> stringRes(R.string.account__problem_offline)
        Problem.WRONG_LOGIN -> stringRes(R.string.account__problem_wrong_login)
        Problem.EMAIL_NOT_CONFIRMED -> stringRes(R.string.account__problem_email_not_confirmed)
        Problem.SIGNED_OUT -> stringRes(R.string.account__problem_signed_out)
        Problem.WRONG_SYNC_PASSWORD -> stringRes(R.string.account__problem_wrong_sync_password)
        Problem.PASSWORD_TOO_SHORT -> stringRes(R.string.account__problem_too_short, "min" to min)
        Problem.PASSWORDS_DIFFER -> stringRes(R.string.account__problem_differ)
        Problem.VAULT_EXISTS -> stringRes(R.string.account__problem_vault_exists)
        Problem.NO_VAULT_TABLE -> stringRes(R.string.account__problem_no_table)
        Problem.UNREADABLE_KEY -> stringRes(R.string.account__problem_unreadable)
        Problem.PASSWORD_CHANGED_ELSEWHERE -> stringRes(R.string.account__problem_changed_elsewhere)
        Problem.GOOGLE_FAILED -> stringRes(R.string.account__problem_google)
        Problem.OTHER -> stringRes(R.string.account__problem_other)
    }
    val done = when (val d = state.done) {
        null -> null
        UnisonoAccount.Done.SignedIn -> stringRes(R.string.account__done_signed_in)
        is UnisonoAccount.Done.Synced -> stringRes(R.string.account__done_synced, "count" to d.changes)
        is UnisonoAccount.Done.SetUp -> stringRes(R.string.account__done_set_up, "count" to d.keys)
        is UnisonoAccount.Done.Unlocked -> stringRes(R.string.account__done_unlocked)
    }
    val text = problem ?: done ?: return
    val c = LocalUnisono.current
    Text(
        text,
        modifier = Modifier
            .fillMaxWidth()
            .clip(Unisono.RadiusLg)
            .background(if (problem != null) Color(0x33C0392B) else c.raised)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        style = Unisono.Body,
        color = c.textPrimary,
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        modifier = Modifier.padding(horizontal = 4.dp),
        style = Unisono.Label,
        color = LocalUnisono.current.textSecondary,
    )
}

@Composable
private fun Field(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    secret: Boolean = false,
    keyboard: KeyboardType = if (secret) KeyboardType.Password else KeyboardType.Text,
) {
    val c = LocalUnisono.current
    Box(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(Unisono.Pill)
            .background(c.sunken)
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) Text(label, style = Unisono.Body, color = c.textTertiary, maxLines = 1)
        BasicTextField(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            textStyle = Unisono.Body.copy(color = c.textPrimary),
            cursorBrush = SolidColor(c.textPrimary),
            visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
        )
    }
}

@Composable
private fun AccountButton(text: String, primary: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val c = LocalUnisono.current
    Text(
        text,
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.5f)
            .clip(Unisono.Pill)
            .background(if (primary) c.action else c.raised)
            .border(0.5.dp, if (primary) Color.Transparent else c.borderStrong, Unisono.Pill)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        style = Unisono.Caption.copy(fontSize = 15.sp),
        color = if (primary) c.onAction else c.textPrimary,
        textAlign = TextAlign.Center,
    )
}
