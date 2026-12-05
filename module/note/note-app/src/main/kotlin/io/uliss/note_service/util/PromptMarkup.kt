package io.uliss.note_service.util

/** Delimits inserted model context. Only application-owned tag names and attributes go into [block]. */
internal object PromptMarkup {
    fun block(tag: String, content: String, attributes: String = ""): String = buildString {
        appendLine("<$tag$attributes>")
        val body = trimBlankLines(content)
        if (body.isNotEmpty()) appendLine(body)
        append("</$tag>")
    }

    fun escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun trimBlankLines(text: String): String =
        text.lines().dropWhile(String::isBlank).dropLastWhile(String::isBlank).joinToString("\n")
}
