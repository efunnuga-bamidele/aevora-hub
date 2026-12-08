package org.aevora.agent.link

import kotlinx.serialization.json.JsonObject
import org.aevora.agent.core.BcSigner
import org.aevora.agent.core.DeviceKind
import org.aevora.agent.core.Envelope
import org.aevora.agent.core.EnvelopeType
import org.aevora.agent.core.ErrorMessage
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.PairAccept
import org.aevora.agent.core.PairRequest
import org.aevora.agent.core.PairingPayload
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {
    private val clock = FakeClock()
    private val pairing = Pairing(SchemaRules(Fixtures.text("schema.json")), clock)
    private val hub = BcSigner.generate()
    private val device = BcSigner.generate()

    private fun payloadJson(url: String = "wss://hub.example.ts.net", expires: Long = clock.now + 600) =
        PairingPayload(url, Signing.publicB64(hub), "code-12345678", expires).toJson().toString()

    private fun accept(devicePub: String = Signing.publicB64(device), signer: BcSigner = hub, id: String = "dev-a1b2") =
        Signing.sign(PairAccept(id, devicePub, "POCO X7").toJson(), SignedKind.PairAccept, signer)

    @Test
    fun acceptsSignedAcceptForOurKey() {
        val payload = pairing.parsePayload(payloadJson())
        val result = pairing.accept(payload, device, accept())
        assertEquals(HubPairing("wss://hub.example.ts.net", Signing.publicB64(hub), "dev-a1b2"), result)
    }

    @Test
    fun refusesBadHubSignature() {
        val payload = pairing.parsePayload(payloadJson())
        val e = assertThrows(PairingException::class.java) { pairing.accept(payload, device, accept(signer = BcSigner.generate())) }
        assertEquals("hub signature does not verify", e.message)
    }

    @Test
    fun refusesAcceptNamingAnotherDeviceKey() {
        val payload = pairing.parsePayload(payloadJson())
        val other = Signing.publicB64(BcSigner.generate())
        val e = assertThrows(PairingException::class.java) { pairing.accept(payload, device, accept(devicePub = other)) }
        assertEquals("the hub paired a different device key", e.message)
    }

    @Test
    fun refusesPlainOrRemoteNonTlsUrls() {
        for (url in listOf("http://hub.example", "https://hub.example", "ws://hub.example:8765", "ws://192.168.1.5:8765")) {
            assertThrows(url, PairingException::class.java) { pairing.parsePayload(payloadJson(url)) }
        }
        for (url in listOf("wss://hub.example.ts.net/agent", "ws://127.0.0.1:8765", "ws://localhost:1", "ws://[::1]:9")) {
            assertEquals(url, pairing.parsePayload(payloadJson(url)).hubUrl)
        }
    }

    @Test
    fun refusesExpiredOrMalformedPayload() {
        assertThrows(PairingException::class.java) { pairing.parsePayload(payloadJson(expires = clock.now)) }
        assertThrows(PairingException::class.java) { pairing.parsePayload("not json") }
        assertThrows(PairingException::class.java) { pairing.parsePayload("{\"hub_url\":\"wss://x\"}") }
    }

    @Test
    fun pairingBoxEnablesPairOnlyForAPayload() {
        val ok = pairing.checkInput("  " + payloadJson() + "\n")
        assertTrue(ok.canPair)
        assertEquals(null, ok.message)
        val blank = pairing.checkInput("   ")
        assertFalse(blank.canPair)
        assertEquals(null, blank.message) // nothing typed yet: no complaint
    }

    @Test
    fun pairingBoxShowsTheFriendlyTextForAnyParseFailure() {
        val junk = listOf(
            "hello", "{}", "[1,2]", "{\"hub_url\":\"wss://x\"}", payloadJson(url = "ws://hub.example.ts.net"),
            payloadJson(expires = clock.now), payloadJson().replace("code-12345678", "x"),
        )
        for (text in junk) {
            val input = pairing.checkInput(text)
            assertFalse(text, input.canPair)
            assertEquals(text, "That isn't a pairing code. Scan the QR shown on your Hub.", input.message)
        }
    }

    @Test
    fun clientPairsOverSocketAndPersists() {
        val store = AgentStore(MemoryKv())
        var request: JsonObject? = null
        val sockets = FakeSockets { s ->
            request = s.frames().single().msg
            s.receive(Envelope(EnvelopeType.PAIR_ACCEPT, accept()))
        }
        val payload = pairing.parsePayload(payloadJson())
        PairingClient(pairing, sockets, store).pair(payload, device, "POCO X7", DeviceKind.PHONE)

        val req = PairRequest.fromJson(request!!)
        assertEquals(Signing.publicB64(device), req.devicePubkey)
        assertEquals("code-12345678", req.pairingCode)
        assertTrue(Signing.verify(request!!, SignedKind.PairRequest, req.devicePubkey))
        assertEquals(HubPairing("wss://hub.example.ts.net", Signing.publicB64(hub), "dev-a1b2"), store.pairing)
        assertTrue(sockets.last.closed)
    }

    @Test
    fun clientPersistsNothingWhenRefused() {
        val store = AgentStore(MemoryKv())
        val payload = pairing.parsePayload(payloadJson())
        val refusing = FakeSockets { it.receive(Envelope(EnvelopeType.ERROR, ErrorMessage("pairing refused").toJson())) }
        val e = assertThrows(PairingException::class.java) {
            PairingClient(pairing, refusing, store).pair(payload, device, "POCO X7", DeviceKind.PHONE)
        }
        assertEquals("hub refused: pairing refused", e.message)
        val forged = FakeSockets { it.receive(Envelope(EnvelopeType.PAIR_ACCEPT, accept(signer = BcSigner.generate()))) }
        assertThrows(PairingException::class.java) {
            PairingClient(pairing, forged, store).pair(payload, device, "POCO X7", DeviceKind.PHONE)
        }
        assertNull(store.pairing)
    }

    @Test
    fun unpairWipesPairingButKeepsSeq() {
        val store = AgentStore(MemoryKv())
        store.savePairing(HubPairing("wss://h", "k", "dev-1"))
        store.nextSeq()
        store.clearPairing()
        assertNull(store.pairing)
        assertEquals(1L, store.nextSeq())
    }
}
