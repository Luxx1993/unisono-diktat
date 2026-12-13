/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.account

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import dev.patrickgold.florisboard.app.FlorisAppActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The way back from the Google sign-in in the browser: `app.diktat://login?code=…`. Hands the code to
 * [UnisonoAccount] and opens the account page, where the result shows.
 */
class AccountCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent?.data
        if (uri != null) {
            val app = applicationContext
            scope.launch { UnisonoAccount.completeGoogle(app, uri) }
        }
        startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("ui://florisboard/settings/account"), this, FlorisAppActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        finish()
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
