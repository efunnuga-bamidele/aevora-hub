package org.aevora.agent.link

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.aevora.agent.core.BcSigner
import org.aevora.agent.core.DeviceKind
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Against the real fake hub (tools/fakehub/fakehub.py --script, see android.yml): pair a
 * BouncyCastle-keyed client with the real pairing and HubLink classes over OkHttp, heartbeat,
 * answer the scripted device_status request, and read the hub's verdict from results.jsonl.
 * Skipped unless AEVORA_FAKEHUB_URL (and AEVORA_FAKEHUB_STATE, the hub's --state-dir) are set.
 */
class FakeHubE2ETest {
    @Test
    fun pairsHeartbeatsAndAnswersDeviceStatus() {
        val url = System.getenv("AEVORA_FAKEHUB_URL")
        assumeTrue("AEVORA_FAKEHUB_URL not set", url != null)
        val stateDir = File(requireNotNull(System.getenv("AEVORA_FAKEHUB_STATE")) { "AEVORA_FAKEHUB_STATE not set" })

        val pairing = Pairing(SchemaRules(Fixtures.text("schema.json")), Clock.SYSTEM)
        val payload = pairing.parsePayload(File(stateDir, "pairing.json").readText())
        assertEquals(url, payload.hubUrl)

        val signer = BcSigner.generate()
        val store = AgentStore(MemoryKv())
        val sockets = OkHttpSockets()
        val paired = PairingClient(pairing, sockets, store).pair(payload, signer, "CI JVM agent", DeviceKind.PHONE)
        assertEquals(paired, store.pairing)

        val scheduler = ExecutorScheduler()
        val guardian = Guardian(Fixtures.taxonomy)
        val approvals = Approvals(guardian, Grants(SoftGrantKey(), Clock.SYSTEM::now), scheduler, Clock.SYSTEM, FakeLock())
        val link = HubLink(
            store, signer, KeyPath.WRAPPED, guardian, sockets, scheduler, Clock.SYSTEM,
            FakeStatus(), "0.1.0-e2e", approvals, NotificationsTool(guardian, FakeNotifications()),
            ScreenTools(guardian, FakeScreen(on = false), FakeLauncher(), "org.aevora.agent"), FilesTool(MemoryShare()),
            log = { println("link: $it") },
        )
        try {
            assertTrue(link.start())
            val line = waitForResult(File(stateDir, "results.jsonl"), paired.deviceId)
            assertEquals(JsonPrimitive("device_status"), line["tool"])
            assertEquals(JsonPrimitive(true), line["signature_ok"])
            val result = line.getValue("result").jsonObject
            assertTrue(Signing.verify(result, SignedKind.ActionResult, Signing.publicB64(signer)))
            assertEquals("done", result.str("status"))
            assertEquals("wrapped", result.getValue("result").jsonObject.str("key_path"))
            assertEquals(LinkState.CONNECTED, link.state)
        } finally {
            link.kill()
            scheduler.shutdown()
        }
        assertTrue(store.kill)
    }

    private fun waitForResult(file: File, deviceId: String): JsonObject {
        repeat(300) {
            if (file.exists()) {
                file.readLines().mapNotNull { runCatching { Json.parseToJsonElement(it).jsonObject }.getOrNull() }
                    .firstOrNull { it["device"] == JsonPrimitive(deviceId) }?.let { return it }
            }
            Thread.sleep(100)
        }
        throw AssertionError("the fake hub recorded no result for $deviceId within 30 s")
    }
}
