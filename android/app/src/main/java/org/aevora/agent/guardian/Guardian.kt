package org.aevora.agent.guardian

import java.util.regex.Pattern
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A Guardian decision; ids match the taxonomy's `decisions`, in the same order. */
enum class Decision(val id: String) {
    ALLOW("allow"), ASK_FIRST("ask_first"), BLOCK("block");

    companion object {
        fun fromId(id: String): Decision =
            entries.firstOrNull { it.id == id } ?: throw IllegalArgumentException("unknown decision: $id")
    }
}

/**
 * The Guardian policy, read entirely from shared/guardian/taxonomy.json (packaged as the asset
 * `taxonomy.json`), applying the same checks in the same order as the Python reference
 * `aevora_shared.guardian.decide`: the floors first (no preset can lift them), then the preset
 * rule, then the tier floor, then the caps for messages and the ChatGPT hand-off.
 *
 * [picklist] returns the package names the owner marked as banking or payment apps on this
 * device; they count as sensitive apps everywhere, on top of the taxonomy heuristic.
 */
class Guardian(taxonomyJson: String, private val picklist: () -> Set<String> = { emptySet() }) {
    private class Rule(val allowMaxTier: Int, val allow: Set<String>, val ask: Set<String>, val otherwise: Decision)

    private val taxonomy: JsonObject = Json.parseToJsonElement(taxonomyJson).jsonObject

    /** Category id to tier. */
    val tiers: Map<String, Int> = taxonomy.getValue("categories").jsonArray.associate {
        it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject.getValue("tier").jsonPrimitive.int
    }

    /** Preset ids in taxonomy order. */
    val presetIds: List<String>

    val defaultPreset: String = taxonomy.getValue("default_preset").jsonPrimitive.content

    /** Tool name to category id. */
    val tools: Map<String, String> = taxonomy.getValue("tools").jsonObject.mapValues { it.value.jsonPrimitive.content }

    private val rules: Map<String, Rule>
    private val alwaysBlock: Set<String>
    private val sensitiveAppBlockExcept: Set<String>
    private val secretArgsBlock: Boolean
    private val askAtOrAboveTier: Int
    private val neverAllow: Set<String>
    private val askUnlessHandoffGrant: Set<String>
    private val destinationArgs: Map<String, Set<String>>

    private val sensitiveAppIds: Set<String>
    private val sensitiveAppName: Pattern
    private val securitySettings: Pattern
    private val cardShape: Pattern
    private val cardDigitsMin: Int
    private val cardDigitsMax: Int
    private val iban: Pattern
    private val secretWord: Pattern
    private val credential: Pattern
    private val otpPatterns: List<Pattern>

    private class OffLimits(val packages: Pattern, val tools: Set<String>, val reason: String)
    private val offLimits: List<OffLimits>

