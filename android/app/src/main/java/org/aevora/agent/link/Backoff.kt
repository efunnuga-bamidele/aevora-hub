package org.aevora.agent.link

import kotlin.random.Random

/**
 * Reconnect delays: 2 s doubling to 60 s, each with up to +/-20 % jitter, never outside
 * [baseMs, maxMs]. [reset] after a connection opens.
 */
class Backoff(
    private val baseMs: Long = 2_000,
    private val maxMs: Long = 60_000,
    private val random: Random = Random.Default,
) {
    private var attempt = 0

    fun nextDelayMs(): Long {
        val step = if (attempt >= 30) maxMs else minOf(maxMs, baseMs shl attempt)
        attempt++
        val spread = step / 5
        val jittered = step + random.nextLong(-spread, spread + 1)
        return jittered.coerceIn(baseMs, maxMs)
    }

    fun reset() {
        attempt = 0
    }
}
