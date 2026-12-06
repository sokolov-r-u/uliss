package io.uliss.note_service.eval

import io.uliss.note_service.eval.dto.EvalResult
import io.uliss.note_service.eval.dto.EvalRun
import io.uliss.note_service.eval.dto.EvalVariant
import io.uliss.note_service.eval.dto.ScenarioKind
import java.util.Locale

object EvalReport {
    fun compatible(before: EvalRun, after: EvalRun): Boolean =
        before.corpus == after.corpus && before.rubric == after.rubric && before.judge == after.judge &&
            scope(before) == scope(after)

    fun scope(run: EvalRun): String = run.scope
        ?: if (run.variants.any { it.settings["web-search"] == "fixture" }) "web-search" else "full"

    fun equivalentApiSettings(before: EvalVariant, after: EvalVariant): Boolean {
        fun tokenLimit(variant: EvalVariant) = variant.settings["max-output-tokens"]
            ?: variant.settings["max-completion-tokens"] ?: variant.settings["max-tokens"]
        return before.model == after.model && before.chatEffort == after.chatEffort &&
            before.summaryEffort == after.summaryEffort && before.chatVerbosity == after.chatVerbosity &&
            before.summaryVerbosity == after.summaryVerbosity && tokenLimit(before) == tokenLimit(after) &&
            listOf("temperature", "chat-temperature", "top-p", "timeout", "max-retries").all { before.settings[it] == after.settings[it] }
    }

    fun complete(run: EvalRun, results: List<EvalResult>): Boolean =
        run.finished && results.size == run.expectedCases &&
            (run.variants.size != 2 || equivalentApiSettings(run.variants.first(), run.variants.last())) &&
            results.all { it.error == null && it.grades.isNotEmpty() }

    fun averages(results: List<EvalResult>): Map<String, Double> {
        val scenarioScores = results.filter { it.error == null && it.grades.isNotEmpty() }
            .groupBy { it.kind to it.scenario }
            .mapValues { (_, repetitions) -> repetitions.map { row -> row.grades.map { it.score / 2.0 }.average() }.average() }
        return linkedMapOf(
            "Chat" to scenarioScores.filterKeys { it.first != ScenarioKind.SUMMARY }.values.average(),
            "Single turn" to scenarioScores.filterKeys { it.first == ScenarioKind.CHAT }.values.average(),
            "Dialogue" to scenarioScores.filterKeys { it.first == ScenarioKind.DIALOGUE }.values.average(),
            "Summary" to scenarioScores.filterKeys { it.first == ScenarioKind.SUMMARY }.values.average(),
            "Overall" to scenarioScores.values.average(),
        ).filterValues { it.isFinite() }
    }

    fun score(value: Double?): String = value?.let { String.format(Locale.ROOT, "%.1f%%", it * 100) } ?: "—"

    fun comparison(
        beforeLabel: String,
        before: List<EvalResult>,
        afterLabel: String,
        after: List<EvalResult>,
        afterRun: EvalRun? = null,
    ): String {
        val old = before.associateBy { it.scenario to it.repeat }
        val new = after.associateBy { it.scenario to it.repeat }
        val paired = old.keys.intersect(new.keys).filter {
            old.getValue(it).error == null && new.getValue(it).error == null &&
                old.getValue(it).grades.isNotEmpty() && new.getValue(it).grades.isNotEmpty()
        }.toSet()
        val previousAverages = averages(paired.map(old::getValue))
        val currentAverages = averages(paired.map(new::getValue))
        val expected = maxOf(afterRun?.let { it.expectedCases / it.variants.size } ?: 0, (old.keys + new.keys).size)
        val expectedCriteria = afterRun?.criteriaByScenario.orEmpty()
        return buildString {
            appendLine("Comparing `$beforeLabel` with `$afterLabel`. Paired results: ${paired.size}/$expected.")
            if (paired.size < expected) appendLine("Partial comparison. Aggregates use the available pairs.")
            appendLine()
            appendLine("| Measure | Before | After | Change (pp) | Pairs |")
            appendLine("|---|---:|---:|---:|---:|")
            for (group in listOf("Chat", "Single turn", "Dialogue", "Summary", "Overall")) {
                val count = paired.count {
                    val kind = new.getValue(it).kind
                    when (group) {
                        "Chat" -> kind != ScenarioKind.SUMMARY
                        "Single turn" -> kind == ScenarioKind.CHAT
                        "Dialogue" -> kind == ScenarioKind.DIALOGUE
                        "Summary" -> kind == ScenarioKind.SUMMARY
                        else -> true
                    }
                }
                line(group, previousAverages[group], currentAverages[group], count)
            }
            for (scenario in (expectedCriteria.keys + old.keys.map { it.first } + new.keys.map { it.first }).sorted()) {
                val scenarioPairs = paired.filter { it.first == scenario }
                val earlier = scenarioPairs.map(old::getValue)
                val later = scenarioPairs.map(new::getValue)
                line("**$scenario**", averages(earlier)["Overall"], averages(later)["Overall"], scenarioPairs.size)
                val criteria = expectedCriteria[scenario]?.toSortedSet() ?: (earlier + later)
                    .flatMap { row -> row.grades.map { it.criterion } }.toSortedSet()
                for (criterion in criteria) {
                    val rows = scenarioPairs.mapNotNull { key ->
                        val a = old.getValue(key).grades.firstOrNull { it.criterion == criterion }
                        val b = new.getValue(key).grades.firstOrNull { it.criterion == criterion }
                        if (a == null || b == null) null else a.score / 2.0 to b.score / 2.0
                    }
                    line("$scenario / $criterion", rows.map { it.first }.average().finite(), rows.map { it.second }.average().finite(), rows.size)
                }
            }
        }
    }

