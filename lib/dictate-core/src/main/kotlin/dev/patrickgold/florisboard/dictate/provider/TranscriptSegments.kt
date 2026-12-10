package dev.patrickgold.florisboard.dictate.provider

import kotlin.math.floor

/**
 * One paragraph of a transcript: who spoke, and from when to when.
 *
 * The one shape every provider's speaker and timing data is turned into, so the screen, the copy and
 * the export never need to know whether it came from ElevenLabs' words, AssemblyAI's utterances,
 * Mistral's segments or Deepgram's utterances.
 *
 * [start] and [end] are seconds from the beginning of the file the user brought. [speaker] is a key,
 * not a name: the providers' own ids (`speaker_0`, `A`, `1`) until [TranscriptSegments.numberSpeakers]
 * turns them into `1`, `2`, … — and null when the provider said nothing about speakers at all.
 */
data class TranscriptSegment(
    val start: Double,
    val end: Double,
    val speaker: String?,
    val text: String,
)

/** Building paragraphs out of what the providers send. Pure, so every rule here is unit-tested. */
object TranscriptSegments {

    /**
     * How long one speaker's paragraph may run before it is broken at the next sentence end.
     *
     * Without it a monologue is one paragraph with one timestamp, and a timestamp you cannot jump
     * near the part you want is not much of a timestamp. A minute keeps the stamps useful for
     * finding a place without chopping a normal turn in a conversation into pieces.
     */
    const val MAX_PARAGRAPH_SECONDS = 60.0

    /**
     * One timed token: a word, or the spacing between words.
     *
     * ElevenLabs sends the spacing as tokens of their own, which is the only way to rebuild its text
     * exactly; providers that send bare words get a single space put between them by the caller.
     */
    data class Token(
        val text: String,
        val start: Double?,
        val end: Double?,
        val speaker: String?,
        val isSpacing: Boolean = false,
    )

    /**
     * Groups [tokens] into paragraphs: a new one whenever the speaker changes, and within one speaker
     * at the first sentence end after [maxSeconds].
     */
    fun fromTokens(tokens: List<Token>, maxSeconds: Double = MAX_PARAGRAPH_SECONDS): List<TranscriptSegment> {
        val out = ArrayList<TranscriptSegment>()
        val text = StringBuilder()
        var open = false
        var start: Double? = null
        var end: Double? = null
        var speaker: String? = null

        fun close() {
            val body = text.toString().trim()
            val from = start
            if (body.isNotEmpty() && from != null) {
                out.add(TranscriptSegment(from, maxOf(end ?: from, from), speaker, body))
            }
            text.setLength(0)
            open = false
            start = null
            end = null
            speaker = null
        }

        for (token in tokens) {
            if (token.isSpacing) {
                // Spacing at the very start of a paragraph is trimmed anyway, and spacing between two
                // speakers belongs to neither.
                if (open) text.append(token.text)
                continue
            }
            if (open) {
                val from = start
                val runTooLong = from != null && token.start != null &&
                    token.start - from >= maxSeconds && endsSentence(text)
                if (token.speaker != speaker || runTooLong) close()
            }
            if (!open) {
                open = true
                speaker = token.speaker
            }
            if (start == null) start = token.start
            text.append(token.text)
            token.end?.let { end = it }
        }
        close()
        return out
    }

    /**
     * Joins consecutive [units] of the same speaker into paragraphs of at most about [maxSeconds].
     *
     * For providers whose pieces are shorter than a turn: Mistral's segments are about a sentence and
     * Deepgram cuts its utterances at every pause, so one person talking for a minute would otherwise
     * come back as a dozen lines each repeating the same name.
     */
    fun merge(units: List<TranscriptSegment>, maxSeconds: Double = MAX_PARAGRAPH_SECONDS): List<TranscriptSegment> {
        val out = ArrayList<TranscriptSegment>()
        var current: TranscriptSegment? = null
        for (unit in units) {
            val body = unit.text.trim()
            if (body.isEmpty()) continue
            val open = current
            current = if (open != null && open.speaker == unit.speaker && unit.start - open.start < maxSeconds) {
                open.copy(end = maxOf(open.end, unit.end), text = open.text + " " + body)
            } else {
                if (open != null) out.add(open)
                unit.copy(text = body)
            }
        }
        current?.let { out.add(it) }
        return out
    }

