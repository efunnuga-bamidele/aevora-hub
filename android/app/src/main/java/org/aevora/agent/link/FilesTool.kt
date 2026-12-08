package org.aevora.agent.link

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.ResultStatus

/**
 * Paths inside the Aevora Share folder: plain names joined by "/", relative to the folder. A
 * path is refused when it is absolute, has a backslash, a control character, an empty, "." or ".."
 * part, or has one once percent-decoded (up to [DECODE_ROUNDS] times, so `%2e%2e` and `%252e%252e`
 * count as ".."). Names are otherwise taken literally. One trailing "/" is allowed.
 */
object SharePath {
    const val MAX_CHARS = 1024
    const val MAX_NAME_CHARS = 255
    private const val DECODE_ROUNDS = 4

    /** The names in [raw], or null when it is refused; "" is the folder itself. */
    fun parse(raw: String): List<String>? {
        if (raw.isEmpty()) return emptyList()
        if (!contained(raw)) return null
        return raw.removeSuffix("/").split('/')
    }

    /** True when [raw], and every percent-decoded form of it, names something inside the folder. */
    private fun contained(raw: String): Boolean {
        var text = raw
        for (round in 0..DECODE_ROUNDS) {
            if (!plain(text)) return false
            val decoded = percentDecode(text)
            if (decoded == text) return true
            text = decoded
        }
        return false // still decoding after every round: refuse rather than guess
    }

    private fun plain(text: String): Boolean {
        if (text.length > MAX_CHARS || text.startsWith('/')) return false
        if (text.any { it == '\\' || it < ' ' || it == '\u007f' }) return false
        return text.removeSuffix("/").split('/').all { it.isNotEmpty() && it != "." && it != ".." && it.length <= MAX_NAME_CHARS }
    }

    /** Decodes %XX escapes as UTF-8; a "%" not followed by two hex digits stays as it is. */
    private fun percentDecode(text: String): String {
        if ('%' !in text) return text
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 < text.length && hex(text[i + 1]) >= 0 && hex(text[i + 2]) >= 0) {
                out.write(hex(text[i + 1]) * 16 + hex(text[i + 2]))
                i += 3
            } else {
                val cp = text.codePointAt(i)
                out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
                i += Character.charCount(cp)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun hex(c: Char): Int = Character.digit(c, 16)
}

/**
 * The Aevora Share folder tools: `list_files`, `get_file`, `put_file` and `delete_file`. Only the
 * folder the owner chose is reachable, through [SharePath]. Files are at most [MAX_BYTES], moved
 * as base64. `put_file` never replaces a file unless `overwrite` is true (and the card says so);
 * `delete_file` deletes files only, never folders.
 *
 * [check] gives the refusals that come before any card; [run] repeats it right before acting, so
 * a file that appeared or changed while the card waited is caught.
 */
class FilesTool(private val share: ShareFolder) {
    /** Refusals before a card: no folder, a bad path or args, a missing file, a file in the way. */
    fun check(req: ActionRequest): ToolOutcome? = prepare(req).refused

    /** The card's extra lines for `put_file` (size, overwrite) and `delete_file`. */
    fun cardDetail(req: ActionRequest): String? {
        val p = prepare(req)
        if (p.refused != null) return null
        return when (req.tool) {
            PUT_FILE -> listOfNotNull(
                "Size: ${size(p.bytes!!.size.toLong())}",
                if (p.overwrite) "Overwrite: yes, replaces the existing file ${p.raw}" else null,
            ).joinToString("\n")
            DELETE_FILE -> "Deletes ${p.raw} from the Aevora Share folder. This cannot be undone."
            else -> null
        }
    }

    /** Runs [req] after checking it again; nothing is read, written or deleted once [halted] (the kill switch). */
    fun run(req: ActionRequest, halted: () -> Boolean = { false }): ToolOutcome {
        val p = prepare(req)
        p.refused?.let { return it }
        if (halted()) return ToolOutcome.stopped()
        val path = p.path!!
        return when (req.tool) {
            LIST_FILES -> listFiles(p.raw, path)
            GET_FILE -> getFile(p.raw, path)
            PUT_FILE -> if (share.write(path, p.bytes!!, p.overwrite)) {
                done("path" to JsonPrimitive(p.raw), "size" to JsonPrimitive(p.bytes.size), "replaced" to JsonPrimitive(p.exists))
            } else {
                error(WRITE_FAILED)
            }
            DELETE_FILE -> if (share.delete(path)) done("path" to JsonPrimitive(p.raw)) else error(DELETE_FAILED)
            else -> ToolOutcome.reason(ResultStatus.BLOCKED, "not available yet")
        }
    }

    private class Prepared(
        val refused: ToolOutcome?,
        val raw: String = "",
        val path: List<String>? = null,
        val bytes: ByteArray? = null,
        val overwrite: Boolean = false,
        val exists: Boolean = false,
    )

    private fun refuse(outcome: ToolOutcome) = Prepared(outcome)

