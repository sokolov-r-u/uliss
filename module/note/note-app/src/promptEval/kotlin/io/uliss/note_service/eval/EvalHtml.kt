package io.uliss.note_service.eval

import io.uliss.note_service.eval.dto.EvalResult
import io.uliss.note_service.eval.dto.EvalRun

object EvalHtml {
    fun index(rows: List<String>): String = page("Prompt evaluation history", buildString {
        append("<table><thead><tr><th>Date (UTC)</th><th>Description</th><th>Scope</th><th>Overall</th><th>Status</th></tr></thead><tbody>")
        rows.forEach { append(it) }
        append("</tbody></table>")
    })

    fun indexRow(run: EvalRun, results: List<EvalResult>): String {
        val candidate = results.filter { it.variant == run.candidate }
        val score = EvalReport.score(EvalReport.averages(candidate)["Overall"])
        val description = run.description ?: run.variants.single { it.id == run.candidate }.model
        return "<tr><td><a href=\"${escape(run.id)}/report.html\">${escape(run.startedAt)}</a></td>" +
            "<td>${escape(description)}</td><td>${escape(EvalReport.scope(run))}</td><td>$score</td>" +
            "<td>${status(run, results)}</td></tr>"
    }

    fun report(run: EvalRun, results: List<EvalResult>): String = page("Prompt evaluation", buildString {
        append("<nav><a href=\"../index.html\">History</a> · <a href=\"report.md\">Markdown</a> · <a href=\"scores.csv\">CSV</a></nav>")
        run.description?.let { append("<p>${escape(it)}</p>") }
        append("<p>${escape(run.startedAt)} · ${escape(EvalReport.scope(run))} · ${status(run, results)} · ")
        append("${results.count { it.error == null && it.grades.isNotEmpty() }}/${run.expectedCases} graded</p>")
        run.repeats?.let { append("<p>Repeats per scenario $it · Parallel cases ${run.parallelism ?: "—"}</p>") }
        append("<p>Judge ${escape(run.judge)} · Corpus ${escape(run.corpus)} · Rubric ${escape(run.rubric)}</p>")
        for (variant in run.variants) {
            val rows = results.filter { it.variant == variant.id }
            append("<h2>${escape(variant.id)} · ${escape(variant.model)}</h2>")
            append("<p>Commit ${escape(variant.commit)}")
            if (variant.uncommittedSource) append(" · uncommitted changes")
            append("</p>")
            append("<p>Chat effort/verbosity ${escape(variant.chatEffort)}/${escape(variant.chatVerbosity)} · ")
            append("Summary effort/verbosity ${escape(variant.summaryEffort)}/${escape(variant.summaryVerbosity)}</p>")
            append("<p>${variant.settings.entries.joinToString(" · ") { "${escape(it.key)} ${escape(it.value ?: "unset")}" }}</p>")
            append("<p>${EvalReport.averages(rows).entries.joinToString(" · ") { "${it.key} ${EvalReport.score(it.value)}" }}</p>")
            for (row in rows.sortedWith(compareBy(EvalResult::scenario, EvalResult::repeat))) {
                val grades = row.grades.joinToString(" · ") { "${escape(it.criterion)} ${it.score}/2" }
                append("<details><summary>${escape(row.scenario)} · repeat ${row.repeat} · ${row.error?.let(::escape) ?: grades}</summary>")
                row.answers.forEachIndexed { index, answer ->
                    append("<h3>Answer ${index + 1}</h3><pre>${escape(answer.text)}</pre>")
                }
                append("<ul>")
                row.grades.forEach { append("<li><strong>${escape(it.criterion)} ${it.score}/2</strong> ${escape(it.evidence)}</li>") }
                append("</ul></details>")
            }
        }
    })

    private fun status(run: EvalRun, results: List<EvalResult>) =
        if (EvalReport.complete(run, results)) "complete" else "incomplete"

    private fun escape(value: String): String = value.replace("&", "&amp;").replace("<", "&lt;")
        .replace(">", "&gt;").replace("\"", "&quot;")

    private fun page(title: String, body: String): String = """
        <!doctype html>
        <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
        <title>$title</title><style>
          :root { color-scheme: light dark; font: 16px/1.5 system-ui, sans-serif; }
          body { max-width: 76rem; margin: 2rem auto; padding: 0 1rem; overflow-wrap: anywhere; }
          table { width: 100%; border-collapse: collapse; } th, td { padding: .6rem; text-align: left; }
          th, td, details { border-bottom: 1px solid GrayText; }
          details { padding: .6rem 0; } summary { cursor: pointer; } pre { white-space: pre-wrap; }
        </style></head><body><main><h1>$title</h1>$body</main></body></html>
    """.trimIndent()
}
