package org.aevora.agent.guardian

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.aevora.agent.core.Fixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every Guardian answer must equal the Python reference (shared/tests/fixtures/parity.json). */
class GuardianParityTest {
    private val guardian = Guardian(Fixtures.taxonomy)

    private fun cases(name: String): List<JsonObject> = Fixtures.parity.getValue(name).jsonArray.map { it.jsonObject }

    @Test
    fun everyDecisionMatchesPython() {
        val cases = cases("decisions")
        assertTrue(cases.size > 800)
        val mismatches = cases.mapNotNull { c ->
            val args: JsonElement? = c.getValue("args").takeUnless { it is JsonNull }
            val actual = guardian.decide(
                category = c.getValue("category").jsonPrimitive.content,
                preset = c.getValue("preset").jsonPrimitive.content,
                foregroundApp = c.getValue("foreground_app").jsonPrimitive.content,
                args = args,
                tool = c.getValue("tool").jsonPrimitive.content,
                handoffGrant = c.getValue("handoff_grant").jsonPrimitive.boolean,
            ).id
            val expected = c.getValue("decision").jsonPrimitive.content
            if (actual == expected) null else "$c -> $actual"
        }
        assertEquals(emptyList<String>(), mismatches)
    }

    @Test
    fun sensitiveAppsMatchPython() {
        val mismatches = cases("sensitive_apps").filter {
            guardian.isSensitiveApp(it.getValue("app").jsonPrimitive.content) != it.getValue("sensitive").jsonPrimitive.boolean
        }
        assertEquals(emptyList<JsonObject>(), mismatches)
    }

    @Test
    fun secretTextMatchesPython() {
        val mismatches = cases("secret_text").filter {
            guardian.looksSecret(it.getValue("text").jsonPrimitive.content) != it.getValue("secret").jsonPrimitive.boolean
        }
        assertEquals(emptyList<JsonObject>(), mismatches)
    }

    @Test
    fun secretTextInPartsMatchesPython() {
        val cases = cases("secret_joined")
        assertTrue(cases.any { it.getValue("secret").jsonPrimitive.boolean })
        val mismatches = cases.filter {
            val parts = it.getValue("parts").jsonArray.map { p -> p.jsonPrimitive.content }
            guardian.looksSecretJoined(*parts.toTypedArray()) != it.getValue("secret").jsonPrimitive.boolean
        }
        assertEquals(emptyList<JsonObject>(), mismatches)
    }

    @Test
    fun screenOffLimitsMatchPython() {
        val cases = cases("screen_off_limits")
        assertTrue(cases.any { it.getValue("reason") !is JsonNull })
        val mismatches = cases.filter {
            val expected = it.getValue("reason").takeUnless { r -> r is JsonNull }?.jsonPrimitive?.content
            guardian.screenOffLimits(it.getValue("tool").jsonPrimitive.content, it.getValue("package").jsonPrimitive.content) != expected
        }
        assertEquals(emptyList<JsonObject>(), mismatches)
    }

    @Test
    fun unknownCategoryOrPresetRefused() {
        for (c in cases("unknown")) {
            assertThrows(IllegalArgumentException::class.java) {
                guardian.decide(c.getValue("category").jsonPrimitive.content, c.getValue("preset").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun rulesComeFromTheTaxonomy() {
        assertEquals(listOf("conversation", "observer", "assistant", "operator", "autopilot"), guardian.presetIds)
        assertEquals("assistant", guardian.defaultPreset)
        assertTrue(guardian.tools.values.all { it in guardian.tiers })
        // Raising the tier floor in the data changes the decision: nothing is hard-coded.
        val lowered = Fixtures.taxonomy.replace("\"ask_at_or_above_tier\": 3", "\"ask_at_or_above_tier\": 2")
        assertEquals(Decision.ALLOW, guardian.decide("create_event", "autopilot"))
        assertEquals(Decision.ASK_FIRST, Guardian(lowered).decide("create_event", "autopilot"))
    }
}
