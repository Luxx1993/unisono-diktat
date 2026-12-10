/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** When a recording was made, in local time. [time] is null when only the day is known. */
data class RecordedAt(val date: LocalDate, val time: LocalTime? = null) {
    companion object {
        /** Minute precision: the seconds are noise in a dated note. */
        fun of(dateTime: LocalDateTime): RecordedAt =
            RecordedAt(dateTime.toLocalDate(), dateTime.toLocalTime().withSecond(0).withNano(0))
    }
}

/**
 * The recording's date for the rewording (December 2026).
 *
 * A style such as the Besprechungsvermerk puts the date in its header and turns "morgen" into a calendar
 * date. The model cannot know either on its own, and for a file transcribed a day later "today" would be
 * wrong, so the date comes from the file where it can: the name a recorder gave it, then the container's
 * own creation date, then the date the file was last changed.
 */
object RecordingDate {

    /** yyyyMMdd and a time, with or without separators: "20261210_132613", "2026-12-10 13.26", "PXL_20261210_132613123". */
    private val FULL = Regex(
        """(?<!\d)(20\d{2})[-_.]?(\d{2})[-_.]?(\d{2})[ _T.-]?(\d{2})[-_.:h]?(\d{2})(?:[-_.:m]?(\d{2}))?(?:\d{3})?(?!\d)""",
    )

    /** Samsung's recorder: yyMMdd_HHmmss, as in "Sprache_261210_132613" or "Voice_261210_132613". */
    private val SHORT_YEAR = Regex("""(?<!\d)(\d{2})(\d{2})(\d{2})_(\d{2})(\d{2})(\d{2})(?!\d)""")

    /** A day without a time: WhatsApp's "PTT-20261210-WA0001", or "2026-12-10 Besprechung". */
    private val DATE_ONLY = Regex("""(?<!\d)(20\d{2})[-_.]?(\d{2})[-_.]?(\d{2})(?!\d)""")

    /** MediaMetadataRetriever's METADATA_KEY_DATE: "20261210T132613.000Z", UTC when it ends in Z. */
    private val METADATA = Regex("""^(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})(?:\.\d+)?(Z)?$""")

    /** The date (and time, where the name has one) in [name], or null. */
    fun fromFileName(name: String): RecordedAt? {
        val base = name.substringAfterLast('/')
        FULL.find(base)?.let { m ->
            val (y, mo, d, h, mi) = m.destructured
            dateTime(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), m.groupValues[6].toIntOrNull() ?: 0)
                ?.let { return RecordedAt.of(it) }
        }
        SHORT_YEAR.find(base)?.let { m ->
            val (y, mo, d, h, mi, s) = m.destructured
            dateTime(2000 + y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), s.toInt())
                ?.let { return RecordedAt.of(it) }
        }
        DATE_ONLY.find(base)?.let { m ->
            val (y, mo, d) = m.destructured
            date(y.toInt(), mo.toInt(), d.toInt())?.let { return RecordedAt(it) }
        }
        return null
    }

    /**
     * The container's creation date. Years before 2000 are refused: an MP4 that never had one says
     * 1904-01-01, the start of the QuickTime clock.
     */
    fun fromMetadata(raw: String?, zone: ZoneId): RecordedAt? {
        val m = METADATA.matchEntire(raw?.trim().orEmpty()) ?: return null
        val (y, mo, d, h, mi, s) = m.destructured
        val local = dateTime(y.toInt(), mo.toInt(), d.toInt(), h.toInt(), mi.toInt(), s.toInt()) ?: return null
        val inZone = if (m.groupValues[7] == "Z") {
            local.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).toLocalDateTime()
        } else {
            local
        }
        return RecordedAt.of(inZone)
    }

    /** A file-system timestamp in milliseconds, or null when there is none. */
    fun fromMillis(millis: Long?, zone: ZoneId): RecordedAt? {
        if (millis == null || millis <= 0L) return null
        return RecordedAt.of(LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone))
    }

    /**
     * The best date there is for a file: a name with a time in it (local time, as the recorder wrote it),
     * then the container's date, then a name with only the day, then the last change. The last one is the
     * weakest — a forwarded voice message carries the day it arrived — and is used only when nothing
     * better is there.
     */
    fun resolve(fileName: String, metadataDate: String?, lastModifiedMs: Long?, zone: ZoneId): RecordedAt? {
        val named = fromFileName(fileName)
        if (named?.time != null) return named
        fromMetadata(metadataDate, zone)?.let { return it }
        if (named != null) return named
        return fromMillis(lastModifiedMs, zone)
    }

    /**
     * The note for the rewording. In English like the other notes, and saying when to use the date rather
     * than only what it is: a "fix my grammar" style handed a date must not start dating chat messages.
     */
    fun note(at: RecordedAt): String = buildString {
        append("Recording date: ")
        append(at.date.format(DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.ENGLISH)))
        at.time?.let { append(", ").append(it.format(DateTimeFormatter.ofPattern("HH:mm"))) }
        append(". Use this date only where the instruction asks for a date or for relative dates such as ")
        append("\"tomorrow\" to be resolved; otherwise do not mention it and leave such words as they are. ")
        append("This note does not change the language of your output.")
    }

    private fun date(y: Int, mo: Int, d: Int): LocalDate? {
        if (y !in 2000..2099) return null
        return runCatching { LocalDate.of(y, mo, d) }.getOrNull()
    }

    private fun dateTime(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int): LocalDateTime? {
        val day = date(y, mo, d) ?: return null
        if (h !in 0..23 || mi !in 0..59 || s !in 0..59) return null
        return LocalDateTime.of(day, LocalTime.of(h, mi, s))
    }
}
