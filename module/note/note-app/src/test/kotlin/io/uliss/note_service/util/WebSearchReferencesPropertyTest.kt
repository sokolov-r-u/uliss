package io.uliss.note_service.util

import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.dto.internal.WebSearchSource
import net.jqwik.api.ForAll
import net.jqwik.api.Example
import net.jqwik.api.Property
import net.jqwik.api.constraints.IntRange
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebSearchReferencesPropertyTest {
    @Example
    fun `the registered citation resolves without revealing its URL in the evidence block`() {
        val url = "https://example.test/label"
        val references = WebSearchReferences()
        val evidence = WebSearchEvidence(
            "Shore published it in 1971 [catalog]($url).",
            listOf(WebSearchSource("Catalog <$url>", url)),
            Instant.EPOCH,
        )

        val rendered = references.renderEvidence(evidence)

        assertTrue("Shore published it in 1971" in rendered)
        assertFalse(url in rendered)
        assertEquals("[1](<$url>)", references.renderChunk("[1][web-source-1]") + references.finish())
    }

    @Example
    fun `saved evidence keeps its claim when an older excerpt contains only a citation link`() {
        val url = "https://example.test/label"
        val marker = "([example.test]($url))"
        val claim = "The original release was distributed by Shore Records."
        val secondClaim = "Shore Records also distributed the first reissue."
        val evidence = WebSearchEvidence(
            "$claim $marker $secondClaim $marker", listOf(WebSearchSource("Catalog", url, "$marker $marker")), Instant.EPOCH,
        )

        val rendered = WebSearchReferences().renderEvidence(evidence)

        assertTrue(rendered.contains("[1][web-source-1] — Catalog\n$claim"))
        assertTrue(rendered.contains(secondClaim))
        assertFalse(rendered.contains(marker))
    }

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
