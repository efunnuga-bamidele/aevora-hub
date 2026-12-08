package org.aevora.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** Mirrors the ReplayGuard tests in shared/tests/test_protocol.py. */
class ReplayGuardTest {
    private class Clock(var now: Long) : () -> Long {
        override fun invoke() = now
    }

    private fun refused(reason: ReplayReason, block: () -> Unit) {
        val e = assertThrows(ReplayException::class.java) { block() }
        assertEquals(reason, e.reason)
    }

    private fun ReplayGuard.accept(id: String = "req-0001-test", issued: Long = 1_765_152_000, lifetime: Long = 120) =
        accept(id, issued, issued + lifetime)

    @Test
    fun replayRefused() {
        val guard = ReplayGuard(clock = Clock(1_765_152_010))
        guard.accept()
        refused(ReplayReason.REPLAYED) { guard.accept() }
    }

    @Test
    fun expiredRefused() {
        val guard = ReplayGuard(clock = Clock(1_765_152_120))
        refused(ReplayReason.EXPIRED) { guard.accept() }
    }

    @Test
    fun overLongExpiryRefused() {
        val guard = ReplayGuard(clock = Clock(1_765_152_010))
        guard.accept("req-ok-120s", lifetime = 120)
        for (lifetime in listOf(121L, 3600L, -1L)) {
            refused(ReplayReason.LIFETIME) { guard.accept("req-long-$lifetime", lifetime = lifetime) }
        }
    }

    @Test
    fun futureDatedRefused() {
        val guard = ReplayGuard(clock = Clock(1_765_152_010))
        guard.accept("req-skew-30s", issued = 1_765_152_040)
        for (issued in listOf(1_765_152_041L, 1_765_152_010L + 10 * 86_400)) {
            refused(ReplayReason.FUTURE) { guard.accept("req-future-$issued", issued = issued) }
        }
    }

    @Test
    fun requestFromBeforeLinkStartRefusedAfterRestart() {
        val clock = Clock(1_765_152_010)
        val before = ReplayGuard(clock = clock).apply { linkStartedAt = 1_765_152_000 }
        before.accept("req-old-0001", issued = 1_765_152_010)
        clock.now += 30 // restart: a new guard has forgotten every id; the link start is new
        val after = ReplayGuard(clock = clock).apply { linkStartedAt = clock.now }
        refused(ReplayReason.BEFORE_LINK_START) { after.accept("req-old-0001", issued = 1_765_152_010) }
        after.accept("req-grace-0001", issued = clock.now - 5)
        after.accept("req-fresh-0001", issued = clock.now)
    }

    @Test
    fun memoryIsBounded() {
        val clock = Clock(1_765_152_010)
        val guard = ReplayGuard(capacity = 2, clock = clock)
        guard.accept("req-a-0001")
        guard.accept("req-b-0001")
        refused(ReplayReason.FULL) { guard.accept("req-c-0001") }
        clock.now += 120 // the first two have expired and are forgotten
        guard.accept("req-d-0001", issued = clock.now)
        assertEquals(1, guard.size)
    }

    @Test
    fun acceptsAnActionRequest() {
        val guard = ReplayGuard(clock = Clock(1_765_152_010))
        val req = ActionRequest("req-0001-test", "dev-test", "device_status", kotlinx.serialization.json.JsonObject(emptyMap()), "compute", 0, 1_765_152_000, 1_765_152_120)
        guard.accept(req)
        refused(ReplayReason.REPLAYED) { guard.accept(req) }
    }
}
