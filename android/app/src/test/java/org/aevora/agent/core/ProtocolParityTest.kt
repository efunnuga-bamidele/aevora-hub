package org.aevora.agent.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Canonical bytes and signatures must equal the Python reference (shared/tests/fixtures/parity.json). */
class ProtocolParityTest {
    private val vector = Fixtures.parity.getValue("signature_vector").jsonObject

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test
    fun readmeTestVectorSignsToTheSameBytes() {
        val signer = BcSigner.fromSeed(hex(vector.getValue("seed_hex").jsonPrimitive.content))
        val public = vector.getValue("public").jsonPrimitive.content
        assertEquals(public, Signing.publicB64(signer))
        val message = vector.getValue("message").jsonObject
        val signed = Signing.sign(message, SignedKind.ActionRequest, signer)
        val expected = vector.getValue("signed").jsonObject
        assertEquals(expected, signed)
        assertArrayEquals(
            vector.getValue("canonical").jsonPrimitive.content.toByteArray(Charsets.UTF_8),
            CanonicalJson.encode(signed, "hub_sig"),
        )
        assertTrue(Signing.verify(expected, SignedKind.ActionRequest, public))
        assertEquals(43, public.length)
        assertEquals(86, expected.getValue("hub_sig").jsonPrimitive.content.length)
    }

    @Test
    fun readmeCanonicalBytesSpellOutTheAcuteAsC3A1() {
        val bytes = CanonicalJson.encode(vector.getValue("message").jsonObject)
        val i = bytes.indexOfFirst { it == 0xc3.toByte() }
        assertEquals(0xa1.toByte(), bytes[i + 1])
    }

    @Test
    fun tamperedOrForeignSignaturesFail() {
        val public = vector.getValue("public").jsonPrimitive.content
        val signed = vector.getValue("signed").jsonObject
        val tampered = JsonObject(signed + ("tier" to JsonPrimitive(4)))
        assertFalse(Signing.verify(tampered, SignedKind.ActionRequest, public))
        assertFalse(Signing.verify(signed, SignedKind.ActionRequest, Signing.publicB64(BcSigner.generate())))
        assertFalse(Signing.verify(JsonObject(signed + ("hub_sig" to JsonPrimitive("A".repeat(86)))), SignedKind.ActionRequest, public))
        assertFalse(Signing.verify(JsonObject(signed - "hub_sig"), SignedKind.ActionRequest, public))
        assertFalse(Signing.verify(JsonObject(signed + ("hub_sig" to JsonNull)), SignedKind.ActionRequest, public))
        assertFalse(Signing.verify(signed, SignedKind.ActionRequest, "not base64!"))
        assertFalse(Signing.verify(JsonObject(signed + ("battery" to JsonPrimitive(0.5))), SignedKind.ActionRequest, public))
    }

    @Test
    fun everyKindRoundTripsWithAFreshKey() {
        val signer = BcSigner.generate()
        val samples = mapOf(
            SignedKind.ActionRequest to ActionRequest("req-0001-test", "dev-test", "device_status", JsonObject(emptyMap()), "compute", 0, 1765152000, 1765152120).toJson(),
            SignedKind.ActionResult to ActionResult("req-0001-test", ResultStatus.DONE, JsonObject(mapOf("ok" to JsonPrimitive(true))), "a-1").toJson(),
            SignedKind.Heartbeat to Heartbeat("dev-test", 1765152000, 0, null, "assistant", false, "0.1.0").toJson(),
            SignedKind.PairRequest to PairRequest("POCO X7", DeviceKind.PHONE, Signing.publicB64(signer), "abcdefgh123").toJson(),
            SignedKind.PairAccept to PairAccept("dev-test", Signing.publicB64(signer), "POCO X7").toJson(),
        )
        for ((kind, msg) in samples) {
            val signed = Signing.sign(msg, kind, signer)
            assertTrue(kind.name, Signing.verify(signed, kind, Signing.publicB64(signer)))
            assertEquals(86, signed.getValue(kind.sigField).jsonPrimitive.content.length)
        }
        val hb = Signing.sign(samples.getValue(SignedKind.Heartbeat), SignedKind.Heartbeat, signer)
        assertEquals(hb, Heartbeat.fromJson(hb).toJson())
        assertEquals(hb, Envelope.parse(Envelope(EnvelopeType.HEARTBEAT, hb).encode()).msg)
    }

