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
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisAppActivity
import dev.patrickgold.florisboard.dictate.importer.TranscribeShareActivity

/**
 * The home screen widget "diktat", chosen from the launcher's widget list.
 *
 * Plain buttons with nothing to refresh: every tap opens a screen, so there is no update period and no
 * state. A widget cannot record by itself (a broadcast from the home screen may not open the microphone),
 * so "Diktieren" opens [WidgetDictateActivity], which runs the voice popup in front of the home screen and
 * keeps the result as a note.
 *
 * Each size has its own layout, after the Unisono widget of the Claude app on the iPhone: one row (4x1),
 * a big key with two small ones under it (2x2), three keys side by side (4x2) and four rows with a line
 * on what each does (4x4); 4x1 and 4x4 add a key that opens the app, as the iPhone widget has "Startseite". All layouts use the same ids, so the click targets are set once.
 */
object DiktatWidgets {
    /** The layouts, from the least room to the most. */
    enum class Kind(val minWidthDp: Float, val minHeightDp: Float) {
        /** Only "Diktieren" (2x1): too narrow for four keys. */
        KEY(110f, 40f),
        /** A row too narrow for the word "Diktieren" beside three keys: the four keys as symbols. */
        COMPACT(200f, 40f),
        ROW(300f, 40f),
        SMALL(130f, 100f),
        MEDIUM(250f, 100f),
        LARGE(250f, 260f),
        /** Narrow and high (2x3, 2x4 …): the four keys over each other. */
        TALL(110f, 260f),
        /** Wide and low (6x2, 8x2 …): the four keys side by side, each with its line. */
        STRIP(520f, 140f),
        /** Wide and high (6x3, 6x4, 8x4 …): the four keys as a 2x2 grid of cards. */
        GRID(520f, 220f),
    }

    /**
     * The layout for a widget of [widthDp] x [heightDp], below Android 12, where the launcher reports the
     * size and the app chooses. From Android 12 on the launcher picks by itself among [Kind.minWidthDp]
     * and [Kind.minHeightDp] (the largest that fits), which comes to the same choice.
     */
    fun layoutFor(widthDp: Int, heightDp: Int, placed: Kind = Kind.ROW): Kind {
        if (widthDp <= 0 || heightDp <= 0) return placed // not reported yet: the size it is placed at
        val fits = Kind.entries.filter { widthDp >= it.minWidthDp && heightDp >= it.minHeightDp }
        return fits.maxByOrNull { it.minWidthDp * it.minHeightDp } ?: Kind.KEY
    }

    /**
     * The four entries of the launcher's widget list, as the iPhone widget offers its sizes: each starts at its
     * own size and layout, and every one can still be resized and then changes its layout like the others.
     * [ROW] keeps the class the first version had, so widgets already placed stay.
     */
    enum class Entry(val provider: Class<out DiktatWidgetBase>, val kind: Kind, val label: Int) {
        ROW(DiktatWidgetProvider::class.java, Kind.ROW, R.string.widget__diktat_row),
        SMALL(DiktatWidgetSmallProvider::class.java, Kind.SMALL, R.string.widget__diktat_small),
        MEDIUM(DiktatWidgetMediumProvider::class.java, Kind.MEDIUM, R.string.widget__diktat_medium),
        LARGE(DiktatWidgetLargeProvider::class.java, Kind.LARGE, R.string.widget__diktat_large),
    }

    private fun component(context: Context, entry: Entry) = ComponentName(context, entry.provider)

    /** Whether the widget is on the home screen at least once, in any size. */
    fun isPlaced(context: Context): Boolean = runCatching {
        val manager = AppWidgetManager.getInstance(context)
        Entry.entries.any { manager.getAppWidgetIds(component(context, it)).isNotEmpty() }
    }.getOrDefault(false)

    /**
     * Asks the launcher to place the widget ("Widget hinzufügen" in the settings). The launcher shows its own
     * dialog; false when it cannot pin widgets, then the way through the widget list is the only one.
     */
    fun requestPin(context: Context, entry: Entry): Boolean {
        val manager = AppWidgetManager.getInstance(context) ?: return false
        if (!manager.isRequestPinAppWidgetSupported) return false
        return runCatching { manager.requestPinAppWidget(component(context, entry), null, null) }.getOrDefault(false)
    }

    /** The app's start screen, as the launcher icon opens it. */
    fun homeIntent(context: Context): Intent =
        context.packageManager.getLaunchIntentForPackage(context.packageName) ?: Intent(context, FlorisAppActivity::class.java)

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

    internal fun views(context: Context, kind: Kind): RemoteViews {
        val layout = when (kind) {
            Kind.KEY, Kind.ROW -> R.layout.widget_diktat
            Kind.COMPACT -> R.layout.widget_diktat_compact
            Kind.SMALL -> R.layout.widget_diktat_small
            Kind.MEDIUM -> R.layout.widget_diktat_medium
            Kind.LARGE -> R.layout.widget_diktat_large
            Kind.TALL -> R.layout.widget_diktat_tall
            Kind.STRIP -> R.layout.widget_diktat_strip
            Kind.GRID -> R.layout.widget_diktat_grid
        }
        return RemoteViews(context.packageName, layout).apply {
            if (kind == Kind.KEY) {
                setViewVisibility(R.id.widget_file, View.GONE)
                setViewVisibility(R.id.widget_notes, View.GONE)
                setViewVisibility(R.id.widget_home, View.GONE)
            }
            setOnClickPendingIntent(
                R.id.widget_dictate,
                activity(context, 1, Intent(context, WidgetDictateActivity::class.java)),
            )
            setOnClickPendingIntent(R.id.widget_file, activity(context, 2, TranscribeShareActivity.pickIntent(context)))
            setOnClickPendingIntent(R.id.widget_notes, activity(context, 3, notesIntent(context)))
            // Not every layout has this key (2x2 and 4x2 do not); a missing view is skipped.
            setOnClickPendingIntent(R.id.widget_home, activity(context, 4, homeIntent(context)))
        }
    }
}

/**
 * The widget "diktat": dictate a note, transcribe a file, open the notes. One class per entry of the widget
 * list (see [DiktatWidgets.Entry]); they differ only in the size and layout they start with.
 */
abstract class DiktatWidgetBase(private val placed: DiktatWidgets.Kind) : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { update(context, manager, it) }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        update(context, manager, id)
    }

    private fun update(context: Context, manager: AppWidgetManager, id: Int) {
        val views = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            RemoteViews(DiktatWidgets.Kind.entries.associate { SizeF(it.minWidthDp, it.minHeightDp) to DiktatWidgets.views(context, it) })
        } else {
            val options = manager.getAppWidgetOptions(id)
            // In portrait the widget is minWidth wide and maxHeight high.
            val kind = DiktatWidgets.layoutFor(
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH),
                options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT),
                placed,
            )
            DiktatWidgets.views(context, kind)
        }
        manager.updateAppWidget(id, views)
    }
}

/** 4x1: one row, with a key that opens the app. */
class DiktatWidgetProvider : DiktatWidgetBase(DiktatWidgets.Kind.ROW)

/** 2x2: the big key, two small ones under it. */
class DiktatWidgetSmallProvider : DiktatWidgetBase(DiktatWidgets.Kind.SMALL)

/** 4x2: three keys side by side. */
class DiktatWidgetMediumProvider : DiktatWidgetBase(DiktatWidgets.Kind.MEDIUM)

/** 4x4: four rows with a line on what each does. */
class DiktatWidgetLargeProvider : DiktatWidgetBase(DiktatWidgets.Kind.LARGE)