    init {
        val decisionIds = taxonomy.getValue("decisions").jsonArray.map { it.jsonPrimitive.content }
        require(decisionIds == Decision.entries.map { it.id }) { "taxonomy decisions $decisionIds" }

        val presets = taxonomy.getValue("presets").jsonArray.map { it.jsonObject }
        presetIds = presets.map { it.getValue("id").jsonPrimitive.content }
        rules = presets.associate { preset ->
            val rule = preset.getValue("rule").jsonObject
            preset.getValue("id").jsonPrimitive.content to Rule(
                rule.getValue("allow_max_tier").jsonPrimitive.int,
                rule.strings("allow"),
                rule.strings("ask"),
                Decision.fromId(rule.getValue("otherwise").jsonPrimitive.content),
            )
        }

        val floors = taxonomy.getValue("floors").jsonObject
        alwaysBlock = floors.strings("always_block")
        sensitiveAppBlockExcept = floors.strings("sensitive_app_block_except")
        secretArgsBlock = floors.getValue("secret_args_block").jsonPrimitive.boolean
        askAtOrAboveTier = floors.getValue("ask_at_or_above_tier").jsonPrimitive.int
        neverAllow = floors.strings("never_allow")
        askUnlessHandoffGrant = floors.strings("ask_unless_handoff_grant")

        val sensitive = taxonomy.getValue("sensitive_apps").jsonObject
        sensitiveAppIds = sensitive.strings("ids")
        sensitiveAppName = compile(sensitive.getValue("name_pattern").jsonObject)
        securitySettings = compile(sensitive.getValue("security_settings_pattern").jsonObject)

        val secret = taxonomy.getValue("secret_text").jsonObject
        destinationArgs = secret.getValue("destination_args").jsonObject.mapValues { (_, keys) ->
            keys.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }
        cardShape = compile(secret.getValue("card_shape").jsonObject)
        val cardDigits = secret.getValue("card_digits").jsonObject
        require(cardDigits.getValue("check").jsonPrimitive.content == "luhn") { "unknown card check" }
        cardDigitsMin = cardDigits.getValue("min").jsonPrimitive.int
        cardDigitsMax = cardDigits.getValue("max").jsonPrimitive.int
        iban = compile(secret.getValue("iban").jsonObject)
        secretWord = compile(secret.getValue("secret_word").jsonObject)
        credential = compile(secret.getValue("credential").jsonObject)
        otpPatterns = secret.getValue("otp_patterns").jsonObject.getValue("patterns").jsonArray.map { compile(it.jsonObject) }

        offLimits = taxonomy.getValue("screen_off_limits").jsonObject.getValue("rules").jsonArray.map {
            val rule = it.jsonObject
            OffLimits(compile(rule.getValue("packages").jsonObject), rule.strings("tools"), rule.getValue("reason").jsonPrimitive.content)
        }
    }

    /** SEND, POST, SHARE, CALL: the floor's `never_allow`; always a card, showing the exact text. */
    val messageCategories: Set<String> get() = neverAllow

    fun tier(category: String): Int = tiers[category] ?: throw IllegalArgumentException("unknown category: $category")

    /** Banking, wallet, password and authenticator apps: the taxonomy heuristic or the owner's picklist. */
    fun isSensitiveApp(appId: String, name: String = ""): Boolean = matchesHeuristic(appId, name) || appId in picklist()

    /** The taxonomy heuristic alone (package/app id or display name), without the picklist. */
    fun matchesHeuristic(appId: String, name: String = ""): Boolean {
        val id = appId.removeSuffix(".desktop")
        return id in sensitiveAppIds || securitySettings.matcher(id).lookingAt() ||
            sensitiveAppName.matcher(id).find() || sensitiveAppName.matcher(name).find()
    }

    /**
     * Why screen tool [tool] may not run with [pkg] in front (or, for `open_app`, as its target):
     * settings, install and permission screens for acting tools, SystemUI for reads. Null if it may.
     */
    fun screenOffLimits(tool: String, pkg: String): String? =
        offLimits.firstOrNull { tool in it.tools && it.packages.matcher(pkg).find() }?.reason

    /** False for the categories the sensitive-app floor lets run with a sensitive app in front (`compute`). */
    fun blocksInSensitiveApp(category: String): Boolean = category !in sensitiveAppBlockExcept

    /** Card numbers (Luhn-checked), IBANs, PINs and codes, one-time codes, API keys, private keys. */
    fun looksSecret(text: String): Boolean {
        val m = cardShape.matcher(text)
        while (m.find()) {
            val digits = m.group().codePoints().filter { Character.getType(it) == Character.DECIMAL_DIGIT_NUMBER.toInt() }
                .map { Character.digit(it, 10) }.toArray()
            if (digits.size in cardDigitsMin..cardDigitsMax && luhn(digits)) return true
        }
        return iban.matcher(text).find() || secretWord.matcher(text).find() || credential.matcher(text).find() ||
            otpPatterns.any { it.matcher(text).find() }
    }

