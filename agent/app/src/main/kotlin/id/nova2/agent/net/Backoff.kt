package id.nova2.agent.net

import java.security.SecureRandom

/** Pure exponential backoff with full jitter (1s base, 60s cap) — extracted for JVM tests. */
object Backoff {
    const val BASE_MS = 1_000L
    const val CAP_MS = 60_000L

    /** Deterministic ceiling for a given attempt (no jitter). */
    fun ceiling(attempt: Int): Long {
        val exp = BASE_MS shl (attempt - 1).coerceIn(0, 30)
        return minOf(exp, CAP_MS)
    }

    /** Full jitter: uniform in [0, ceiling). */
    fun delayMillis(attempt: Int, rng: SecureRandom): Long =
        (rng.nextDouble() * ceiling(attempt)).toLong()

    fun delayMillis(attempt: Int, fraction: Double): Long =
        (fraction.coerceIn(0.0, 1.0) * ceiling(attempt)).toLong()
}
