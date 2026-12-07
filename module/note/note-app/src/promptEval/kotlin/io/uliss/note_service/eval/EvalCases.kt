package io.uliss.note_service.eval

import java.util.concurrent.Callable
import java.util.concurrent.Executors

fun runEvalCases(cases: List<Runnable>, parallelism: Int) {
    if (parallelism == 1) {
        cases.forEach(Runnable::run)
        return
    }

    Executors.newFixedThreadPool(parallelism.coerceAtMost(cases.size.coerceAtLeast(1))).use { executor ->
        val results = executor.invokeAll(cases.map { Callable { it.run() } })
        results.forEach { it.get() }
    }
}