    private fun prepare(req: ActionRequest): Prepared {
        if (!share.chosen()) return refuse(error(NO_FOLDER))
        val args = req.args
        val raw = when (val v = args["path"]) {
            null -> if (req.tool == LIST_FILES) "" else return refuse(error("${req.tool} needs path"))
            else -> (v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return refuse(error("path must be text"))
        }
        val path = SharePath.parse(raw) ?: return refuse(ToolOutcome.reason(ResultStatus.BLOCKED, BAD_PATH))
        val shown = path.joinToString("/")
        if (req.tool != LIST_FILES && path.isEmpty()) return refuse(error("${req.tool} needs a file path"))
        val at = share.stat(path)
        return when (req.tool) {
            LIST_FILES -> if (at?.folder == true) Prepared(null, shown, path) else refuse(error(NO_FOLDER_AT))
            GET_FILE -> when {
                at == null || at.folder -> refuse(error(NO_FILE))
                at.size > MAX_BYTES -> refuse(error(TOO_LARGE))
                else -> Prepared(null, shown, path)
            }
            DELETE_FILE -> when {
                at == null -> refuse(error(NO_FILE))
                at.folder -> refuse(ToolOutcome.reason(ResultStatus.BLOCKED, NOT_A_FILE))
                else -> Prepared(null, shown, path, exists = true)
            }
            PUT_FILE -> preparePut(args, shown, path, at)
            else -> refuse(ToolOutcome.reason(ResultStatus.BLOCKED, "not available yet"))
        }
    }

    private fun preparePut(args: JsonObject, shown: String, path: List<String>, at: ShareEntry?): Prepared {
        val overwrite = when (val v = args["overwrite"]) {
            null -> false
            else -> (v as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: return refuse(error("overwrite must be true or false"))
        }
        val text = (args["base64"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return refuse(error("put_file needs base64"))
        if (text.length > MAX_BASE64_CHARS) return refuse(error(TOO_LARGE))
        val bytes = try {
            Base64.getDecoder().decode(text)
        } catch (e: IllegalArgumentException) {
            return refuse(error("base64 is not valid"))
        }
        if (bytes.size > MAX_BYTES) return refuse(error(TOO_LARGE))
        return when {
            at?.folder == true -> refuse(error(IS_FOLDER))
            at != null && !overwrite -> refuse(error(EXISTS))
            else -> Prepared(null, shown, path, bytes, overwrite, exists = at != null)
        }
    }

    private fun listFiles(shown: String, path: List<String>): ToolOutcome {
        val all = share.list(path).sortedBy { it.name }
        val entries = all.take(MAX_ENTRIES).map {
            JsonObject(
                mapOf(
                    "name" to JsonPrimitive(it.name),
                    "type" to JsonPrimitive(if (it.folder) "folder" else "file"),
                    "size" to JsonPrimitive(it.size),
                    "modified" to JsonPrimitive(it.modified),
                ),
            )
        }
        return done("path" to JsonPrimitive(shown), "entries" to JsonArray(entries), "truncated" to JsonPrimitive(all.size > MAX_ENTRIES))
    }

    private fun getFile(shown: String, path: List<String>): ToolOutcome {
        val bytes = share.read(path, MAX_BYTES) ?: return error(NO_FILE)
        if (bytes.size > MAX_BYTES) return error(TOO_LARGE)
        return done(
            "path" to JsonPrimitive(shown), "size" to JsonPrimitive(bytes.size),
            "base64" to JsonPrimitive(Base64.getEncoder().encodeToString(bytes)),
        )
    }

    private fun done(vararg fields: Pair<String, JsonElement>) = ToolOutcome(ResultStatus.DONE, JsonObject(fields.toMap()))

    private fun error(text: String) = ToolOutcome.reason(ResultStatus.ERROR, text)

    companion object {
        const val LIST_FILES = "list_files"
        const val GET_FILE = "get_file"
        const val PUT_FILE = "put_file"
        const val DELETE_FILE = "delete_file"
        val TOOLS = setOf(LIST_FILES, GET_FILE, PUT_FILE, DELETE_FILE)

        const val MAX_BYTES = 5 * 1024 * 1024
        /** Base64 of [MAX_BYTES], padded: longer text is refused before it is decoded. */
        const val MAX_BASE64_CHARS = (MAX_BYTES + 2) / 3 * 4
        const val MAX_ENTRIES = 500

        const val NO_FOLDER = "choose the Aevora Share folder first"
        const val BAD_PATH = "the path must stay inside the Aevora Share folder"
        const val NO_FOLDER_AT = "no such folder in the Aevora Share folder"
        const val NO_FILE = "no such file in the Aevora Share folder"
        const val TOO_LARGE = "the file is larger than 5 MB"
        const val EXISTS = "a file with that name exists; pass overwrite=true to replace it"
        const val IS_FOLDER = "a folder with that name exists"
        const val NOT_A_FILE = "will only delete files, not folders"
        const val WRITE_FAILED = "the file could not be written"
        const val DELETE_FAILED = "the file could not be deleted"

        /** "512 bytes", "12.3 KB", "4.8 MB". */
        fun size(bytes: Long): String = when {
            bytes < 1024 -> "$bytes bytes"
            bytes < 1024 * 1024 -> "%.1f KB".format(java.util.Locale.ROOT, bytes / 1024.0)
            else -> "%.1f MB".format(java.util.Locale.ROOT, bytes / (1024.0 * 1024.0))
        }
    }
}