    fun report(run: EvalRun, results: List<EvalResult>, previous: EvalRun?, history: EvalHistory, skipped: List<EvalRun>): String =
        buildString {
            appendLine("# Note prompt evaluation ${run.id}")
            appendLine()
            appendLine("UTC: ${run.startedAt} · corpus: ${run.corpus} · rubric: ${run.rubric} · judge: ${run.judge}")
            appendLine()
            appendLine("Status: **${if (complete(run, results)) "complete" else "incomplete"}**. " +
                "Graded: ${results.count { it.error == null && it.grades.isNotEmpty() }}/${run.expectedCases}. " +
                "Errors: ${results.count { it.error != null }}.")
            for (variant in run.variants) {
                appendLine()
                appendLine("## ${variant.id} · ${variant.api.setting} · ${variant.model}")
                appendLine()
                appendLine("Commit: `${variant.commit}`. Prompt fingerprint: `${variant.promptFingerprint}`.")
                variant.controlReference?.let { appendLine("Pre-migration reference: `$it`.") }
                if (variant.uncommittedSource) appendLine("The worktree contained uncommitted note or dependency changes.")
                appendLine(variant.settings.entries.joinToString(" · ") { "${it.key}: ${it.value ?: "unset"}" })
                variant.pullRequest?.let { appendLine("[Pull request]($it)") }
                appendLine("Chat effort/verbosity: ${variant.chatEffort}/${variant.chatVerbosity}. " +
                    "Summary effort/verbosity: ${variant.summaryEffort}/${variant.summaryVerbosity}.")
                val rows = results.filter { it.variant == variant.id }
                appendLine(averages(rows).entries.joinToString(" · ") { "${it.key}: ${score(it.value)}" })
                appendLine()
                appendLine("| Scenario | Repeat | Grades (0–2) | Notes search | Web requests | Schema | Total / first text (ms) | Input / output / cached tokens |")
                appendLine("|---|---:|---|---|---:|---|---|---|")
                for (row in rows.sortedWith(compareBy(EvalResult::scenario, EvalResult::repeat))) {
                    val grades = row.error ?: row.grades.joinToString(", ") { "${it.criterion} ${it.score}" }
                    val details = "${row.scenario}-${variant.id}-${row.repeat}.json"
                    val schema = row.answers.mapNotNull { it.schemaValid }.joinToString().ifEmpty { "—" }
                    val first = row.answers.mapNotNull { it.firstTextMs }.joinToString(", ").ifEmpty { "—" }
                    val tokens = row.answers.mapNotNull { it.usage }.joinToString(" + ") {
                        "${it.input ?: "—"} / ${it.output ?: "—"} / ${it.cachedInput ?: "—"}"
                    }.ifEmpty { "—" }
                    val total = row.answers.sumOf { it.elapsedMs }
                    val webRequests = row.answers.sumOf { it.webQueries.size }
                    appendLine("| [${row.scenario}]($details) | ${row.repeat} | $grades | ${row.searchMet ?: "—"} | $webRequests | $schema | $total / $first | $tokens |")
                }
                for (row in rows.filter { it.answers.isNotEmpty() }) {
                    appendLine()
                    appendLine("### ${row.scenario} · repeat ${row.repeat}")
                    appendLine()
                    row.answers.forEachIndexed { index, answer ->
                        if (row.answers.size > 1) appendLine("**Turn ${index + 1}**\n")
                        appendLine(answer.text)
                        appendLine()
                    }
                    row.grades.forEach { grade -> appendLine("- **${grade.criterion} (${grade.score}/2)** ${grade.evidence}") }
                }
            }
            if (run.variants.size == 2) {
                val (before, after) = run.variants
                appendLine("\n## Within this run\n")
                if (equivalentApiSettings(before, after)) {
                    append(comparison(before.id, results.filter { it.variant == before.id }, after.id, results.filter { it.variant == after.id }, run))
                } else {
                    appendLine("API comparison unavailable: generation or connection settings differ.")
                }
            }
            appendLine("\n## Previous run\n")
            if (previous != null) {
                appendLine("[${previous.id}](../${previous.id}/report.md)\n")
                append(comparison(
                    "${previous.id}/${previous.candidate}", history.results(previous.id).filter { it.variant == previous.candidate },
                    "${run.id}/${run.candidate}", results.filter { it.variant == run.candidate }, run,
                ))
            } else {
                appendLine("No comparable earlier run.")
            }
            skipped.forEach { appendLine("\nSkipped `${it.id}`: corpus, rubric, judge or scope differs.") }
        }

    fun csv(results: List<EvalResult>): String = buildString {
        appendLine("variant,scenario,kind,repeat,criterion,score,error")
        for (row in results) {
            val prefix = "${row.variant},${row.scenario},${row.kind},${row.repeat}"
            if (row.grades.isEmpty()) appendLine("$prefix,,,${row.error.orEmpty()}")
            for (grade in row.grades) appendLine("$prefix,${grade.criterion},${grade.score},")
        }
    }

    private fun Double.finite() = takeIf { it.isFinite() }

    private fun StringBuilder.line(label: String, old: Double?, new: Double?, count: Int) {
        val difference = if (old == null || new == null) "—" else String.format(Locale.ROOT, "%+.1f", (new - old) * 100)
        appendLine("| $label | ${score(old)} | ${score(new)} | $difference | $count |")
    }
}
