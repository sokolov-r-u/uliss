package io.uliss.note_service.eval

import io.uliss.note_service.dto.internal.NoteBodyDraft
import io.uliss.note_service.dto.internal.NoteDraft
import io.uliss.note_service.eval.config.EvalApi
import io.uliss.note_service.eval.config.EvalSelection
import io.uliss.note_service.eval.dto.EvalCorpus
import io.uliss.note_service.eval.dto.EvalResult
import io.uliss.note_service.eval.dto.EvalRun
import io.uliss.note_service.eval.dto.EvalScenario
import io.uliss.note_service.eval.dto.EvalVariant
import io.uliss.note_service.eval.util.fingerprint
import io.uliss.note_service.service.AssistantProperties
import io.uliss.note_service.util.ChatPrompts
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import org.springframework.ai.converter.BeanOutputConverter
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.ClassPathResource
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

private const val PRE_RESPONSES = "40af25cce5a2e806d1fb5af325800929590074cb"

fun main(args: Array<String>) {
    val json = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    val root = Path.of(System.getenv("PROMPT_EVAL_DIR") ?: ".local/prompt-eval")
    val history = EvalHistory(root, json)
    if (System.getProperty("uliss.promptEval.historyOnly") == "true") {
        manageHistory(args, history)
        return
    }
    when (args.toList()) {
        emptyList<String>() -> evaluate(history, json, listOf(EvalApi.CHAT_COMPLETIONS, EvalApi.RESPONSES))
        listOf("responses") -> evaluate(history, json, listOf(EvalApi.RESPONSES))
        listOf("web-search") -> evaluate(history, json, listOf(EvalApi.RESPONSES), "web-search-scenarios.json")
        else -> evaluate(history, json, listOf(EvalApi.RESPONSES), selection = EvalSelection.parse(args.toList()))
    }
}

private fun manageHistory(args: Array<String>, history: EvalHistory) {
    when (args.firstOrNull()) {
        "html" -> {
            require(args.size == 1) { "Usage: promptEvalHistory html" }
            history.rebuildHtml()
        }
        "compare" -> {
            require(args.size == 3) { "Usage: compare BEFORE_RUN AFTER_RUN" }
            val before = history.run(args[1])
            val after = history.run(args[2])
            require(EvalReport.compatible(before, after)) { "Corpus, rubric, judge or scope differs" }
            println(EvalReport.comparison(
                "${before.id}/${before.candidate}", history.results(before.id).filter { it.variant == before.candidate },
                "${after.id}/${after.candidate}", history.results(after.id).filter { it.variant == after.candidate }, after,
            ))
        }
        "link-pr" -> {
            require(args.size in 3..4) { "Usage: link-pr RUN_ID PR_URL [VARIANT]" }
            val run = history.run(args[1])
            val uri = URI.create(args[2])
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null &&
                uri.rawPath.matches(Regex("/[a-zA-Z0-9._/-]+")) && uri.query == null && uri.fragment == null) {
                "Provide the HTTPS pull request URL"
            }
            val variant = args.getOrNull(3) ?: run.candidate
            require(run.variants.any { it.id == variant }) { "Unknown variant: $variant" }
            val updated = run.copy(variants = run.variants.map { if (it.id == variant) it.copy(pullRequest = uri.toString()) else it })
            history.save(updated)
            publish(history, updated)
        }
        else -> error("Usage: promptEvalHistory {html | compare BEFORE_RUN AFTER_RUN | link-pr RUN_ID PR_URL [VARIANT]}")
    }
}

