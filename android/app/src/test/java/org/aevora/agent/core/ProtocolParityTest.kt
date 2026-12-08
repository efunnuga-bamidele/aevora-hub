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
            // What a 0.1.4 device sent (legacy scheme) still verifies.
            val legacy = v.getValue("signed_legacy").jsonObject
            assertTrue(kind.name, Signing.verify(legacy, kind, public))
            assertFalse(Signing.verify(JsonObject(legacy + ("device" to JsonPrimitive("dev-other"))), kind, public))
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

    /** The full message of a v2 vector: its `fill` (if any) sets result[field] = unit * repeat. */
    private fun v2Message(v: JsonObject): JsonObject {
        val m = v.getValue("message").jsonObject
        val fill = v.getValue("fill") as? JsonObject ?: return m
        val value = fill.getValue("unit").jsonPrimitive.content.repeat(fill.getValue("repeat").jsonPrimitive.content.toInt())
        val result = JsonObject(m.getValue("result").jsonObject + (fill.getValue("field").jsonPrimitive.content to JsonPrimitive(value)))
        return JsonObject(m + ("result" to result))
    }

    private fun hexOf(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /**
     * Scheme v2: the device's kinds, signed here through a Keystore-like signer (refuses inputs
     * over 16 KiB), give Python's signatures byte for byte, the signer sees 46 bytes even for the
     * >= 1 MiB body, and both v2 and legacy signatures verify while tampered ones do not.
     */
    @Test
    fun v2VectorsMatchPython() {
        val vectors = Fixtures.parity.getValue("signature_v2_vectors").jsonArray.map { it.jsonObject }
        assertTrue(vectors.any { it.getValue("canonical_length").jsonPrimitive.content.toInt() >= 1024 * 1024 })
        for (v in vectors) {
            val kind = SignedKind.valueOf(v.getValue("kind").jsonPrimitive.content)
            assertTrue(kind.name, kind.deviceSigned)
            val field = v.getValue("sig_field").jsonPrimitive.content
            assertEquals(kind.sigField, field)
            val public = v.getValue("public").jsonPrimitive.content
            val signer = KeystoreLikeSigner(BcSigner.fromSeed(hex(v.getValue("seed_hex").jsonPrimitive.content)))
            val msg = v2Message(v)
            val canonical = CanonicalJson.encode(msg)
            assertEquals(v.getValue("canonical_length").jsonPrimitive.content.toInt(), canonical.size)
            assertEquals(v.getValue("canonical_sha256").jsonPrimitive.content, hexOf(java.security.MessageDigest.getInstance("SHA-256").digest(canonical)))
            assertEquals(v.getValue("signed_bytes_hex").jsonPrimitive.content, hexOf(Signing.v2Bytes(canonical)))

            val signed = Signing.sign(msg, kind, signer)
            assertEquals(listOf(46), signer.inputs)
            val v2Sig = v.getValue("sig_v2").jsonPrimitive.content
            assertEquals(kind.name, v2Sig, signed.getValue(field).jsonPrimitive.content)

            val legacy = JsonObject(msg + (field to JsonPrimitive(v.getValue("sig_legacy").jsonPrimitive.content)))
            assertTrue(kind.name, Signing.verify(signed, kind, public))
            assertTrue(kind.name, Signing.verify(legacy, kind, public))
            for (s in listOf(signed, legacy)) {
                assertFalse(kind.name, Signing.verify(JsonObject(s + ("tampered" to JsonPrimitive(1))), kind, public))
            }
        }
        // A v2 signature over a different body does not verify this one.
        val (a, b) = vectors.filter { it.getValue("kind").jsonPrimitive.content == "ActionResult" }.map { v2Message(it) to it }
        val swapped = JsonObject(a.first + ("device_sig" to JsonPrimitive(b.second.getValue("sig_v2").jsonPrimitive.content)))
        assertFalse(Signing.verify(swapped, SignedKind.ActionResult, b.second.getValue("public").jsonPrimitive.content))
    }

    /** Legacy input is canonical JSON and begins with `{`; v2 input begins with the ASCII prefix. */
    @Test
    fun v2PrefixCannotCollideWithLegacyInput() {
        assertArrayEquals("aevora-sig-v2\n".toByteArray(Charsets.US_ASCII), Signing.V2_PREFIX)
        assertEquals(46, Signing.v2Bytes(ByteArray(0)).size)
        assertTrue(Signing.V2_PREFIX[0] != '{'.code.toByte())
        for (case in Fixtures.parity.getValue("canonical").jsonArray) {
            assertEquals('{'.code.toByte(), case.jsonObject.getValue("canonical").jsonPrimitive.content.toByteArray(Charsets.UTF_8)[0])
        }
        // The Hub's kinds stay legacy: the README vector still signs to the same bytes (above).
        assertEquals(setOf(SignedKind.ActionRequest, SignedKind.PairAccept), SignedKind.entries.filter { !it.deviceSigned }.toSet())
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
