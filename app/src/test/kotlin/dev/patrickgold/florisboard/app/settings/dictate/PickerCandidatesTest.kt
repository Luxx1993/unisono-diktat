package dev.patrickgold.florisboard.app.settings.dictate

import dev.patrickgold.florisboard.dictate.provider.ProviderRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PickerCandidatesTest {
    private val mistral = ProviderRegistry.MISTRAL
    private val catalog = listOf("codestral-2508", "mistral-small-latest", "mistral-small-2603")

    private fun mistral(current: String = "", query: String = "") =
        pickerCandidates(mistral, mistral.curatedChatModels, catalog, current, query)

    @Test
    fun `Mistral opens with the curated models and the current choice`() {
        assertEquals(mistral.curatedChatModels, mistral())
        assertEquals(mistral.curatedChatModels + "codestral-2508", mistral(current = "codestral-2508"))
    }

    @Test
    fun `a search reaches the whole catalog by id and by name`() {
        assertEquals(listOf("codestral-2508"), mistral(query = "codes"))
        assertEquals(listOf("mistral-small-2603", "mistral-small-2603@global"), mistral(query = "Mistral Small"))
        assertEquals(listOf("mistral-small-2603", "mistral-small-2603@global", "mistral-small-latest"), mistral(query = "mistral-small"))
    }

    @Test
    fun `every listed Mistral model has a name`() {
        (mistral.curatedChatModels + mistral.curatedTranscriptionModels + mistral.curatedRealtimeModels)
            .forEach { assertTrue(mistral.modelLabel(it) != it, it) }
    }

    @Test
    fun `other providers list their catalog as before`() {
        val groq = ProviderRegistry.GROQ
        assertEquals(listOf("a", "b", "c"), pickerCandidates(groq, listOf("a"), listOf("b", "a"), "c", ""))
        assertEquals("a", groq.modelLabel("a"))
    }
}
