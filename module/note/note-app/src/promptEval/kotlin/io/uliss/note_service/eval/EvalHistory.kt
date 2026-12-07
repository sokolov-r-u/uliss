package io.uliss.note_service.eval

import io.uliss.note_service.eval.dto.EvalResult
import io.uliss.note_service.eval.dto.EvalRun
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.name
import tools.jackson.databind.json.JsonMapper

class EvalHistory(private val root: Path, private val json: JsonMapper) {
    fun start(run: EvalRun) {
        Files.createDirectories(root)
        Files.createDirectory(folder(run.id))
        save(run)
    }

    fun save(run: EvalRun) {
        write(folder(run.id).resolve("run.json"), json.writerWithDefaultPrettyPrinter().writeValueAsString(run))
    }

    fun save(runId: String, result: EvalResult) {
        val file = "${result.scenario}-${result.variant}-${result.repeat}.json"
        write(folder(runId).resolve(file), json.writerWithDefaultPrettyPrinter().writeValueAsString(result))
    }

    fun report(runId: String, name: String, content: String) {
        require(name in setOf("report.md", "scores.csv"))
        write(folder(runId).resolve(name), content)
    }

    fun run(id: String): EvalRun = json.readValue(folder(id).resolve("run.json").toFile(), EvalRun::class.java)

    fun results(id: String): List<EvalResult> = Files.list(folder(id)).use { paths ->
        paths.filter { it.name.endsWith(".json") && it.name != "run.json" }.sorted()
            .map { json.readValue(it.toFile(), EvalResult::class.java) }.toList()
    }

    fun earlier(run: EvalRun): List<EvalRun> = runs()
        .filter { it.id != run.id && compareValuesBy(it, run, { Instant.parse(it.startedAt) }, EvalRun::id) < 0 }

    fun updateIndex() {
        val header = "| Run | Started (UTC) | Series | Corpus | Rubric | Candidate SHA | PR | Chat | Summary | Average | Status |\n" +
            "|---|---|---|---|---|---|---|---:|---:|---:|---|"
        val rows = runs().map { run ->
            val candidate = run.variants.single { it.id == run.candidate }
            val saved = results(run.id)
            val candidates = saved.filter { it.variant == run.candidate }
            val metrics = EvalReport.averages(candidates)
            val pr = candidate.pullRequest?.let { "[PR](${it})" }.orEmpty()
            val status = if (EvalReport.complete(run, saved)) "complete" else "incomplete"
            "| [${run.id}](${run.id}/report.md) | ${run.startedAt} | ${run.series} | ${run.corpus.take(16)} | " +
                "${run.rubric.take(12)} | ${candidate.commit.take(12)} | $pr | " +
                "${EvalReport.score(metrics["Chat"])} | ${EvalReport.score(metrics["Summary"])} | " +
                "${EvalReport.score(metrics["Overall"])} | $status |"
        }
        write(root.resolve("index.md"), "# Prompt evaluation runs\n\n" + (listOf(header) + rows).joinToString("\n") + "\n")
    }

    fun rebuildHtml() {
        Files.createDirectories(root)
        val rows = runs().map { run ->
            val saved = results(run.id)
            write(folder(run.id).resolve("report.html"), EvalHtml.report(run, saved))
            EvalHtml.indexRow(run, saved)
        }
        write(root.resolve("index.html"), EvalHtml.index(rows))
    }

    private fun runs(): List<EvalRun> {
        if (!root.exists()) return emptyList()
        return Files.list(root).use { paths ->
            paths.filter { Files.isRegularFile(it.resolve("run.json")) }.map { run(it.name) }.toList()
                .sortedWith(compareByDescending<EvalRun> { Instant.parse(it.startedAt) }.thenByDescending { it.id })
        }
    }

    private fun folder(id: String): Path {
        require(id.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9-]+"))) { "Invalid run identifier" }
        return root.resolve(id)
    }

    private fun write(path: Path, content: String) {
        val temp = Files.createTempFile(path.parent, ".eval-", ".tmp")
        try {
            Files.writeString(temp, content)
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
