package org.aevora.agent.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** Test resources copied by Gradle from shared/ (see app/build.gradle.kts). */
object Fixtures {
    fun text(name: String): String =
        requireNotNull(Fixtures::class.java.getResourceAsStream("/$name")) { "missing test resource $name" }
            .use { it.readBytes().toString(Charsets.UTF_8) }

    val parity: JsonObject by lazy { Json.parseToJsonElement(text("parity.json")).jsonObject }

    val taxonomy: String by lazy { text("taxonomy.json") }
}
