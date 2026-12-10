package dev.patrickgold.florisboard.dictate.provider

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/** The keyterm list cut to each provider's documented limits, and who takes it how. */
class KeytermsTest : FunSpec({

    test("clean trims, drops blanks and keeps each term once in the user's order") {
        Keyterms.clean(listOf(" Kaya ", "", "Schneider", "kaya", "  ", "Estrich")) shouldBe
            listOf("Kaya", "Schneider", "Estrich")
    }

    test("ElevenLabs leaves out what it would refuse instead of cutting it") {
        val terms = listOf(
            "Frau Kaya",
            "x".repeat(51),
            "eins zwei drei vier fünf sechs",
            "Array[0]",
            "Back\\slash",
            "<tag>",
            "Estrich",
        )
        Keyterms.forElevenLabs(terms) shouldBe listOf("Frau Kaya", "Estrich")
    }

    test("ElevenLabs stops at a hundred, below its 20-second billing floor") {
        Keyterms.forElevenLabs((1..150).map { "Begriff$it" }) shouldHaveSize 100
    }

    test("AssemblyAI takes up to six words a phrase and two hundred phrases") {
        Keyterms.forAssembly(listOf("eins zwei drei vier fünf sechs", "eins zwei drei vier fünf sechs sieben")) shouldBe
            listOf("eins zwei drei vier fünf sechs")
        Keyterms.forAssembly((1..300).map { "T$it" }) shouldHaveSize 200
    }

    test("AssemblyAI Sync keeps to a hundred terms and 8000 characters in all") {
        Keyterms.forAssemblySync((1..150).map { "T$it" }) shouldHaveSize 100
        val long = (1..50).map { "y".repeat(190) + it }
        val kept = Keyterms.forAssemblySync(long)
        (kept.sumOf { it.length } <= 8000) shouldBe true
        kept shouldHaveSize 41
    }

    test("Deepgram keyterms stay within the token budget, keywords are single words") {
        val terms = (1..100).map { "Fachbegriff$it" }
        Keyterms.forDeepgramKeyterm(terms).sumOf { it.length }.let { (it <= 1200) shouldBe true }
        Keyterms.forDeepgramKeywords(listOf("Kaya", "Herr Schneider", "a:b", "Estrich")) shouldBe listOf("Kaya", "Estrich")
    }

    test("Deepgram's keyterm is for Nova-3 and Flux only") {
        Keyterms.deepgramTakesKeyterm("nova-3") shouldBe true
        Keyterms.deepgramTakesKeyterm("nova-3-medical") shouldBe true
        Keyterms.deepgramTakesKeyterm("flux-general-en") shouldBe true
        Keyterms.deepgramTakesKeyterm("nova-2") shouldBe false
    }

    test("Soniox shares its budget with the prompt text") {
        Keyterms.forSoniox(listOf("a".repeat(30), "b".repeat(30)), reserved = 7950) shouldBe listOf("a".repeat(30))
        Keyterms.forSoniox(listOf("Kaya"), reserved = 9000) shouldBe emptyList()
    }

    test("who reads a field of their own, who only the prompt, who nothing") {
        keytermSupport(TranscriptionApi.ELEVENLABS_MULTIPART, "https://api.elevenlabs.io/v1/", "scribe_v2") shouldBe
            KeytermSupport.NATIVE
        keytermSupport(TranscriptionApi.ELEVENLABS_MULTIPART, "https://api.elevenlabs.io/v1/", "scribe_v1") shouldBe
            KeytermSupport.NONE
        keytermSupport(TranscriptionApi.ASSEMBLYAI_ASYNC, "https://api.assemblyai.com/", "universal-3-5-pro") shouldBe
            KeytermSupport.NATIVE
        keytermSupport(TranscriptionApi.OPENAI_MULTIPART, "https://api.mistral.ai/v1/", "voxtral-mini-latest") shouldBe
            KeytermSupport.NATIVE
        keytermSupport(TranscriptionApi.OPENAI_MULTIPART, "https://api.openai.com/v1/", "gpt-4o-transcribe") shouldBe
            KeytermSupport.PROMPT
        keytermSupport(TranscriptionApi.LOCAL_ONDEVICE, "", "whisper") shouldBe KeytermSupport.NONE
    }

    test("AssemblyAI live gets keyterms_prompt as one JSON array, a hundred terms of up to fifty characters") {
        val url = assemblyRealtimeUrl("assemblyai-stt-3-7-realtime", listOf("Frau Kaya", "Estrich", "x".repeat(51)))
        url shouldContain "&speech_model=assemblyai-stt-3-7-realtime"
        url shouldContain "&keyterms_prompt=%5B%22Frau%20Kaya%22%2C%22Estrich%22%5D"
        assemblyRealtimeUrl("assemblyai-stt-3-7-realtime", emptyList()) shouldNotContain "keyterms_prompt"
        Keyterms.forAssemblyStreaming((1..150).map { "T$it" }) shouldHaveSize 100
    }

    test("a file goes to AssemblyAI's async API even when dictation uses Sync") {
        fileTranscriptionModel(TranscriptionApi.ASSEMBLYAI_ASYNC, "universal-3-5-pro-sync") shouldBe "universal-3-5-pro"
        fileTranscriptionModel(TranscriptionApi.ASSEMBLYAI_ASYNC, "assemblyai-stt-3-7") shouldBe "assemblyai-stt-3-7"
        fileTranscriptionModel(TranscriptionApi.OPENAI_MULTIPART, "whisper-sync") shouldBe "whisper-sync"
    }

    test("the rewording note names the speakers and leaves the language alone") {
        val note = TranscriptFormat.rewordNote(listOf("Frau Kaya", "Herr Schneider", "Frau Kaya"))
        note shouldContain "The speakers are: Frau Kaya, Herr Schneider."
        note shouldContain "never replace them with generic labels"
        note shouldContain "does not change the language"
        TranscriptFormat.rewordNote(emptyList()) shouldNotContain "speaker"
    }
})
