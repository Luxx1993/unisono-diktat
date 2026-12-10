package dev.patrickgold.florisboard.dictate.provider

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** Paragraphs, speaker numbers, clocks and the text form of a segmented transcript. */
class TranscriptSegmentsTest : FunSpec({
    fun word(text: String, start: Double, end: Double, speaker: String?) =
        TranscriptSegments.Token(text, start, end, speaker)
    fun space(speaker: String?) = TranscriptSegments.Token(" ", null, null, speaker, isSpacing = true)

    test("words become one paragraph per speaker turn, spacing kept as sent") {
        val tokens = listOf(
            word("Guten", 0.1, 0.4, "speaker_0"), space("speaker_0"), word("Morgen.", 0.5, 0.9, "speaker_0"),
            space("speaker_0"),
            word("Hallo", 1.6, 1.9, "speaker_1"), space("speaker_1"), word("zurück.", 2.0, 2.4, "speaker_1"),
            space("speaker_1"),
            word("Gut.", 3.0, 3.3, "speaker_0"),
        )
        TranscriptSegments.fromTokens(tokens) shouldBe listOf(
            TranscriptSegment(0.1, 0.9, "speaker_0", "Guten Morgen."),
            TranscriptSegment(1.6, 2.4, "speaker_1", "Hallo zurück."),
            TranscriptSegment(3.0, 3.3, "speaker_0", "Gut."),
        )
    }

    test("a long turn is broken at the first sentence end after the limit, not mid-sentence") {
        val tokens = listOf(
            word("Erstens.", 0.0, 1.0, "A"), space("A"),
            word("Zweitens", 10.0, 11.0, "A"), space("A"),
            // Past the limit, but the sentence is still open: no break before this word.
            word("und", 12.0, 12.5, "A"), space("A"),
            word("so.", 13.0, 13.5, "A"), space("A"),
            word("Drittens.", 14.0, 15.0, "A"),
        )
        TranscriptSegments.fromTokens(tokens, maxSeconds = 11.5) shouldBe listOf(
            TranscriptSegment(0.0, 13.5, "A", "Erstens. Zweitens und so."),
            TranscriptSegment(14.0, 15.0, "A", "Drittens."),
        )
    }

    test("without speakers the words still become timed paragraphs") {
        val tokens = listOf(word("Nur", 2.0, 2.2, null), space(null), word("Text.", 2.3, 2.8, null))
        TranscriptSegments.fromTokens(tokens) shouldBe listOf(TranscriptSegment(2.0, 2.8, null, "Nur Text."))
    }

    test("short segments of the same speaker are merged, a new speaker starts a new paragraph") {
        val merged = TranscriptSegments.merge(
            listOf(
                TranscriptSegment(0.0, 2.0, "0", "Hallo."),
                TranscriptSegment(2.5, 4.0, "0", " Wie geht es? "),
                TranscriptSegment(4.5, 6.0, "1", "Gut."),
                TranscriptSegment(6.5, 7.0, "1", ""),
                TranscriptSegment(70.0, 72.0, "1", "Später."),
            ),
            maxSeconds = 60.0,
        )
        merged shouldBe listOf(
            TranscriptSegment(0.0, 4.0, "0", "Hallo. Wie geht es?"),
            TranscriptSegment(4.5, 6.0, "1", "Gut."),
            // Same speaker, but more than the limit after the paragraph began.
            TranscriptSegment(70.0, 72.0, "1", "Später."),
        )
    }

    test("speakers are numbered by first appearance, continuing from a given number") {
        val (numbered, next) = TranscriptSegments.numberSpeakers(
            listOf(
                TranscriptSegment(0.0, 1.0, "B", "a"),
                TranscriptSegment(1.0, 2.0, "A", "b"),
                TranscriptSegment(2.0, 3.0, null, "c"),
                TranscriptSegment(3.0, 4.0, "B", "d"),
            ),
            first = 3,
        )
        numbered.map { it.speaker } shouldBe listOf("3", "4", null, "3")
        next shouldBe 5
    }

    test("a piece's clock is moved onto the file's, undoing the speed-up") {
        TranscriptSegments.shift(listOf(TranscriptSegment(10.0, 20.0, "1", "x")), offsetSeconds = 600.0, rate = 1.5) shouldBe
            listOf(TranscriptSegment(615.0, 630.0, "1", "x"))
    }

    test("timestamps are mm:ss under an hour and h:mm:ss from there on, rounded down") {
        TranscriptFormat.timestamp(0.0) shouldBe "[00:00]"
        TranscriptFormat.timestamp(5.99) shouldBe "[00:05]"
        TranscriptFormat.timestamp(307.2) shouldBe "[05:07]"
        TranscriptFormat.timestamp(3599.9) shouldBe "[59:59]"
        TranscriptFormat.timestamp(3600.0) shouldBe "[1:00:00]"
        TranscriptFormat.timestamp(3723.0) shouldBe "[1:02:03]"
        TranscriptFormat.timestamp(-1.0) shouldBe "[00:00]"
    }

    test("the text form names the speakers and marks where stamps and names sit") {
        val formatted = TranscriptFormat.format(
            listOf(
                TranscriptSegment(0.096, 5.197, "1", "Guten Morgen, Herr Schneider."),
                TranscriptSegment(5.197, 14.5, "2", "Guten Morgen, Frau Kaya."),
                TranscriptSegment(3725.0, 3726.0, null, "Ohne Sprecher."),
            ),
        ) { key -> if (key == "1") "Frau Kaya" else "Sprecher $key" }

        formatted.text shouldBe """
            [00:00] Frau Kaya: Guten Morgen, Herr Schneider.

            [00:05] Sprecher 2: Guten Morgen, Frau Kaya.

            [1:02:05] Ohne Sprecher.
        """.trimIndent()
        formatted.stamps.map { formatted.text.substring(it.range) } shouldBe listOf("[00:00]", "[00:05]", "[1:02:05]")
        formatted.stamps.map { it.seconds } shouldBe listOf(0.096, 5.197, 3725.0)
        formatted.speakers.map { formatted.text.substring(it.range) to it.speaker } shouldBe
            listOf("Frau Kaya" to "1", "Sprecher 2" to "2")
    }

    test("only the providers whose diarization was read against their docs claim it") {
        supportsSpeakerSegments(TranscriptionApi.ELEVENLABS_MULTIPART, "https://api.elevenlabs.io/v1/", "scribe_v2") shouldBe true
        supportsSpeakerSegments(TranscriptionApi.ASSEMBLYAI_ASYNC, "https://api.assemblyai.com/", "universal-3-5-pro") shouldBe true
        supportsSpeakerSegments(TranscriptionApi.ASSEMBLYAI_ASYNC, "https://api.assemblyai.com/", "universal-3-5-pro-sync") shouldBe false
        supportsSpeakerSegments(TranscriptionApi.DEEPGRAM, "https://api.deepgram.com/v1/", "nova-3") shouldBe true
        supportsSpeakerSegments(TranscriptionApi.OPENAI_MULTIPART, "https://api.mistral.ai/v1/", "voxtral-mini-latest") shouldBe true
        supportsSpeakerSegments(TranscriptionApi.OPENAI_MULTIPART, "https://api.openai.com/v1/", "gpt-4o-transcribe") shouldBe false
        supportsSpeakerSegments(TranscriptionApi.GLADIA_ASYNC, "https://api.gladia.io/", "solaria-1") shouldBe false
    }
})
