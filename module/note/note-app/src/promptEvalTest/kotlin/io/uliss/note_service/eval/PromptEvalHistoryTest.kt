package io.uliss.note_service.eval

import io.uliss.note_service.eval.config.EvalApi
import io.uliss.note_service.eval.dto.EvalAnswer
import io.uliss.note_service.eval.dto.EvalGrade
import io.uliss.note_service.eval.dto.EvalResult
import io.uliss.note_service.eval.dto.EvalRun
import io.uliss.note_service.eval.dto.EvalVariant
import io.uliss.note_service.eval.dto.ScenarioKind
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

class PromptEvalHistoryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `saved runs survive later writes and a PR can be linked after the evaluation`() {
        val history = EvalHistory(directory, JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())
        val old = run("first", "2026-12-03T08:00:00Z")
        history.start(old)
        val grade = result("chat", 1, 2)
        history.save(old.id, grade)
        val new = run("second", "2026-12-03T08:01:00Z")
        history.start(new)
        history.save(new.id, result("chat", 1, 1))
        val linked = old.copy(variants = old.variants.map { it.copy(pullRequest = "https://github.com/owner/repo/pull/42") })
        history.save(linked)
        history.updateIndex()

        assertEquals(listOf(grade), history.results(old.id))
        assertEquals(listOf(linked), history.earlier(new))
        val index = Files.readString(directory.resolve("index.md"))
        assertTrue(index.contains("https://github.com/owner/repo/pull/42"))
        assertTrue(index.contains("[first]"))
        assertTrue(index.contains("[second]"))
    }

    @Test
    fun `partial pairs compare only identical scenario and repeat and expose per criterion deltas`() {
        val failed = result("chat", 2, 0).copy(error = "judge: unavailable", grades = emptyList())
        val report = EvalReport.comparison(
            "old", listOf(result("chat", 1, 2), result("chat", 2, 2)),
            "new", listOf(result("chat", 1, 1), failed),
        )
        assertTrue(report.contains("Paired results: 1/2"))
        assertTrue(report.contains("| chat / usefulness | 100.0% | 50.0% | -50.0 | 1 |"))
        assertTrue(report.contains("| Overall | 100.0% | 50.0% | -50.0 | 1 |"))
        val old = run("old", "2026-12-03T08:00:00Z")
        assertFalse(EvalReport.compatible(old, old.copy(rubric = "revised")))
        assertFalse(EvalReport.complete(old.copy(finished = true), listOf(failed)))
    }

    @Test
    fun `missing output from both interrupted runs still counts as a missing expected pair`() {
        val scored = listOf(result("chat", 1, 2))
        val after = run("new", "2026-12-03T08:01:00Z").copy(
            expectedCases = 4, criteriaByScenario = mapOf("chat" to setOf("usefulness"), "summary" to setOf("faithfulness")),
        )
        val report = EvalReport.comparison("old", scored, "new", scored, after)
        assertTrue(report.contains("Paired results: 1/4"))
        assertTrue(report.contains("Partial comparison"))
        assertTrue(report.contains("| summary / faithfulness | — | — | — | 0 |"))
    }

    @Test
    fun `HTML opens existing runs newest first and escapes descriptions and answers`() {
        val history = EvalHistory(directory, JsonMapper.builder().addModule(KotlinModule.Builder().build()).build())
        val old = run("first", "2026-12-03T08:00:00Z").copy(finished = true, expectedCases = 1)
        val current = run("second", "2026-12-03T08:01:00Z").copy(description = "<new & improved>", scope = "chat")
        history.start(old)
        history.save(old.id, result("chat", 1, 2).copy(
            answers = listOf(EvalAnswer(emptyList(), "<script>alert(1)</script>", elapsedMs = 10)),
        ))
        history.start(current)

        history.rebuildHtml()

        val index = Files.readString(directory.resolve("index.html"))
        assertTrue(index.indexOf("second/report.html") in 0 until index.indexOf("first/report.html"))
        assertTrue(index.contains("&lt;new &amp; improved&gt;"))
        assertTrue(index.contains("100.0%"))
        assertTrue(index.contains(">incomplete<"))
        assertFalse(EvalReport.compatible(old, current))
        val report = Files.readString(directory.resolve("first/report.html"))
        assertFalse(report.contains("<script>"))
        assertTrue(report.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(report.contains("evidence"))
    }

    private fun run(id: String, date: String) = EvalRun(
        id, date, "version", "rubric", "judge", "responses",
        listOf(EvalVariant("responses", EvalApi.RESPONSES, "model", "none", "low", "medium", "low", "sha", "prompt")),
        "responses", 2,
    )

    private fun result(scenario: String, repeat: Int, score: Int) = EvalResult(
        "responses", scenario, ScenarioKind.CHAT, repeat, emptyList(),
        listOf(EvalGrade("usefulness", score, "evidence")),
    )
}
