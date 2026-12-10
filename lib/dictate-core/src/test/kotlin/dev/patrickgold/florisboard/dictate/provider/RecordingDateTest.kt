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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId

class RecordingDateTest : FunSpec({

    val berlin = ZoneId.of("Europe/Berlin")

    fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int) = RecordedAt(LocalDate.of(y, mo, d), LocalTime.of(h, mi))

    test("Samsung recorder names carry date and time") {
        RecordingDate.fromFileName("Sprache_261210_132613.m4a") shouldBe at(2026, 12, 10, 13, 26)
        RecordingDate.fromFileName("Voice_261210_132613.m4a") shouldBe at(2026, 12, 10, 13, 26)
    }

    test("full dates with and without separators") {
        RecordingDate.fromFileName("Recording_20261210_132613.m4a") shouldBe at(2026, 12, 10, 13, 26)
        RecordingDate.fromFileName("2026-12-10 13.26.13 Besprechung.mp3") shouldBe at(2026, 12, 10, 13, 26)
        RecordingDate.fromFileName("2026-12-10_13-26.wav") shouldBe at(2026, 12, 10, 13, 26)
        RecordingDate.fromFileName("PXL_20261210_132613123.mp4") shouldBe at(2026, 12, 10, 13, 26)
    }

    test("messenger voice notes give the day only") {
        RecordingDate.fromFileName("PTT-20261210-WA0001.opus") shouldBe RecordedAt(LocalDate.of(2026, 12, 10))
        RecordingDate.fromFileName("AUD-20261210-WA0003.opus") shouldBe RecordedAt(LocalDate.of(2026, 12, 10))
    }

    test("names without a date, or with impossible ones, give nothing") {
        RecordingDate.fromFileName("Voice 001.m4a") shouldBe null
        RecordingDate.fromFileName("shared_audio") shouldBe null
        RecordingDate.fromFileName("Rechnung 2026_1234_5678.m4a") shouldBe null
        RecordingDate.fromFileName("20261340_132613.m4a") shouldBe null
    }

    test("metadata in UTC is moved to local time") {
        // 13:26 UTC is 14:26 in Berlin in December.
        RecordingDate.fromMetadata("20261210T132613.000Z", berlin) shouldBe at(2026, 12, 10, 14, 26)
        RecordingDate.fromMetadata("20261210T132613", berlin) shouldBe at(2026, 12, 10, 13, 26)
    }

    test("the QuickTime epoch and garbage are not dates") {
        RecordingDate.fromMetadata("19040101T000000.000Z", berlin) shouldBe null
        RecordingDate.fromMetadata("2026", berlin) shouldBe null
        RecordingDate.fromMetadata(null, berlin) shouldBe null
    }

    test("resolve prefers the name, then metadata, then a day-only name, then the last change") {
        val modified = LocalDateTime.of(2026, 12, 11, 9, 0).atZone(berlin).toInstant().toEpochMilli()
        // A name with a time wins over everything.
        RecordingDate.resolve("Sprache_261210_132613.m4a", "20261201T080000.000Z", modified, berlin) shouldBe
            at(2026, 12, 10, 13, 26)
        // No date in the name: the container's date.
        RecordingDate.resolve("Voice 001.m4a", "20261201T080000.000Z", modified, berlin) shouldBe at(2026, 12, 1, 9, 0)
        // A day-only name beats the last change, which for a forwarded note is the day it arrived.
        RecordingDate.resolve("PTT-20261210-WA0001.opus", null, modified, berlin) shouldBe
            RecordedAt(LocalDate.of(2026, 12, 10))
        // Nothing else: the last change.
        RecordingDate.resolve("Voice 001.m4a", null, modified, berlin) shouldBe at(2026, 12, 11, 9, 0)
        RecordingDate.resolve("Voice 001.m4a", null, null, berlin) shouldBe null
        RecordingDate.resolve("Voice 001.m4a", null, 0L, berlin) shouldBe null
    }

    test("the note names weekday, date and time and says when to use them") {
        val note = RecordingDate.note(at(2026, 12, 10, 13, 26))
        note shouldStartWith "Recording date: Thursday, 10 December 2026, 13:26."
        note shouldContain "only where the instruction asks"
        note shouldEndWith "This note does not change the language of your output."
        val dayOnly = RecordingDate.note(RecordedAt(LocalDate.of(2026, 12, 10)))
        dayOnly shouldStartWith "Recording date: Thursday, 10 December 2026. "
        dayOnly shouldNotContain ":00"
    }

    test("seconds are dropped") {
        RecordedAt.of(LocalDateTime.of(2026, 12, 10, 13, 26, 59)) shouldBe at(2026, 12, 10, 13, 26)
    }
})