private fun evaluate(
    history: EvalHistory,
    json: JsonMapper,
    apis: List<EvalApi>,
    corpusResource: String = "scenarios.json",
    selection: EvalSelection = EvalSelection(),
) {
    val fixtureWebSearch = corpusResource == "web-search-scenarios.json"
    check(listOf("CI", "GITHUB_ACTIONS").none { System.getenv(it).equals("true", ignoreCase = true) }) {
        "Live prompt evaluation is reserved for manual runs by the user."
    }
    val environment = StandardEnvironment()
    YamlPropertySourceLoader().load("note defaults", ClassPathResource(NOTE_DEFAULTS_RESOURCE))
        .forEach { environment.propertySources.addLast(it) }
    val assistant = Binder.get(environment).bind("note.assistant", AssistantProperties::class.java).get()
    val key = System.getenv("OPENAI_API_KEY")?.takeIf(String::isNotBlank) ?: readLocalApiKey()
    val model = environment.getRequiredProperty("spring.ai.openai.responses.model")
    val judgeModel = System.getenv("PROMPT_EVAL_JUDGE_MODEL")?.takeIf(String::isNotBlank) ?: model
    val series = System.getenv("PROMPT_EVAL_SERIES") ?: when {
        fixtureWebSearch -> "web-search"
        selection.scope != "full" -> "responses-${selection.scope}"
        apis.size == 1 -> "responses"
        else -> "api-baseline"
    }
    require(series.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9-]+"))) { "Invalid evaluation series" }
    val corpusText = ClassPathResource(corpusResource).inputStream.bufferedReader().use { it.readText() }
    val corpus = json.readValue(corpusText, EvalCorpus::class.java)
    val scenarios = corpus.scenarios.filter { selection.includes(it.kind) }
    val commit = git("rev-parse", "HEAD")
    val dirty = git("status", "--porcelain", "--", "module/note/note-app", "gradle/libs.versions.toml")
    val variants = apis.map { api ->
        val chatSystem = if (fixtureWebSearch) ChatPrompts.CHAT_SYSTEM_PROMPT_WITH_WEB else ChatPrompts.CHAT_SYSTEM_PROMPT
        val promptHash = fingerprint(listOf(
            chatSystem, ChatPrompts.NOTE_SUMMARY_SYSTEM_PROMPT,
            ChatPrompts.NOTES_SEARCH_TOOL_DESCRIPTION, ChatPrompts.NOTES_SEARCH_QUERY_DESCRIPTION,
            BeanOutputConverter(NoteDraft::class.java).jsonSchema, BeanOutputConverter(NoteBodyDraft::class.java).jsonSchema,
        ).joinToString("\n"))
        val apiPrefix = "spring.ai.openai." + if (api == EvalApi.RESPONSES) "responses" else "chat"
        val budgetPrefix = "spring.ai.openai.responses"
        EvalVariant(
            api.setting, api, model,
            assistant.reasoningEffort,
            assistant.verbosity,
            environment.getRequiredProperty("note.summary.reasoning-effort"),
            environment.getRequiredProperty("note.summary.verbosity"),
            commit, promptHash,
            controlReference = PRE_RESPONSES.takeIf { api == EvalApi.CHAT_COMPLETIONS },
            uncommittedSource = dirty.isNotBlank(),
            settings = mapOf(
                "temperature" to environment.getProperty("$apiPrefix.temperature").takeIf { selection.scope == "full" },
                "chat-temperature" to assistant.temperature.toString().takeIf { selection.scope != "summary" },
                "top-p" to environment.getProperty("$apiPrefix.top-p"),
                "max-tokens" to environment.getProperty("$apiPrefix.max-tokens"),
                "max-completion-tokens" to environment.getProperty("$apiPrefix.max-completion-tokens"),
                "max-output-tokens" to environment.getProperty("$apiPrefix.max-output-tokens"),
                "timeout" to environment.getProperty("$budgetPrefix.timeout"),
                "max-retries" to environment.getProperty("$budgetPrefix.max-retries"),
                "web-search" to if (fixtureWebSearch) "fixture" else "disabled",
            ),
        )
    }
    val now = Instant.now()
    val run = EvalRun(
        "${now.epochSecond}-${UUID.randomUUID()}", now.toString(), "${corpus.version}:${fingerprint(corpusText)}",
        EvalJudge.fingerprint, judgeModel, series, variants, variants.last().id, variants.size * selection.repeats * scenarios.size,
        description = selection.description,
        scope = if (fixtureWebSearch) "web-search" else selection.scope,
        repeats = selection.repeats,
        parallelism = selection.parallelism,
        criteriaByScenario = scenarios.associate { it.id to EvalJudge.criteria(it.kind).keys },
    )
    history.start(run)
    println("Prompt evaluation: ${run.id}, ${run.expectedCases} scenario repeats. Judge: $judgeModel")
    try {
        EvalClients(EvalApi.RESPONSES, key, judgeModel, useNoteDefaults = false).use { judgeClient ->
            val judge = EvalJudge(judgeClient, judgeModel, json)
            val providers = mutableMapOf<EvalVariant, EvalClients>()
            try {
                for (variant in variants) {
                    providers[variant] = EvalClients(
                        variant.api, key, model, useConfiguredTemperature = selection.scope == "full",
                    )
                }
                val cases = scenarios.flatMap { scenario ->
                    (1..selection.repeats).flatMap { repeat ->
                        val order = if (repeat % 2 == 0) variants.asReversed() else variants
                        order.map { variant ->
                            Runnable {
                                val generator = EvalGenerator(providers.getValue(variant), variant, json, fixtureWebSearch)
                                record(history, run.id, scenario, repeat, variant, generator, judge)
                            }
                        }
                    }
                }
                runEvalCases(cases, selection.parallelism)
            } finally {
                providers.values.forEach(EvalClients::close)
            }
        }
        history.save(run.copy(finished = true))
    } finally {
        publish(history, history.run(run.id))
    }
    check(EvalReport.complete(history.run(run.id), history.results(run.id))) {
        "Evaluation incomplete. Saved details for run ${run.id}."
    }
}

