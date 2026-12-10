package dev.patrickgold.florisboard.dictate.provider

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.io.path.createTempFile

/**
 * Speakers and timestamps from each provider that has them: what goes out when the import asks for
 * them, and how the answer becomes paragraphs. The answers are shaped after each provider's docs;
 * AssemblyAI's is the real one for the two-speaker test recording (Frau Kaya and Herr Schneider).
 */
class SpeakerSegmentsNetworkTest : FunSpec({
    fun audio() = createTempFile(suffix = ".mp3").toFile().apply { writeBytes("ID3-test-audio".encodeToByteArray()) }

    fun numbered(result: TranscriptionResult) = TranscriptSegments.numberSpeakers(result.segments).first

    test("ElevenLabs asks for diarization and word timings, and groups the words by speaker_id") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"language_code":"deu","language_probability":0.99,
                     "text":"Guten Morgen, Herr Schneider. Guten Morgen, Frau Kaya.",
                     "words":[
                      {"text":"Guten","type":"word","start":0.1,"end":0.4,"speaker_id":"speaker_0","logprob":-0.1},
                      {"text":" ","type":"spacing","start":0.4,"end":0.5,"speaker_id":"speaker_0"},
                      {"text":"Morgen,","type":"word","start":0.5,"end":0.9,"speaker_id":"speaker_0"},
                      {"text":" ","type":"spacing","start":0.9,"end":1.0,"speaker_id":"speaker_0"},
                      {"text":"Herr","type":"word","start":1.0,"end":1.2,"speaker_id":"speaker_0"},
                      {"text":" ","type":"spacing","start":1.2,"end":1.3,"speaker_id":"speaker_0"},
                      {"text":"Schneider.","type":"word","start":1.3,"end":2.0,"speaker_id":"speaker_0"},
                      {"text":" ","type":"spacing","start":2.0,"end":5.2,"speaker_id":"speaker_0"},
                      {"text":"Guten","type":"word","start":5.2,"end":5.5,"speaker_id":"speaker_1"},
                      {"text":" ","type":"spacing","start":5.5,"end":5.6,"speaker_id":"speaker_1"},
                      {"text":"Morgen,","type":"word","start":5.6,"end":6.0,"speaker_id":"speaker_1"},
                      {"text":" ","type":"spacing","start":6.0,"end":6.1,"speaker_id":"speaker_1"},
                      {"text":"Frau","type":"word","start":6.1,"end":6.3,"speaker_id":"speaker_1"},
                      {"text":" ","type":"spacing","start":6.3,"end":6.4,"speaker_id":"speaker_1"},
                      {"text":"Kaya.","type":"word","start":6.4,"end":7.0,"speaker_id":"speaker_1"}
                     ]}
                    """.trimIndent(),
                ),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/v1/").toString(),
                    apiKey = "xi-test",
                    transcriptionApi = TranscriptionApi.ELEVENLABS_MULTIPART,
                ),
            )
            val result = client.transcribe(
                TranscriptionRequest(audioFile = audio(), model = "scribe_v2", language = "de", diarize = true),
            )
            val body = server.takeRequest().body.readUtf8()

            body shouldContain "name=\"diarize\"\r\n\r\ntrue"
            body shouldContain "name=\"timestamps_granularity\"\r\n\r\nword"
            result.text shouldBe "Guten Morgen, Herr Schneider. Guten Morgen, Frau Kaya."
            numbered(result) shouldBe listOf(
                TranscriptSegment(0.1, 2.0, "1", "Guten Morgen, Herr Schneider."),
                TranscriptSegment(5.2, 7.0, "2", "Guten Morgen, Frau Kaya."),
            )
        }
    }

    test("a dictation asks ElevenLabs for neither, and gets no segments") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/v1/").toString(),
                    apiKey = "xi-test",
                    transcriptionApi = TranscriptionApi.ELEVENLABS_MULTIPART,
                ),
            )
            val result = client.transcribe(TranscriptionRequest(audioFile = audio(), model = "scribe_v2"))
            val body = server.takeRequest().body.readUtf8()

            body shouldNotContain "diarize"
            body shouldNotContain "timestamps_granularity"
            result.segments shouldBe emptyList()
        }
    }

    test("AssemblyAI asks for speaker_labels in German and reads the utterances (milliseconds)") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"upload_url":"https://cdn.example/upload/1"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t1","status":"queued"}"""))
            // The real answer for the test recording, words left out by the tool that fetched it —
            // except in the last turn, which carries them to take the word path as well.
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"id":"t1","status":"completed","language_code":"de",
                     "text":"Guten Morgen, Herr Schneider. Wie weit sind die Estricharbeiten im zweiten Obergeschoss? Guten Morgen, Frau Kaya. Der Estrich ist eingebracht. Er braucht aber noch etwa 2 Wochen zum Trocknen. Dann verschieben wir den Bodenbelag auf Anfang Februar. Können Sie mir die Messprotokolle schicken? Ja, die schicke ich Ihnen bis Freitag per E-Mail.",
                     "utterances":[
                      {"speaker":"A","text":"Guten Morgen, Herr Schneider. Wie weit sind die Estricharbeiten im zweiten Obergeschoss?","confidence":0.977,"start":96,"end":5197},
                      {"speaker":"B","text":"Guten Morgen, Frau Kaya. Der Estrich ist eingebracht. Er braucht aber noch etwa 2 Wochen zum Trocknen.","confidence":0.998,"start":5197,"end":14502},
                      {"speaker":"A","text":"Dann verschieben wir den Bodenbelag auf Anfang Februar. Können Sie mir die Messprotokolle schicken?","confidence":0.999,"start":14502,"end":21721},
                      {"speaker":"B","text":"Ja, die schicke ich Ihnen bis Freitag per E-Mail.","confidence":0.999,"start":21721,"end":26550,
                       "words":[
                        {"text":"Ja,","start":21721,"end":22000,"confidence":0.99,"speaker":"B"},
                        {"text":"die","start":22050,"end":22200,"confidence":0.99,"speaker":"B"},
                        {"text":"schicke","start":22250,"end":22600,"confidence":0.99,"speaker":"B"},
                        {"text":"ich","start":22650,"end":22800,"confidence":0.99,"speaker":"B"},
                        {"text":"Ihnen","start":22850,"end":23200,"confidence":0.99,"speaker":"B"},
                        {"text":"bis","start":23250,"end":23400,"confidence":0.99,"speaker":"B"},
                        {"text":"Freitag","start":23450,"end":23900,"confidence":0.99,"speaker":"B"},
                        {"text":"per","start":23950,"end":24100,"confidence":0.99,"speaker":"B"},
                        {"text":"E-Mail.","start":24150,"end":26550,"confidence":0.99,"speaker":"B"}
                       ]}
                     ]}
                    """.trimIndent(),
                ),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/").toString(),
                    apiKey = "aai-test",
                    transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC,
                ),
            )
            val result = client.transcribe(
                TranscriptionRequest(audioFile = audio(), model = "universal-3-5-pro", language = "de", diarize = true),
            )
            server.takeRequest() // upload
            val create = server.takeRequest().body.readUtf8()

            create shouldContain "\"speaker_labels\":true"
            create shouldContain "\"language_code\":\"de\""
            val segments = numbered(result)
            segments.map { it.speaker } shouldBe listOf("1", "2", "1", "2")
            segments.first() shouldBe TranscriptSegment(
                0.096, 5.197, "1", "Guten Morgen, Herr Schneider. Wie weit sind die Estricharbeiten im zweiten Obergeschoss?",
            )
            segments.last() shouldBe TranscriptSegment(21.721, 26.55, "2", "Ja, die schicke ich Ihnen bis Freitag per E-Mail.")

            TranscriptFormat.format(segments) { "Sprecher $it" }.text shouldBe """
                [00:00] Sprecher 1: Guten Morgen, Herr Schneider. Wie weit sind die Estricharbeiten im zweiten Obergeschoss?

                [00:05] Sprecher 2: Guten Morgen, Frau Kaya. Der Estrich ist eingebracht. Er braucht aber noch etwa 2 Wochen zum Trocknen.

                [00:14] Sprecher 1: Dann verschieben wir den Bodenbelag auf Anfang Februar. Können Sie mir die Messprotokolle schicken?

                [00:21] Sprecher 2: Ja, die schicke ich Ihnen bis Freitag per E-Mail.
            """.trimIndent()
        }
    }

    test("AssemblyAI without the flag sends no speaker_labels") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"upload_url":"https://cdn.example/upload/1"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t1","status":"queued"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t1","status":"completed","text":"Hallo"}"""))
            val client = OpenAiCompatibleClient(
                ProviderConfig(baseUrl = server.url("/").toString(), apiKey = "k", transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC),
            )
            val result = client.transcribe(TranscriptionRequest(audioFile = audio(), model = "universal-3-5-pro", language = "de"))
            server.takeRequest()
            server.takeRequest().body.readUtf8() shouldNotContain "speaker_labels"
            result.text shouldBe "Hallo"
            result.segments shouldBe emptyList()
        }
    }

    test("Mistral asks for diarization with segment timestamps and merges a speaker's segments") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"model":"voxtral-mini-latest","text":"Guten Morgen. Wie weit sind Sie? Fast fertig.","language":"de",
                     "segments":[
                      {"type":"transcription_segment","text":" Guten Morgen.","start":0.2,"end":1.1,"speaker_id":"speaker_1"},
                      {"type":"transcription_segment","text":" Wie weit sind Sie?","start":1.3,"end":2.4,"speaker_id":"speaker_1"},
                      {"type":"transcription_segment","text":" Fast fertig.","start":3.0,"end":3.9,"speaker_id":"speaker_2"}
                     ],
                     "usage":{"prompt_audio_seconds":4}}
                    """.trimIndent(),
                ),
            )
            // Mistral's own endpoint is told apart by its host; a path segment carries it to the mock.
            val client = OpenAiCompatibleClient(
                ProviderConfig(baseUrl = server.url("/api.mistral.ai/v1/").toString(), apiKey = "m-test"),
            )
            val result = client.transcribe(
                TranscriptionRequest(audioFile = audio(), model = "voxtral-mini-latest", language = "de", diarize = true),
            )
            val body = server.takeRequest().body.readUtf8()

            body shouldContain "name=\"diarize\"\r\n\r\ntrue"
            body shouldContain "name=\"timestamp_granularities\"\r\n\r\nsegment"
            numbered(result) shouldBe listOf(
                TranscriptSegment(0.2, 2.4, "1", "Guten Morgen. Wie weit sind Sie?"),
                TranscriptSegment(3.0, 3.9, "2", "Fast fertig."),
            )
        }
    }

    test("Deepgram asks for diarize and utterances and reads the numbered speakers") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"metadata":{"request_id":"r1"},
                     "results":{
                      "channels":[{"alternatives":[{"transcript":"Guten Morgen. Hallo.","confidence":0.99}]}],
                      "utterances":[
                       {"start":0.08,"end":1.2,"confidence":0.98,"channel":0,"transcript":"Guten Morgen.","speaker":0,"id":"u1"},
                       {"start":1.9,"end":2.6,"confidence":0.97,"channel":0,"transcript":"Hallo.","speaker":1,"id":"u2"}
                      ]}}
                    """.trimIndent(),
                ),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(baseUrl = server.url("/v1/").toString(), apiKey = "dg", transcriptionApi = TranscriptionApi.DEEPGRAM),
            )
            val result = client.transcribe(
                TranscriptionRequest(audioFile = audio(), model = "nova-3", language = "de", diarize = true),
            )
            val path = server.takeRequest().path.orEmpty()

            path shouldContain "diarize=true"
            path shouldContain "utterances=true"
            result.text shouldBe "Guten Morgen. Hallo."
            numbered(result) shouldBe listOf(
                TranscriptSegment(0.08, 1.2, "1", "Guten Morgen."),
                TranscriptSegment(1.9, 2.6, "2", "Hallo."),
            )
        }
    }

    test("an answer whose segments cannot be read still gives its text") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"text":"Hallo Welt","words":[{"text":null,"type":"word","start":"bad"}]}"""),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/v1/").toString(),
                    apiKey = "xi-test",
                    transcriptionApi = TranscriptionApi.ELEVENLABS_MULTIPART,
                ),
            )
            val result = client.transcribe(
                TranscriptionRequest(audioFile = audio(), model = "scribe_v2", diarize = true),
            )
            result.text shouldBe "Hallo Welt"
            result.segments shouldBe emptyList()
        }
    }
})
