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

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.RemoteViews
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisAppActivity
import dev.patrickgold.florisboard.dictate.importer.TranscribeShareActivity

/**
 * The two home screen widgets, chosen from the launcher's widget list.
 *
 * Both are plain buttons with nothing to refresh: every tap opens a screen, so there is no update period
 * and no state. A widget cannot record by itself (a broadcast from the home screen may not open the
 * microphone), so "Diktieren" opens [WidgetDictateActivity], which runs the voice popup in front of the
 * home screen and keeps the result as a note.
 */
object DiktatWidgets {
    /** Unisono Desktop, the web app; its start page takes `?view=` (see `js/app.js` there). */
    const val UNISONO_URL = "https://unisono-app-seven.vercel.app/"

    /** The pages the Unisono widget opens, as Unisono names its views. */
    val UNISONO_VIEWS = listOf("dictation", "record", "start")

    fun unisonoUri(view: String): Uri =
        Uri.parse(UNISONO_URL).buildUpon()
            .appendQueryParameter("source", "widget")
            .appendQueryParameter("view", view)
            .build()

    fun notesIntent(context: Context): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("ui://florisboard/settings/dictate/notes"), context, FlorisAppActivity::class.java)
            .addCategory(Intent.CATEGORY_BROWSABLE)

    internal fun activity(context: Context, requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode,
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}

/** "diktat": dictate a note, transcribe a file, open the notes. */
class DiktatWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_diktat).apply {
            setOnClickPendingIntent(
                R.id.widget_dictate,
                DiktatWidgets.activity(context, 1, Intent(context, WidgetDictateActivity::class.java)),
            )
            setOnClickPendingIntent(
                R.id.widget_file,
                DiktatWidgets.activity(context, 2, TranscribeShareActivity.pickIntent(context)),
            )
            setOnClickPendingIntent(
                R.id.widget_notes,
                DiktatWidgets.activity(context, 3, DiktatWidgets.notesIntent(context)),
            )
        }
        manager.updateAppWidget(ids, views)
    }
}

/** "Unisono": opens Diktat, Aufnahme or Datei of Unisono Desktop in the browser (or the installed web app). */
class UnisonoWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val keys = listOf(R.id.widget_unisono_dictation, R.id.widget_unisono_record, R.id.widget_unisono_file)
        val views = RemoteViews(context.packageName, R.layout.widget_unisono).apply {
            keys.zip(DiktatWidgets.UNISONO_VIEWS).forEachIndexed { i, (id, view) ->
                setOnClickPendingIntent(
                    id,
                    DiktatWidgets.activity(context, 10 + i, Intent(Intent.ACTION_VIEW, DiktatWidgets.unisonoUri(view))),
                )
            }
        }
        manager.updateAppWidget(ids, views)
    }
}
