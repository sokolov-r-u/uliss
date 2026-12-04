package io.uliss.note_service.service.tool

import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.dto.internal.WebSearchSource
import io.uliss.note_service.exception.WebSearchAbortedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WebSearchToolTest {
    private val evidence = WebSearchEvidence(
        "The album came out in 1971.",
        listOf(WebSearchSource("Catalog", "https://catalog.example/satori")),
        Instant.EPOCH,
    )
    private val activity = mutableListOf<String>()

    @Test
    fun `one attempt performs one public search and repeated requests end the loop`() {
        val queries = mutableListOf<String>()
        val search = tool {
            queries += it
            evidence
        }

        assertEquals(evidence.text, search.searchWeb("  Satori release  "))
        assertTrue(search.searchWeb("second search").contains("limit"))
        assertFailsWith<WebSearchAbortedException> { search.searchWeb("third search") }
        assertEquals(listOf("Satori release"), queries)
        assertEquals(listOf("started", "finished"), activity)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "  ", "user@example.test", "what happened\nprivate note"])
    fun `invalid queries never reach the provider or report searching`(query: String) {
        assertTrue(tool { error("Unexpected provider call") }.searchWeb(query).contains("public"))
        assertTrue(activity.isEmpty())
    }

    @Test
    fun `a lost lease aborts the tool before searching`() {
        assertFailsWith<WebSearchAbortedException> {
            tool(keepLease = { false }) { error("Unexpected provider call") }.searchWeb("Satori release")
        }
        assertTrue(activity.isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `empty results and provider failures return control to the model`(fails: Boolean) {
        val search = tool {
            if (fails) error("Provider failed")
            null
        }
        val result = search.searchWeb("Satori release")
        assertTrue(result.contains(if (fails) "unavailable" else "could not confirm"))
        assertEquals(listOf("started", "finished"), activity)
    }

    private fun tool(keepLease: () -> Boolean = { true }, search: (String) -> WebSearchEvidence?) = WebSearchTool(
        chatId = UUID.randomUUID(),
        search = search,
        keepLease = keepLease,
        onSearchStarted = { activity += "started" },
        onSearchFinished = { activity += "finished" },
        renderEvidence = { it.text },
    )
}
