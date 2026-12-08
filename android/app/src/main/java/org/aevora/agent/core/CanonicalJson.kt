package org.aevora.agent.core

import java.math.BigInteger
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** A message that does not match the protocol or cannot be put in canonical form. */
class ProtocolException(message: String) : IllegalArgumentException(message)

/**
 * The canonical bytes of shared/protocol/README.md, identical to the Python reference
 * `aevora_shared.protocol.canonical`: keys sorted by code point at every depth, no whitespace,
 * raw UTF-8, the signature field (top level only) left out, non-integer numbers refused.
 */
object CanonicalJson {
    private val INTEGER = Regex("-?(0|[1-9][0-9]*)")

    fun encode(msg: JsonObject, sigField: String? = null): ByteArray =
        encodeToString(msg, sigField).toByteArray(Charsets.UTF_8)

    fun encodeToString(msg: JsonObject, sigField: String? = null): String {
        val out = StringBuilder()
        writeObject(out, if (sigField == null) msg else JsonObject(msg.filterKeys { it != sigField }))
        return out.toString()
    }

    /** Orders strings by Unicode code point (String.compareTo orders UTF-16 units instead). */
    val CODE_POINT_ORDER: Comparator<String> = Comparator { a, b ->
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a.codePointAt(i)
            val cb = b.codePointAt(j)
            if (ca != cb) return@Comparator ca.compareTo(cb)
            i += Character.charCount(ca)
            j += Character.charCount(cb)
        }
        (a.length - i).compareTo(b.length - j)
    }

    private fun write(out: StringBuilder, value: JsonElement) {
        when (value) {
            is JsonObject -> writeObject(out, value)
            is JsonArray -> {
                out.append('[')
                value.forEachIndexed { i, item ->
                    if (i > 0) out.append(',')
                    write(out, item)
                }
                out.append(']')
            }
            JsonNull -> out.append("null")
            is JsonPrimitive -> writePrimitive(out, value)
        }
    }

    private fun writeObject(out: StringBuilder, obj: JsonObject) {
        out.append('{')
        obj.keys.sortedWith(CODE_POINT_ORDER).forEachIndexed { i, key ->
            if (i > 0) out.append(',')
            writeString(out, key)
            out.append(':')
            write(out, obj.getValue(key))
        }
        out.append('}')
    }

    private fun writePrimitive(out: StringBuilder, value: JsonPrimitive) {
        val content = value.content
        when {
            value.isString -> writeString(out, content)
            content == "true" || content == "false" -> out.append(content)
            INTEGER.matches(content) -> out.append(BigInteger(content).toString())
            else -> throw ProtocolException("non-integer numbers are not allowed in signed messages")
        }
    }

    private fun writeString(out: StringBuilder, s: String) {
        out.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c == '\b' -> out.append("\\b")
                c == '\u000c' -> out.append("\\f")
                c < ' ' -> out.append("\\u00").append(HEX[c.code shr 4]).append(HEX[c.code and 0xf])
                Character.isHighSurrogate(c) -> {
                    if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) {
                        throw ProtocolException("lone surrogate cannot be encoded as UTF-8")
                    }
                    out.append(c).append(s[i + 1])
                    i++
                }
                Character.isLowSurrogate(c) -> throw ProtocolException("lone surrogate cannot be encoded as UTF-8")
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
    }

    private const val HEX = "0123456789abcdef"
}
