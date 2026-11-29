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

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/** Catalogs that carry prices replace the table's figures once the picker has loaded them. */
class LiveCatalogPricesTest : FunSpec({
    fun client(server: MockWebServer, providerId: String, api: TranscriptionApi = TranscriptionApi.OPENAI_MULTIPART) =
        OpenAiCompatibleClient(
            ProviderConfig(
                baseUrl = server.url("/v1/").toString(), apiKey = "k",
                transcriptionApi = api, providerId = providerId,
            ),
        )

    test("OpenRouter's per-token prices become per-million, speech models are left out") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[
                      {"id":"live/test-chat","architecture":{"output_modalities":["text"]},
                       "pricing":{"prompt":"0.0000002","completion":"0.000001"}},
                      {"id":"live/test-stt","architecture":{"output_modalities":["transcription"]},
                       "pricing":{"prompt":"0.0001","completion":"0"}}
                    ]}""",
                ),
            )
            client(server, "openrouter", TranscriptionApi.OPENROUTER_MULTIPART).listModels()
            // $0.20 / $1.00 per 1M at 1.1215 $/€.
            ModelPrices.chatPrice("openrouter", "live/test-chat") shouldBe ModelPrices.ChatPrice(0.1783, 0.8917)
            ModelPrices.chatPrice("openrouter", "live/test-stt") shouldBe null
        }
    }

    test("DeepInfra's metadata prices per million and Together's flat ones are read too") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[{"id":"live/di-model","metadata":{"pricing":{"input_tokens":1.0,"output_tokens":2.0}}}]}""",
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[{"id":"live/tg-model","pricing":{"input":0.5,"output":1.5}}]}""",
                ),
            )
            client(server, "deepinfra").listModels()
            client(server, "together").listModels()
            ModelPrices.chatPrice("deepinfra", "live/di-model") shouldBe ModelPrices.ChatPrice(0.8917, 1.7833)
            ModelPrices.chatPrice("together", "live/tg-model") shouldBe ModelPrices.ChatPrice(0.4458, 1.3375)
        }
    }
})
