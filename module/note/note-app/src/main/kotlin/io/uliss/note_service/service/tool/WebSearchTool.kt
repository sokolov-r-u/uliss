package io.uliss.note_service.service.tool

import io.uliss.logging.logger.AppLogger
import io.uliss.note_service.dto.internal.WebSearchEvidence
import io.uliss.note_service.exception.WebSearchAbortedException
import org.springframework.ai.tool.annotation.Tool
import org.springframework.ai.tool.annotation.ToolParam
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class WebSearchTool(
    private val chatId: UUID,
    private val search: (String) -> WebSearchEvidence?,
    private val keepLease: () -> Boolean,
    private val onSearchStarted: () -> Unit,
    private val onSearchFinished: () -> Unit,
    private val renderEvidence: (WebSearchEvidence) -> String,
) {
    private val log = AppLogger.of(WebSearchTool::class)
    private val calls = AtomicInteger()

    @Tool(name = "searchWeb", description = "Find evidence and citations for a specific public fact on the web.")
    fun searchWeb(
        @ToolParam(description = "Short search phrase about a public subject. Exclude private information and chat excerpts.")
        query: String,
    ): String {
        val call = calls.incrementAndGet()
        if (call > 2) throw WebSearchAbortedException("chat=$chatId kept requesting web search after the limit")
        val leaseKept = try {
            keepLease()
        } catch (_: RuntimeException) {
            log.warn("chat=$chatId could not extend the turn lease for web search", "searchWeb")
            return UNAVAILABLE
        }
        if (!leaseKept) throw WebSearchAbortedException("chat=$chatId lost the turn lease before web search")
        if (call > 1) return "The web search limit for this reply was reached. Use the available evidence."

        val phrase = query.trim()
        if (phrase.isEmpty() || phrase.length > MAX_QUERY_CHARS ||
            phrase.any(Char::isISOControl) || EMAIL_ADDRESS.containsMatchIn(phrase)
        ) {
            return "Search requires a short phrase about a public subject without personal information."
        }

        onSearchStarted()
        val evidence = try {
            search(phrase)
        } catch (ex: RuntimeException) {
            log.warn("chat=$chatId web search unavailable (${ex.javaClass.simpleName})", "searchWeb")
            return UNAVAILABLE
        } finally {
            onSearchFinished()
        }
        log.info("chat=$chatId web search sourceCount=${evidence?.sources?.size ?: 0}", "searchWeb")
        return evidence?.let(renderEvidence) ?: "Web search could not confirm the requested fact."
    }

    private companion object {
        const val MAX_QUERY_CHARS = 240
        const val UNAVAILABLE = "Web search is unavailable. Use the available evidence and state what could not be verified."
        val EMAIL_ADDRESS = Regex("""[\w.%+-]+@[\w.-]+\.[a-zA-Z]{2,}""")
    }
}