    /**
     * HandoffReply and FullControlGrant built from the Kotlin classes, signed with the fixture's
     * fixed test key, must equal the Python reference byte for byte; Python's signatures verify here.
     */
    @Test
    fun handoffMessagesMatchPython() {
        val vectors = Fixtures.parity.getValue("handoff_vectors").jsonArray.map { it.jsonObject }
        assertEquals(setOf("HandoffReply", "FullControlGrant"), vectors.map { it.getValue("kind").jsonPrimitive.content }.toSet())
        for (v in vectors) {
            val kind = SignedKind.valueOf(v.getValue("kind").jsonPrimitive.content)
            assertEquals("sig", kind.sigField)
            val signer = BcSigner.fromSeed(hex(v.getValue("seed_hex").jsonPrimitive.content))
            val public = v.getValue("public").jsonPrimitive.content
            assertEquals(public, Signing.publicB64(signer))
            val m = v.getValue("message").jsonObject
            fun s(name: String) = m.getValue(name).jsonPrimitive.content
            fun l(name: String) = m.getValue(name).jsonPrimitive.content.toLong()
            val built = when (kind) {
                SignedKind.HandoffReply -> HandoffReply(s("handoff_id"), s("device"), s("text"), l("issued_at")).toJson()
                SignedKind.FullControlGrant ->
                    FullControlGrant(s("request_id"), s("device"), s("scope"), l("issued_at"), l("expires_at"), l("daily_limit").toInt()).toJson()
                else -> error("unexpected kind $kind")
            }
            val expected = v.getValue("signed").jsonObject
            val signed = Signing.sign(built, kind, signer)
            assertArrayEquals(
                kind.name,
                v.getValue("canonical").jsonPrimitive.content.toByteArray(Charsets.UTF_8),
                CanonicalJson.encode(signed, kind.sigField),
            )
            assertEquals(kind.name, expected, signed)
            assertTrue(kind.name, Signing.verify(expected, kind, public))
            assertFalse(Signing.verify(JsonObject(expected + ("device" to JsonPrimitive("dev-other"))), kind, public))
            val roundTrip = when (kind) {
                SignedKind.HandoffReply -> HandoffReply.fromJson(expected).toJson()
                else -> FullControlGrant.fromJson(expected).toJson()
            }
            assertEquals(expected, roundTrip)
        }
        val reply = vectors.first { it.getValue("kind").jsonPrimitive.content == "HandoffReply" }.getValue("signed").jsonObject
        assertEquals(reply, Envelope.parse(Envelope(EnvelopeType.HANDOFF_REPLY, reply).encode()).msg)
        assertEquals("handoff_reply", EnvelopeType.HANDOFF_REPLY.id)
    }

    @Test
    fun canonicalCasesMatchPython() {
        val cases = Fixtures.parity.getValue("canonical").jsonArray
        assertTrue(cases.size >= 30)
        val mismatches = cases.map { it.jsonObject }.mapNotNull { case ->
            val field = (case.getValue("sig_field") as? JsonPrimitive)?.takeIf { it.isString }?.content
            val expected = case.getValue("canonical").jsonPrimitive.content.toByteArray(Charsets.UTF_8)
            val actual = CanonicalJson.encode(case.getValue("input").jsonObject, field)
            if (expected.contentEquals(actual)) null else case.getValue("name").jsonPrimitive.content
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun nonIntegerNumbersAreRefused() {
        val cases = Fixtures.parity.getValue("canonical_refused").jsonArray
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            assertThrows(ProtocolException::class.java) { CanonicalJson.encode(case.jsonObject.getValue("input").jsonObject) }
        }
    }

    @Test
    fun loneSurrogatesAreRefused() {
        assertThrows(ProtocolException::class.java) { CanonicalJson.encode(JsonObject(mapOf("s" to JsonPrimitive("a\uD800b")))) }
        assertThrows(ProtocolException::class.java) { CanonicalJson.encode(JsonObject(mapOf("s" to JsonPrimitive("\uDC00")))) }
    }

    @Test
    fun messagesRefuseUnknownAndMissingFields() {
        val signed = vector.getValue("signed").jsonObject
        assertEquals(signed, ActionRequest.fromJson(signed).toJson())
        assertThrows(ProtocolException::class.java) { ActionRequest.fromJson(JsonObject(signed + ("extra" to JsonPrimitive(1)))) }
        assertThrows(ProtocolException::class.java) { ActionRequest.fromJson(JsonObject(signed - "tier")) }
        assertThrows(ProtocolException::class.java) { Envelope.parse("not json") }
        assertThrows(ProtocolException::class.java) { Envelope.parse("""{"type":"nope","msg":{}}""") }
    }
}