    /**
     * Replaces the providers' speaker ids with `first`, `first + 1`, … in order of first appearance,
     * and returns the number the next new speaker would get.
     *
     * Every provider spells its ids differently, and none of them means anything to a reader;
     * "Sprecher 1" for whoever speaks first is what a person would write by hand. [first] is above 1
     * for the later pieces of a file that had to be split: the providers number afresh in every
     * request, so the second piece's `speaker_0` is not known to be the first piece's — keeping them
     * apart is wrong in a way a rename fixes, joining them would be wrong in a way nothing fixes.
     */
    fun numberSpeakers(segments: List<TranscriptSegment>, first: Int = 1): Pair<List<TranscriptSegment>, Int> {
        val keys = LinkedHashMap<String, String>()
        var next = first
        val numbered = segments.map { segment ->
            val raw = segment.speaker ?: return@map segment
            segment.copy(speaker = keys.getOrPut(raw) { (next++).toString() })
        }
        return numbered to next
    }

    /**
     * Moves [segments] from a piece's own clock onto the file's.
     *
     * [rate] undoes the optional speed-up: the provider timed audio played [rate]× faster, so one of
     * its seconds is [rate] seconds of the original. [offsetSeconds] is where the piece starts in the
     * file the user brought.
     */
    fun shift(segments: List<TranscriptSegment>, offsetSeconds: Double, rate: Double = 1.0): List<TranscriptSegment> =
        if (offsetSeconds == 0.0 && rate == 1.0) segments
        else segments.map { it.copy(start = offsetSeconds + it.start * rate, end = offsetSeconds + it.end * rate) }

    private fun endsSentence(text: CharSequence): Boolean {
        for (i in text.indices.reversed()) {
            val c = text[i]
            if (c.isWhitespace()) continue
            return c == '.' || c == '?' || c == '!' || c == '…'
        }
        return false
    }
}

/**
 * The text form of a segmented transcript: `[mm:ss] Sprecher 1: Text`, one paragraph each, `[h:mm:ss]`
 * from the first hour on.
 *
 * This string is what the transcript **is** everywhere outside the screen — copy, share, the saved
 * file, the history entry and the rewording prompt all take it as it stands, so names and times
 * travel with the text without any of them needing to know about segments.
 */
object TranscriptFormat {

    /** Where in the text a timestamp sits, and the second it stands for. */
    data class Stamp(val range: IntRange, val seconds: Double)

    /** Where in the text a speaker's name sits, and whose it is. */
    data class SpeakerMark(val range: IntRange, val speaker: String)

    data class Formatted(
        val text: String,
        val stamps: List<Stamp>,
        val speakers: List<SpeakerMark>,
    )

    /**
     * `[05:07]` under an hour and `[1:02:03]` from there on.
     *
     * Rounded down, never to the nearest second: a tap on the stamp then starts playback at or just
     * before the first word, not a fraction of a second into it.
     */
    fun timestamp(seconds: Double): String {
        val total = floor(seconds.coerceAtLeast(0.0)).toLong()
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "[%d:%02d:%02d]".format(h, m, s) else "[%02d:%02d]".format(m, s)
    }

    /**
     * What a rewording is told about a transcript in paragraphs, so a summary or a cleanup keeps who said
     * what under the names the user gave them instead of falling back to "Speaker 1" or to "someone".
     * [names] are the speakers as shown, in order of appearance; none means timestamps only.
     *
     * English like the rest of the rewording rules, and saying outright that it decides nothing about
     * the language: an English note under a German transcript must not argue for an English answer.
     */
    fun rewordNote(names: Collection<String>): String = buildString {
        append("The text is a transcript in paragraphs. Each paragraph starts with a timestamp in square brackets")
        if (names.isEmpty()) {
            append(". Where your output keeps the paragraphs, keep their timestamps at the start.")
        } else {
            append(", then the speaker's name and a colon. The speakers are: ")
            append(names.distinct().joinToString(", ")).append(". ")
            append("Whenever you say who said something, use these names exactly as written; never replace ")
            append("them with generic labels such as \"Speaker 1\". Where your output keeps the paragraphs, ")
            append("keep their timestamps and names at the start.")
        }
        append(" This note does not change the language of your output.")
    }

    /** [segments] as text, with [nameOf] turning a speaker key into what is shown for it. */
    fun format(segments: List<TranscriptSegment>, nameOf: (String) -> String): Formatted {
        val text = StringBuilder()
        val stamps = ArrayList<Stamp>(segments.size)
        val speakers = ArrayList<SpeakerMark>(segments.size)
        for (segment in segments) {
            if (text.isNotEmpty()) text.append("\n\n")
            val stamp = timestamp(segment.start)
            stamps.add(Stamp(text.length until text.length + stamp.length, segment.start))
            text.append(stamp).append(' ')
            val key = segment.speaker
            if (key != null) {
                val name = nameOf(key)
                speakers.add(SpeakerMark(text.length until text.length + name.length, key))
                text.append(name).append(": ")
            }
            text.append(segment.text)
        }
        return Formatted(text.toString(), stamps, speakers)
    }
}
