package io.uliss.note_service.util

import java.time.Duration
import kotlin.math.ceil

internal fun Duration.withLeaseSafetyFactor(factor: Double): Duration {
    require(factor >= 1.0) { "lease safety factor must be at least 1.0" }
    return Duration.ofMillis(ceil(toMillis() * factor).toLong())
}