private fun readLocalApiKey(): String {
    val file = Path.of("infra", ".env")
    val assignment = Regex("""^\s*(?:export\s+)?OPENAI_API_KEY\s*=\s*(?:"([^\s"]+)"|'([^\s']+)'|([^\s#'\"]+))(?:\s+#.*)?\s*$""")
    val key = if (Files.isRegularFile(file)) Files.newBufferedReader(file).useLines { lines ->
        lines.mapNotNull { assignment.matchEntire(it)?.groupValues?.drop(1)?.firstOrNull(String::isNotEmpty) }.lastOrNull()
    } else null
    return requireNotNull(key) { "Set OPENAI_API_KEY in the environment or infra/.env" }
}

private fun record(
    history: EvalHistory,
    runId: String,
    scenario: EvalScenario,
    repeat: Int,
    variant: EvalVariant,
    generator: EvalGenerator,
    judge: EvalJudge,
) {
    var row = EvalResult(variant.id, scenario.id, scenario.kind, repeat, emptyList(), searchExpected = scenario.expectSearch)
    var phase = "generation"
    try {
        generator.generate(scenario) { answer ->
            row = row.copy(answers = row.answers + answer)
            history.save(runId, row)
        }
        row = row.copy(searchMet = row.searchExpected?.let { expected -> row.answers.any { it.toolQueries.isNotEmpty() } == expected })
        check(row.answers.none { it.schemaValid == false }) { "Invalid structured note" }
        phase = "judge"
        row = row.copy(grades = judge.assess(scenario, row.answers))
    } catch (exception: Exception) {
        row = row.copy(error = "$phase: ${exception.javaClass.simpleName}")
    }
    history.save(runId, row)
    println("${scenario.id} / ${variant.id} / $repeat: ${row.error ?: "graded"}")
}

private fun publish(history: EvalHistory, run: EvalRun) {
    val earlier = history.earlier(run).filter { it.series == run.series }
    val skipped = earlier.takeWhile { !EvalReport.compatible(it, run) }
    val previous = earlier.firstOrNull { EvalReport.compatible(it, run) }
    val rows = history.results(run.id)
    history.report(run.id, "report.md", EvalReport.report(run, rows, previous, history, skipped))
    history.report(run.id, "scores.csv", EvalReport.csv(rows))
    history.updateIndex()
    history.rebuildHtml()
}

private fun git(vararg args: String): String {
    val child = ProcessBuilder(listOf("git") + args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    val result = child.inputStream.bufferedReader().use { it.readText().trim() }
    check(child.waitFor() == 0) { "Git metadata lookup failed" }
    return result
}
