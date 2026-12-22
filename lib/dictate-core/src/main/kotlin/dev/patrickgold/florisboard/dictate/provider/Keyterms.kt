package dev.patrickgold.florisboard.dictate.provider

/**
 * The keyterm list cut to what each provider documents it accepts (docs read 2026-12-10).
 *
 * A term over a provider's limit is not shortened, it is left out: half a name biases towards the
 * wrong word. Terms are kept in the user's order, so when a list is longer than a provider takes,
 * the ones the user put first are the ones that go.
 */
object Keyterms {

    /**
     * ElevenLabs takes up to 1000, but "when more than 100 keyterms are provided, a minimum billable
     * duration of 20 seconds applies per request" — a five-second dictation would be billed four times
     * over. A hundred covers any hand-kept list.
     */
    const val ELEVENLABS_MAX_TERMS = 100
    private const val ELEVENLABS_MAX_CHARS = 50
    private const val ELEVENLABS_MAX_WORDS = 5
    private val ELEVENLABS_FORBIDDEN = charArrayOf('<', '>', '{', '}', '[', ']', '\\')

    /** AssemblyAI: 1000 on AssemblyAI-STT-3.7 but 200 on Universal-2, which the default model list falls back to. */
    const val ASSEMBLY_MAX_TERMS = 200
    private const val ASSEMBLY_MAX_WORDS = 6

    const val ASSEMBLY_STREAMING_MAX_TERMS = 100
    private const val ASSEMBLY_STREAMING_MAX_CHARS = 50

    /** AssemblyAI's Sync API: 100 terms and 8000 characters across all of them. */
    const val ASSEMBLY_SYNC_MAX_TERMS = 100
    private const val ASSEMBLY_SYNC_MAX_TOTAL_CHARS = 8000

    /**
     * Deepgram's `keyterm` is limited to "500 tokens per request" across all terms, with no count. A
     * token here is close to three characters of a proper noun, so 1200 characters stays clear of it.
     */
    private const val DEEPGRAM_KEYTERM_MAX_TOTAL_CHARS = 1200

    /** Deepgram's older `keywords`: "limited to 100 keywords per request", one word each. */
    const val DEEPGRAM_MAX_KEYWORDS = 100

    /** Gladia states no limit and warns that long lists raise false positives. */
    const val GLADIA_MAX_TERMS = 100

    /** Soniox: the whole `context` is limited to about 10,000 characters. */
    private const val SONIOX_MAX_TOTAL_CHARS = 8000

    /** [terms] trimmed, blanks dropped, each once regardless of case, in the order given. */
    fun clean(terms: List<String>): List<String> {
        val seen = HashSet<String>()
        return terms.map { it.trim() }.filter { it.isNotEmpty() && seen.add(it.lowercase()) }
    }

    fun forElevenLabs(terms: List<String>): List<String> = clean(terms)
        .filter { term ->
            term.length <= ELEVENLABS_MAX_CHARS && term.none { it in ELEVENLABS_FORBIDDEN } &&
                words(term) <= ELEVENLABS_MAX_WORDS
        }
        .take(ELEVENLABS_MAX_TERMS)

    fun forAssembly(terms: List<String>): List<String> =
        clean(terms).filter { words(it) <= ASSEMBLY_MAX_WORDS }.take(ASSEMBLY_MAX_TERMS)

    /**
     * AssemblyAI's streaming `keyterms_prompt`: a hundred terms of up to fifty characters ("requests with
     * more than 100 keyterms return an error"; longer terms are ignored). Free on streaming (pricing page,
     * 2026-11-10), unlike the async add-on.
     */
    fun forAssemblyStreaming(terms: List<String>): List<String> =
        clean(terms).filter { it.length <= ASSEMBLY_STREAMING_MAX_CHARS }.take(ASSEMBLY_STREAMING_MAX_TERMS)

    fun forAssemblySync(terms: List<String>): List<String> =
        withinTotal(clean(terms).filter { words(it) <= ASSEMBLY_MAX_WORDS }, ASSEMBLY_SYNC_MAX_TOTAL_CHARS)
            .take(ASSEMBLY_SYNC_MAX_TERMS)

    fun forDeepgramKeyterm(terms: List<String>): List<String> =
        withinTotal(clean(terms), DEEPGRAM_KEYTERM_MAX_TOTAL_CHARS)

    /** Older Deepgram models boost single words only. */
    fun forDeepgramKeywords(terms: List<String>): List<String> =
        clean(terms).filter { words(it) == 1 && ':' !in it }.take(DEEPGRAM_MAX_KEYWORDS)

    /**
     * Mistral's `context_bias` has no count of its own (docs read 2026-12-22): it shares the model's context window
     * with the audio. Past that the request is a 400, and the client asks once more without the list.
     */
    fun forMistral(terms: List<String>): List<String> = clean(terms)

    fun forGladia(terms: List<String>): List<String> = clean(terms).take(GLADIA_MAX_TERMS)

    /** Soniox shares its budget with the free-text context, so [reserved] characters are already spent. */
    fun forSoniox(terms: List<String>, reserved: Int): List<String> =
        withinTotal(clean(terms), (SONIOX_MAX_TOTAL_CHARS - reserved).coerceAtLeast(0))

    /** Whether Deepgram [model] reads `keyterm` (Nova-3 and Flux) rather than the older `keywords`. */
    fun deepgramTakesKeyterm(model: String): Boolean {
        val m = model.lowercase()
        return m.startsWith("nova-3") || m.startsWith("flux")
    }

    private fun words(term: String): Int = term.split(' ').count { it.isNotBlank() }

    /** The leading terms whose lengths together stay within [maxTotal]. */
    private fun withinTotal(terms: List<String>, maxTotal: Int): List<String> {
        var used = 0
        return terms.takeWhile { term ->
            used += term.length
            used <= maxTotal
        }
    }
}
