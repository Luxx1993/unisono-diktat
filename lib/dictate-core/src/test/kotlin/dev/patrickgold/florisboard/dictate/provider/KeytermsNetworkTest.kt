package dev.patrickgold.florisboard.dictate.provider

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.io.path.createTempFile

/**
 * The keyterm list in each provider's own field, shaped after its docs (read 2026-12-10), and the one
 * retry without it when a provider refuses the request.
 */
class KeytermsNetworkTest : FunSpec({
    fun audio() = createTempFile(suffix = ".mp3").toFile().apply { writeBytes("ID3-test-audio".encodeToByteArray()) }

    val terms = listOf("Frau Kaya", "Estrich", "Messprotokoll")

    fun client(server: MockWebServer, path: String, api: TranscriptionApi) = OpenAiCompatibleClient(
        ProviderConfig(baseUrl = server.url(path).toString(), apiKey = "k", transcriptionApi = api),
    )

    test("ElevenLabs gets one keyterms part per term") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
            client(server, "/v1/", TranscriptionApi.ELEVENLABS_MULTIPART)
                .transcribe(TranscriptionRequest(audioFile = audio(), model = "scribe_v2", keyterms = terms))
            val body = server.takeRequest().body.readUtf8()

            body shouldContain "name=\"keyterms\"\r\n\r\nFrau Kaya\r\n"
            body shouldContain "name=\"keyterms\"\r\n\r\nEstrich\r\n"
            body shouldContain "name=\"keyterms\"\r\n\r\nMessprotokoll\r\n"
        }
    }

    test("Scribe v1 has no keyterms, and an empty list sends none") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
            val c = client(server, "/v1/", TranscriptionApi.ELEVENLABS_MULTIPART)
            c.transcribe(TranscriptionRequest(audioFile = audio(), model = "scribe_v1", keyterms = terms))
            c.transcribe(TranscriptionRequest(audioFile = audio(), model = "scribe_v2"))

            server.takeRequest().body.readUtf8() shouldNotContain "keyterms"
            server.takeRequest().body.readUtf8() shouldNotContain "keyterms"
        }
    }

    test("a refused list is dropped once and the transcript still comes") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"detail":{"message":"invalid keyterms"}}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Guten Morgen, Frau Kaya."}"""))
            val result = client(server, "/v1/", TranscriptionApi.ELEVENLABS_MULTIPART)
                .transcribe(TranscriptionRequest(audioFile = audio(), model = "scribe_v2", keyterms = terms))

            result.text shouldBe "Guten Morgen, Frau Kaya."
            server.takeRequest().body.readUtf8() shouldContain "keyterms"
            server.takeRequest().body.readUtf8() shouldNotContain "keyterms"
        }
    }

    test("without a list, a 400 is not asked twice") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"detail":{"message":"bad audio"}}"""))
            shouldThrow<DictateApiException> {
                client(server, "/v1/", TranscriptionApi.ELEVENLABS_MULTIPART)
                    .transcribe(TranscriptionRequest(audioFile = audio(), model = "scribe_v2"))
            }
            server.requestCount shouldBe 1
        }
    }

    test("AssemblyAI gets keyterms_prompt in the job") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"upload_url":"https://cdn.example/upload/1"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t1","status":"queued"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t1","status":"completed","text":"Hallo"}"""))
            client(server, "/", TranscriptionApi.ASSEMBLYAI_ASYNC).transcribe(
                TranscriptionRequest(audioFile = audio(), model = "universal-3-5-pro", language = "de", keyterms = terms),
            )
            server.takeRequest() // upload
            val create = server.takeRequest().body.readUtf8()

            create shouldContain "\"keyterms_prompt\":[\"Frau Kaya\",\"Estrich\",\"Messprotokoll\"]"
        }
    }

    test("Deepgram Nova-3 gets one keyterm parameter per term, URL-encoded") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"results":{"channels":[{"alternatives":[{"transcript":"Hallo"}]}]}}"""),
            )
            client(server, "/v1/", TranscriptionApi.DEEPGRAM)
                .transcribe(TranscriptionRequest(audioFile = audio(), model = "nova-3", keyterms = terms))
            val path = server.takeRequest().path.orEmpty()

            path shouldContain "&keyterm=Frau%20Kaya&keyterm=Estrich&keyterm=Messprotokoll"
            path shouldNotContain "keywords"
        }
    }

    test("older Deepgram models boost the single words through keywords") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"results":{"channels":[{"alternatives":[{"transcript":"Hallo"}]}]}}"""),
            )
            client(server, "/v1/", TranscriptionApi.DEEPGRAM)
                .transcribe(TranscriptionRequest(audioFile = audio(), model = "nova-2", keyterms = terms))
            val path = server.takeRequest().path.orEmpty()

            path shouldContain "&keywords=Estrich&keywords=Messprotokoll"
            path shouldNotContain "keyterm="
            path shouldNotContain "Kaya"
        }
    }

    test("Mistral gets one context_bias part per phrase") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
            OpenAiCompatibleClient(ProviderConfig(baseUrl = server.url("/api.mistral.ai/v1/").toString(), apiKey = "m"))
                .transcribe(TranscriptionRequest(audioFile = audio(), model = "voxtral-mini-latest", keyterms = terms))
            val body = server.takeRequest().body.readUtf8()

            body shouldContain "name=\"context_bias\"\r\n\r\nFrau Kaya\r\n"
            body shouldContain "name=\"context_bias\"\r\n\r\nMessprotokoll\r\n"
        }
    }

    test("OpenAI has no field of its own and gets no stray one") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
            OpenAiCompatibleClient(ProviderConfig(baseUrl = server.url("/v1/").toString(), apiKey = "o"))
                .transcribe(
                    TranscriptionRequest(
                        audioFile = audio(), model = "gpt-4o-transcribe", prompt = "Frau Kaya, Estrich", keyterms = terms,
                    ),
                )
            val body = server.takeRequest().body.readUtf8()

            body shouldContain "name=\"prompt\"\r\n\r\nFrau Kaya, Estrich"
            body shouldNotContain "context_bias"
            body shouldNotContain "keyterms"
        }
    }

    test("Gladia gets the vocabulary switch and the list") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"audio_url":"https://api.gladia.io/file/1"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"g1"}"""))
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"id":"g1","status":"done","result":{"transcription":{"full_transcript":"Hallo"}}}"""),
            )
            val result = client(server, "/", TranscriptionApi.GLADIA_ASYNC)
                .transcribe(TranscriptionRequest(audioFile = audio(), model = "solaria-1", keyterms = terms))
            server.takeRequest() // upload
            val create = server.takeRequest().body.readUtf8()

            create shouldContain "\"custom_vocabulary\":true"
            create shouldContain "\"custom_vocabulary_config\":{\"vocabulary\":[\"Frau Kaya\",\"Estrich\",\"Messprotokoll\"]}"
            result.text shouldBe "Hallo"
        }
    }

    test("Soniox keeps a plain prompt as a string and gets the object form with terms") {
        MockWebServer().use { server ->
            for (round in 1..2) {
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"f$round"}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t$round","status":"queued"}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"id":"t$round","status":"completed"}"""))
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"Hallo"}"""))
                server.enqueue(MockResponse().setResponseCode(204))
                server.enqueue(MockResponse().setResponseCode(204))
            }
            val c = client(server, "/v1/", TranscriptionApi.SONIOX_ASYNC)
            c.transcribe(TranscriptionRequest(audioFile = audio(), model = "stt-async-v3", prompt = "Baustelle"))
            server.takeRequest() // upload
            val plain = server.takeRequest().body.readUtf8()
            repeat(4) { server.takeRequest() }
            c.transcribe(TranscriptionRequest(audioFile = audio(), model = "stt-async-v3", prompt = "Baustelle", keyterms = terms))
            server.takeRequest() // upload
            val withTerms = server.takeRequest().body.readUtf8()

            plain shouldContain "\"context\":\"Baustelle\""
            withTerms shouldContain "\"context\":{\"text\":\"Baustelle\",\"terms\":[\"Frau Kaya\",\"Estrich\",\"Messprotokoll\"]}"
        }
    }
})
