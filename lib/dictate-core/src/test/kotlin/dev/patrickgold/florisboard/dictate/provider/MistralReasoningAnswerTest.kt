package dev.patrickgold.florisboard.dictate.provider

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/** Mistral's reasoning models (5 Nano, 5 Flash, Large 4) answer with a list of chunks instead of a string. */
class MistralReasoningAnswerTest : FunSpec({

    suspend fun answer(vararg contents: String): String {
        val server = MockWebServer()
        contents.forEach {
            server.enqueue(MockResponse().setBody("""{"choices":[{"message":{"role":"assistant","content":$it}}]}"""))
        }
        server.start()
        try {
            return OpenAiCompatibleClient
                .from(ProviderRegistry.MISTRAL, "k", baseUrlOverride = server.url("/v1/").toString())
                .complete(ChatRequest.ofUser("mistral-5-nano", "x")).text
        } finally {
            server.shutdown()
        }
    }

    val thinking = """{"type":"thinking","thinking":[{"type":"text","text":"Hmm."}]}"""

    test("only the text chunks are the answer, never the thinking") {
        answer("""[$thinking,{"type":"text","text":"Das ist "},{"type":"text","text":"ein Test."}]""") shouldBe "Das ist ein Test."
    }

    test("a plain string still works") {
        answer("\"Das ist ein Test.\"") shouldBe "Das ist ein Test."
    }

    test("thinking without an answer is no answer") {
        shouldThrow<DictateApiException> { answer("[$thinking]", "[$thinking]") }.message.orEmpty() shouldContain "reasoning only"
    }
})