    /** [looksSecret] over text shown in parts (a title and its text, a label and its value), joined by newlines. */
    fun looksSecretJoined(vararg parts: String?): Boolean =
        looksSecret(parts.filterNot { it.isNullOrEmpty() }.joinToString("\n"))

    /** The preset rule alone, before any floor. */
    fun presetDecision(category: String, preset: String): Decision {
        val rule = rules[preset] ?: throw IllegalArgumentException("unknown preset: $preset")
        if (tier(category) <= rule.allowMaxTier || category in rule.allow) return Decision.ALLOW
        if (category in rule.ask) return Decision.ASK_FIRST
        return rule.otherwise
    }

    /** The decision for one action; [args] are the ActionRequest args, [tool] its tool name. */
    fun decide(
        category: String,
        preset: String,
        foregroundApp: String = "",
        args: JsonElement? = null,
        tool: String = "",
        handoffGrant: Boolean = false,
    ): Decision {
        require(category in tiers) { "unknown category: $category" }
        require(preset in rules) { "unknown preset: $preset" }
        if (category in alwaysBlock) return Decision.BLOCK
        if (foregroundApp.isNotEmpty() && isSensitiveApp(foregroundApp) && category !in sensitiveAppBlockExcept) {
            return Decision.BLOCK
        }
        if (secretArgsBlock && strings(floorArgs(args, tool)).any { looksSecret(it) }) return Decision.BLOCK
        var decision = presetDecision(category, preset)
        if (decision == Decision.BLOCK) return Decision.BLOCK
        if (decision == Decision.ALLOW && tier(category) >= askAtOrAboveTier) {
            decision = Decision.ASK_FIRST // ai_handoff with a grant is lifted again just below
        }
        if (category in neverAllow) return Decision.ASK_FIRST
        if (category in askUnlessHandoffGrant) return if (handoffGrant) Decision.ALLOW else Decision.ASK_FIRST
        return decision
    }

    /** args without the destination keys of [tool] (a number being texted is not a secret). */
    private fun floorArgs(args: JsonElement?, tool: String): JsonElement? {
        val skip = destinationArgs[tool]
        if (skip.isNullOrEmpty() || args !is JsonObject) return args
        return JsonObject(args.filterKeys { it !in skip })
    }

    private fun strings(value: JsonElement?): Sequence<String> = when (value) {
        is JsonObject -> value.values.asSequence().flatMap { strings(it) }
        is JsonArray -> value.asSequence().flatMap { strings(it) }
        is JsonPrimitive -> if (value.isString) sequenceOf(value.content) else emptySequence()
        null -> emptySequence()
    }

    private companion object {
        fun JsonObject.strings(name: String): Set<String> =
            getValue(name).jsonArray.map { it.jsonPrimitive.content }.toSet()

        fun luhn(digits: IntArray): Boolean {
            var total = 0
            for (i in digits.indices) {
                val n = digits[digits.size - 1 - i] * (if (i % 2 == 1) 2 else 1)
                total += if (n > 9) n - 9 else n
            }
            return total % 10 == 0
        }

        /**
         * Python's `re` matches \d, \w, \s and \b over Unicode and folds case over Unicode, and
         * its `$` only treats \n as a line end. UNICODE_CHARACTER_CLASS gives the JVM the same
         * classes; Android's ICU regex always uses them and may refuse the flag, so it is dropped
         * there.
         */
        fun compile(spec: JsonObject): Pattern {
            val pattern = spec.getValue("pattern").jsonPrimitive.content
            var flags = Pattern.UNIX_LINES
            if (spec.getValue("ignore_case").jsonPrimitive.boolean) flags = flags or Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            return try {
                Pattern.compile(pattern, flags or Pattern.UNICODE_CHARACTER_CLASS)
            } catch (e: IllegalArgumentException) {
                Pattern.compile(pattern, flags)
            }
        }
    }
}
