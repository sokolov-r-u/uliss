package io.uliss.note_service.eval

import io.uliss.note_service.eval.config.EvalSelection
import io.uliss.note_service.eval.dto.ScenarioKind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class PromptEvalSelectionTest {
    @Test
    fun `chat and summary use disjoint scenarios and temperature belongs to chat`() {
        val chat = EvalSelection.parse(listOf("chat", "--repeats=3", "--parallelism=2", "--temperature=0.7"))
        val summary = EvalSelection.parse(listOf("summary"))
        assertEquals(listOf(ScenarioKind.SUMMARY), ScenarioKind.entries.filter(summary::includes))
        assertEquals(setOf(ScenarioKind.CHAT, ScenarioKind.DIALOGUE), ScenarioKind.entries.filter(chat::includes).toSet())
        assertEquals(3, chat.repeats)
        assertEquals(2, chat.parallelism)
        assertEquals(0.7, chat.temperature)
        assertNull(summary.temperature)
        assertFailsWith<IllegalArgumentException> { EvalSelection.parse(listOf("summary", "--temperature=0.7")) }
        assertFailsWith<IllegalArgumentException> { EvalSelection.parse(listOf("chat", "--temperature=NaN")) }
    }

    @Test
    fun `parallel cases respect the limit and finish remaining work after a case fails`() {
        val started = CountDownLatch(2)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        val completed = AtomicInteger()
        val cases = (0..3).map { index ->
            Runnable {
                maximum.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                try {
                    started.countDown()
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    check(index != 0)
                    completed.incrementAndGet()
                } finally {
                    active.decrementAndGet()
                }
            }
        }
        assertFailsWith<ExecutionException> { runEvalCases(cases, 2) }
        assertEquals(2, maximum.get())
        assertEquals(3, completed.get())
    }
}
