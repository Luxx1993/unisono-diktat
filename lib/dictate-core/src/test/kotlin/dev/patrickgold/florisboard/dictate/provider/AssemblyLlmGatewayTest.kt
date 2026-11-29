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
import io.kotest.matchers.string.shouldContain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/** AssemblyAI rewords through its LLM Gateway: own host per region, raw key, a real answer budget. */
class AssemblyLlmGatewayTest : FunSpec({
    test("the gateway sits next to the API of the same region") {
        ProviderRegistry.assemblyLlmGatewayBaseUrl("https://api.assemblyai.com/") shouldBe
            "https://llm-gateway.assemblyai.com/v1/"
        ProviderRegistry.assemblyLlmGatewayBaseUrl("https://api.eu.assemblyai.com") shouldBe
            "https://llm-gateway.eu.assemblyai.com/v1/"
    }

    test("AssemblyAI rewords with Gemini 3.5 Flash-Lite at low effort, Claude Haiku as fallback") {
        val preset = ProviderRegistry.ASSEMBLYAI
        preset.capabilities.chat shouldBe true
        preset.defaultChatModel shouldBe "gemini-3.5-flash-lite"
        preset.reasoningEffortWhenOff("gemini-3.5-flash-lite") shouldBe "low"
        preset.chatFallbackModel shouldBe "claude-haiku-5-5"
    }

    test("a chat call goes to v1/chat/completions with the raw key and a long answer budget") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"request_id":"r1","choices":[{"message":{"role":"assistant","content":"Hallo Welt."},""" +
                        """"finish_reason":"stop"}],"usage":{"input_tokens":12,"output_tokens":3,"total_tokens":15}}""",
                ),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/").toString(),
                    apiKey = "aai-key",
                    transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC,
                    chatFallbackModel = "claude-haiku-5-5",
                ),
            )
            val result = client.complete(ChatRequest.ofUser("gemini-3.5-flash-lite", "hallo äh welt", reasoningEffort = "low"))
            val recorded = server.takeRequest()

            result.text shouldBe "Hallo Welt."
            recorded.path shouldBe "/v1/chat/completions"
            recorded.getHeader("Authorization") shouldBe "aai-key"
            val body = recorded.body.readUtf8()
            body shouldContain "\"model\":\"gemini-3.5-flash-lite\""
            body shouldContain "\"max_tokens\":16000"
            body shouldContain "\"reasoning_effort\":\"low\""
            body shouldContain "\"fallbacks\":[{\"model\":\"claude-haiku-5-5\"}]"
        }
    }

    test("no fallback when the chosen model is the fallback itself") {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"ok"}}]}"""))
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/").toString(),
                    apiKey = "aai-key",
                    transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC,
                    chatFallbackModel = "claude-haiku-5-5",
                ),
            )
            client.complete(ChatRequest.ofUser("claude-haiku-5-5", "x"))
            server.takeRequest().body.readUtf8().contains("fallbacks") shouldBe false
        }
    }
    test("an invalid-body refusal names the fields and the plain request goes through") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(400).setBody(
                    """{"code":400,"message":"invalid request body","request_id":"r","metadata":{"errors":["fallbacks: not allowed"]}}""",
                ),
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"choices":[{"message":{"content":"Das ist ein Test."}}]}"""))
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/").toString(),
                    apiKey = "aai-key",
                    transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC,
                    chatFallbackModel = "claude-haiku-5-5",
                ),
            )
            val result = client.complete(ChatRequest.ofUser("gemini-3.5-flash-lite", "äh das ist ein test", reasoningEffort = "low"))
            result.text shouldBe "Das ist ein Test."
            server.takeRequest().body.readUtf8() shouldContain "fallbacks"
            val plain = server.takeRequest().body.readUtf8()
            plain.contains("fallbacks") shouldBe false
            plain.contains("reasoning_effort") shouldBe false
            plain shouldContain "\"max_tokens\":8000"
            (client.lastRecoveredError ?: "") shouldContain "fallbacks: not allowed"
        }
    }
    test("a free account gets the plain-language reason and no pointless retry") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(400).setBody(
                    """{"code":400,"message":"invalid request body","request_id":"r",""" +
                        """"metadata":{"errors":["Your account does not have access to this LLM Gateway model"]}}""",
                ),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/").toString(),
                    apiKey = "aai-key",
                    transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC,
                ),
            )
            val error = io.kotest.assertions.throwables.shouldThrow<DictateApiException> {
                client.complete(ChatRequest.ofUser("claude-haiku-5-5", "x"))
            }
            error.kind shouldBe DictateApiException.Kind.QUOTA_EXCEEDED
            (error.message ?: "") shouldContain "nur mit bezahltem Konto"
            server.requestCount shouldBe 1
        }
    }
    test("the rewording models come from the gateway catalog, filtered to what the account can use") {
        MockWebServer().use { server ->
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":[
                      {"id":"future-model-1","retirement_date":0,"available_regions":["us","eu"],
                       "providers":[{"id":"vertex"}],"pricing":{"global":{"prompt":1.5,"completions":7.5},"regional_increase_percent":0.1}},
                      {"id":"gpt-5","retirement_date":1797638400,"available_regions":["us"],"providers":[{"id":"open_ai"}]},
                      {"id":"claude-opus-4-8","retirement_date":0,"available_regions":["eu"],"providers":[{"id":"bedrock"}]},
                      {"id":"mercury-3","retirement_date":0,"available_regions":["us"],"providers":[{"id":"inception_labs"}]},
                      {"id":"claude-haiku-5-5","retirement_date":0,"available_regions":["us","eu"],
                       "providers":[{"id":"bedrock"}],"pricing":{"global":{"prompt":0.2,"completions":1.0},"regional_increase_percent":0.1}}
                    ]}""",
                ),
            )
            val client = OpenAiCompatibleClient(
                ProviderConfig(
                    baseUrl = server.url("/").toString(),
                    apiKey = "aai-key",
                    transcriptionApi = TranscriptionApi.ASSEMBLYAI_ASYNC,
                    curatedModels = listOf("assemblyai-stt-3-7"),
                ),
            )
            val ids = client.listModels().map { it.id }
            server.takeRequest().path shouldBe "/v1/models"
            ids shouldBe listOf("assemblyai-stt-3-7", "future-model-1", "claude-haiku-5-5")
            // $1.50 / $7.50 plus the 10 % regional surcharge, at 1.1215 $/€.
            ModelPrices.chatPrice("assemblyai", "future-model-1") shouldBe ModelPrices.ChatPrice(1.4712, 7.3562)
            // The catalog's current price wins over the table's (here: a doubled price at AssemblyAI).
            ModelPrices.chatPrice("assemblyai", "claude-haiku-5-5") shouldBe ModelPrices.ChatPrice(0.1962, 0.9808)
        }
    }
})
