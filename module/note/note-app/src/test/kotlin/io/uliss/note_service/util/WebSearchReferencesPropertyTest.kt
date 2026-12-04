package io.uliss.note_service.util

import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.dto.internal.WebSearchSource
import net.jqwik.api.ForAll
import net.jqwik.api.Property
import net.jqwik.api.constraints.IntRange
import java.time.Instant
import kotlin.test.assertEquals

class WebSearchReferencesPropertyTest {
    @Property
    fun `an annotated citation always resolves to its server URL across streamed chunk boundaries`(
        @ForAll @IntRange(min = 1, max = 72) chunkSize: Int,
    ) {
        val source = "https://catalog.example/satori"
        val references = WebSearchReferences()
        references.renderEvidence(WebSearchEvidence("1971", listOf(WebSearchSource("Catalog", source)), Instant.EPOCH))
        val reply = "The album [1][web-source-1]. Unknown [9][web-source-9].\n\n[web-source-1]: https://unrelated.example/"

        val shown = reply.chunked(chunkSize).joinToString("", transform = references::renderChunk) + references.finish()

        assertEquals("The album [1](<$source>). Unknown \\[9\\].\n\n[web-source-1]: https://unrelated.example/", shown)
    }
}
