package org.aevora.agent.core

import java.util.PriorityQueue

/** Why an ActionRequest was refused; the names match the Python reference's reasons. */
enum class ReplayReason(val id: String) {
    LIFETIME("lifetime"),
    EXPIRED("expired"),
    REPLAYED("replayed"),
    FULL("full"),
}

class ReplayException(val reason: ReplayReason) : Exception(reason.id)

/**
 * Accepts each ActionRequest id once, while it is unexpired (same rules as
 * `aevora_shared.protocol.ReplayGuard`).
 *
 * Ids are remembered until their expires_at passes (after which the request is refused as
 * expired anyway), so memory is bounded by [capacity]; when full, new requests are refused.
 * [clock] returns whole Unix seconds.
 */
class ReplayGuard(
    private val capacity: Int = 4096,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val seen = HashMap<String, Long>()
    private val expiry = PriorityQueue<Pair<Long, String>>(compareBy({ it.first }, { it.second }))

    /** Number of ids currently remembered. */
    val size: Int get() = seen.size

    fun accept(request: ActionRequest) = accept(request.id, request.issuedAt, request.expiresAt)

    @Synchronized
    fun accept(id: String, issuedAt: Long, expiresAt: Long) {
        val lifetime = expiresAt - issuedAt
        if (lifetime < 0 || lifetime > MAX_LIFETIME) throw ReplayException(ReplayReason.LIFETIME)
        val now = clock()
        if (now >= expiresAt) throw ReplayException(ReplayReason.EXPIRED)
        while (expiry.isNotEmpty() && expiry.peek()!!.first <= now) {
            seen.remove(expiry.poll()!!.second)
        }
        if (id in seen) throw ReplayException(ReplayReason.REPLAYED)
        if (seen.size >= capacity) throw ReplayException(ReplayReason.FULL)
        seen[id] = expiresAt
        expiry.add(expiresAt to id)
    }

    companion object {
        /** Seconds an ActionRequest may live (issued_at to expires_at). */
        const val MAX_LIFETIME = 120L
    }
}
