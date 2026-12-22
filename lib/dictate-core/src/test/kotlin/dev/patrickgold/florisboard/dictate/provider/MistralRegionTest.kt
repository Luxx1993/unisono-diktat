/*
 * Copyright (C) 2026 Luxx1993
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.provider

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlin.io.path.createTempFile

/** Voxtral 3.1 and the region Mistral's account talks to: EU unless chosen otherwise, and never the other one silently. */
class MistralRegionTest : FunSpec({
    fun audio() = createTempFile(suffix = ".wav").toFile().apply { writeBytes(ByteArray(64)); deleteOnExit() }

    // The region is told apart by its host; a path segment carries it to the mock.
    fun client(server: MockWebServer, host: String) =
        OpenAiCompatibleClient(ProviderConfig(baseUrl = server.url("/$host/v1/").toString(), apiKey = "m-test"))

    test("the EU is the default for files and live, the global endpoint a choice of its own") {
        val preset = ProviderRegistry.MISTRAL
        preset.baseUrl shouldBe "https://api.eu.mistral.ai/v1/"
        ProviderRegistry.regionOf(preset, "")!!.realtimeUrl shouldBe
            "wss://api.eu.mistral.ai/v1/audio/transcriptions/realtime"
        ProviderRegistry.regionOf(preset, "https://api.mistral.ai/v1/")!!.realtimeUrl shouldBe
            "wss://api.mistral.ai/v1/audio/transcriptions/realtime"
        preset.defaultTranscriptionModel shouldBe "voxtral-mini-transcribe-3-1"
    }

    test("dictation sends model, language and every term, and no speaker fields") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"text":"Hallo."}"""))
            val terms = (1..120).map { "Begriff$it" }
            client(server, "api.eu.mistral.ai").transcribe(
                TranscriptionRequest(audioFile = audio(), model = "voxtral-mini-transcribe-3-1", language = "de", keyterms = terms),
            ).text shouldBe "Hallo."
            val request = server.takeRequest()
            val body = request.body.readUtf8()
            request.path shouldBe "/api.eu.mistral.ai/v1/audio/transcriptions"
            body shouldContain "name=\"model\"\r\n\r\nvoxtral-mini-transcribe-3-1"
            body shouldContain "name=\"language\"\r\n\r\nde"
            Regex("name=\"context_bias\"").findAll(body).count() shouldBe 120
            body shouldNotContain "diarize"
            body shouldNotContain "timestamp_granularities"
        }
    }

    test("a file goes out with Small 3.1, on Mistral's own endpoint only") {
        val api = TranscriptionApi.OPENAI_MULTIPART
        fileTranscriptionModel(api, "voxtral-mini-transcribe-3-1", MISTRAL_EU_BASE_URL) shouldBe "voxtral-small-transcribe-3-1"
        fileTranscriptionModel(api, "voxtral-mini-transcribe-3", "https://api.mistral.ai/v1/") shouldBe "voxtral-small-transcribe-3-1"
        fileTranscriptionModel(api, "voxtral-mini", "http://192.168.0.2/v1/") shouldBe "voxtral-mini"
        fileTranscriptionModel(api, "whisper-large-v3", "https://api.groq.com/openai/v1/") shouldBe "whisper-large-v3"
    }

    test("a model the EU does not serve is named as that, after one request") {
        listOf(
            400 to """{"object":"error","message":"Invalid model: voxtral-mini-transcribe-3-1","type":"invalid_model","code":"1500"}""",
            404 to """{"message":"Model voxtral-mini-transcribe-3-1 not found"}""",
        ).forEach { (status, body) ->
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                val request = TranscriptionRequest(
                    audioFile = audio(), model = "voxtral-mini-transcribe-3-1", keyterms = listOf("Estrich"),
                )
                shouldThrow<DictateApiException> { client(server, "api.eu.mistral.ai").transcribe(request) }
                    .kind shouldBe DictateApiException.Kind.MODEL_NOT_IN_REGION
                server.requestCount shouldBe 1
            }
        }
    }

    test("a wrong key or a bad request in the EU is not blamed on the region") {
        listOf(401 to """{"detail":"Unauthorized"}""", 400 to """{"message":"Could not decode audio"}""").forEach { (status, body) ->
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setResponseCode(status).setBody(body))
                val e = shouldThrow<DictateApiException> {
                    client(server, "api.eu.mistral.ai")
                        .transcribe(TranscriptionRequest(audioFile = audio(), model = "voxtral-mini-transcribe-3-1"))
                }
                (e.kind == DictateApiException.Kind.MODEL_NOT_IN_REGION) shouldBe false
            }
        }
    }

    test("the connection test answers for dictation, files and live separately") {
        val models = """{"data":[{"id":"voxtral-mini-transcribe-3-1"},{"id":"x-2612","aliases":["voxtral-small-transcribe-3-1"]}]}"""
        fun live(message: String) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send(message) }
        })
        listOf(
            live("""{"type":"session.created","session":{}}""") to true,
            live("""{"type":"error","error":{"message":"Invalid model"}}""") to false,
            MockResponse().setResponseCode(403) to false,
        ).forEach { (answer, served) ->
            val server = MockWebServer()
            server.enqueue(MockResponse().setBody(models))
            server.enqueue(answer)
            server.start()
            val check = client(server, "api.eu.mistral.ai").checkCredentials()
            server.takeRequest().path shouldBe "/api.eu.mistral.ai/v1/models"
            server.takeRequest().path shouldBe
                "/api.eu.mistral.ai/v1/audio/transcriptions/realtime?model=voxtral-mini-transcribe-realtime-3-1"
            check.regionModels shouldBe RegionModels(dictation = true, file = true, realtime = served)
            runCatching { server.shutdown() }
        }
    }

    test("a model chosen as Global goes to the worldwide host under its plain name, everything else stays in the EU") {
        MockWebServer().use { server ->
            repeat(2) { server.enqueue(MockResponse().setBody("""{"text":"Hallo."}""")) }
            repeat(2) { server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"content":"Hallo."}}]}""")) }
            val eu = client(server, "api.eu.mistral.ai")
            for (suffix in listOf("", MISTRAL_GLOBAL_SUFFIX)) {
                eu.transcribe(TranscriptionRequest(audioFile = audio(), model = "voxtral-mini-transcribe-3-1$suffix"))
            }
            for (suffix in listOf("", MISTRAL_GLOBAL_SUFFIX)) {
                eu.complete(ChatRequest(model = "mistral-5-nano$suffix", messages = listOf(ChatMessage(ChatRole.USER, "Hallo"))))
            }
            val sent = List(4) { server.takeRequest() }
            sent.map { it.path } shouldBe listOf(
                "/api.eu.mistral.ai/v1/audio/transcriptions", "/api.mistral.ai/v1/audio/transcriptions",
                "/api.eu.mistral.ai/v1/chat/completions", "/api.mistral.ai/v1/chat/completions",
            )
            sent.forEach { it.body.readUtf8() shouldNotContain "@global" }
        }
    }

    test("a refusal from the worldwide host is not blamed on the EU") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"message":"Invalid model: x","code":"1500"}"""))
            val e = shouldThrow<DictateApiException> {
                client(server, "api.eu.mistral.ai")
                    .transcribe(TranscriptionRequest(audioFile = audio(), model = "voxtral-mini-transcribe-3-1@global"))
            }
            (e.kind == DictateApiException.Kind.MODEL_NOT_IN_REGION) shouldBe false
            server.requestCount shouldBe 1
        }
    }

    test("live and files follow the region of the model") {
        val eu = MistralRealtimeSession.URL
        mistralLiveEndpoint(MISTRAL_REALTIME_MODEL, eu) shouldBe eu
        mistralLiveEndpoint("$MISTRAL_REALTIME_MODEL@global", eu) shouldBe "wss://api.mistral.ai/v1/audio/transcriptions/realtime"
        fileTranscriptionModel(TranscriptionApi.OPENAI_MULTIPART, "voxtral-mini-transcribe-3-1@global", MISTRAL_EU_BASE_URL) shouldBe
            "voxtral-small-transcribe-3-1@global"
    }

    test("every listed model comes as EU and as Global, the default in the EU") {
        val preset = ProviderRegistry.MISTRAL
        for (list in listOf(preset.curatedTranscriptionModels, preset.curatedChatModels, preset.curatedRealtimeModels)) {
            list.chunked(2).forEach { (eu, global) ->
                global shouldBe eu + MISTRAL_GLOBAL_SUFFIX
                preset.modelLabel(eu).endsWith(" (EU)") shouldBe true
                preset.modelLabel(global) shouldBe preset.modelLabel(eu).replace("(EU)", "(Global)")
            }
        }
        listOf(preset.defaultTranscriptionModel, preset.defaultChatModel, preset.defaultRealtimeModel)
            .none { it!!.endsWith(MISTRAL_GLOBAL_SUFFIX) } shouldBe true
    }

    test("the EU price says its ten percent") {
        ModelPrices.surcharge("mistral", MISTRAL_EU_BASE_URL, "mistral-5-nano@global") shouldBe null
        ModelPrices.chatPrice("mistral", "mistral-5-nano@global") shouldBe ModelPrices.chatPrice("mistral", "mistral-5-nano")
        ModelPrices.surcharge("mistral", MISTRAL_EU_BASE_URL) shouldBe "+10 % (EU)"
        ModelPrices.surcharge("mistral", "https://api.mistral.ai/v1/") shouldBe null
        (ModelPrices.batchPrice("mistral", "voxtral-small-transcribe-3-1") != null) shouldBe true
        (ModelPrices.batchPrice("mistral", "voxtral-mini-transcribe-3-1") != null) shouldBe true
    }
})
