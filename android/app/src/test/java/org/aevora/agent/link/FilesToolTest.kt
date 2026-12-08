package org.aevora.agent.link

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.Fixtures
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.guardian.Guardian
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [FilesTool] and [SharePath] on their own, over an in-memory share folder. */
class FilesToolTest {
    private val guardian = Guardian(Fixtures.taxonomy)
    private val share = MemoryShare().apply {
        folders += "docs"
        files["docs/report.txt"] = "hello".toByteArray()
        files["notes.txt"] = "old".toByteArray()
    }
    private val tool = FilesTool(share)

    private fun req(tool: String, vararg args: Pair<String, JsonElement>): ActionRequest {
        val category = guardian.tools.getValue(tool)
        return ActionRequest(
            "req-00000001", "dev-a1b2", tool, JsonObject(args.toMap()), category, guardian.tier(category),
            1_765_152_000L, 1_765_152_120L,
        )
    }

    private fun s(text: String) = JsonPrimitive(text)

    private fun b64(bytes: ByteArray) = s(Base64.getEncoder().encodeToString(bytes))

    private fun reason(o: ToolOutcome) = o.body.jsonObject.str("reason")

    @Test
    fun nothingIsReadWrittenOrDeletedOnceKilled() {
        val before = share.files.mapValues { it.value.toList() }
        for (r in listOf(
            req(FilesTool.LIST_FILES),
            req(FilesTool.GET_FILE, "path" to s("notes.txt")),
            req(FilesTool.PUT_FILE, "path" to s("new.txt"), "base64" to b64(byteArrayOf(1))),
            req(FilesTool.PUT_FILE, "path" to s("notes.txt"), "base64" to b64(byteArrayOf(1)), "overwrite" to JsonPrimitive(true)),
            req(FilesTool.DELETE_FILE, "path" to s("notes.txt")),
        )) {
            val o = tool.run(r) { true }
            assertEquals(r.tool, ResultStatus.DENIED, o.status)
            assertEquals(Approvals.STOPPED, reason(o))
        }
        assertEquals(before, share.files.mapValues { it.value.toList() })
    }

    @Test
    fun traversalAndAbsolutePathsAreRefusedBeforeTheFolderIsTouched() {
        val bad = listOf(
            "../x", "/etc/x", "a/../../x", "%2e%2e/x", "%2E%2E%2Fx", "a/%2e%2e/%2e%2e/x", "%252e%252e/x", "..", ".",
            "a/./b", "a//b", "a\\..\\x", "/", "docs/\u0000x",
        )
        for (path in bad) {
            for ((name, extra) in listOf(
                FilesTool.LIST_FILES to arrayOf(),
                FilesTool.GET_FILE to arrayOf(),
                FilesTool.PUT_FILE to arrayOf("base64" to b64("x".toByteArray())),
                FilesTool.DELETE_FILE to arrayOf(),
            )) {
                val r = req(name, "path" to s(path), *extra)
                for (o in listOf(tool.check(r)!!, tool.run(r))) {
                    assertEquals("$name $path", ResultStatus.BLOCKED, o.status)
                    assertEquals("$name $path", FilesTool.BAD_PATH, reason(o))
                }
            }
        }
        assertEquals(emptyList<List<String>>(), share.touched)
        assertEquals(setOf("docs/report.txt", "notes.txt"), share.files.keys)
    }

    @Test
    fun plainPathsAreNamesTakenLiterally() {
        assertEquals(emptyList<String>(), SharePath.parse(""))
        assertEquals(listOf("docs"), SharePath.parse("docs/"))
        assertEquals(listOf("a", "b c.txt"), SharePath.parse("a/b c.txt"))
        assertEquals(listOf("50%25 off.txt"), SharePath.parse("50%25 off.txt")) // decodes to "50% off.txt": still plain
        assertEquals(listOf("..x", "x.."), SharePath.parse("..x/x.."))
        assertNull(SharePath.parse("a".repeat(SharePath.MAX_NAME_CHARS + 1)))
    }

    @Test
    fun noFolderChosenIsAnErrorForEveryTool() {
        share.chosen = false
        for (name in FilesTool.TOOLS) {
            val o = tool.run(req(name, "path" to s("notes.txt"), "base64" to b64(byteArrayOf(1))))
            assertEquals(ResultStatus.ERROR, o.status)
            assertEquals("choose the Aevora Share folder first", reason(o))
        }
        assertEquals(emptyList<List<String>>(), share.touched)
    }

    @Test
    fun listsTheRootAndSubfolders() {
        val root = tool.run(req(FilesTool.LIST_FILES))
        assertEquals(ResultStatus.DONE, root.status)
        val names = (root.body.jsonObject["entries"] as JsonArray).map { it.jsonObject.str("name") to it.jsonObject.str("type") }
        assertEquals(listOf("docs" to "folder", "notes.txt" to "file"), names)
        val docs = tool.run(req(FilesTool.LIST_FILES, "path" to s("docs")))
        assertEquals("docs", docs.body.jsonObject.str("path"))
        assertEquals(FilesTool.NO_FOLDER_AT, reason(tool.run(req(FilesTool.LIST_FILES, "path" to s("notes.txt")))))
    }

    @Test
    fun getFileReturnsBase64AndKeepsToTheSizeLimit() {
        val o = tool.run(req(FilesTool.GET_FILE, "path" to s("docs/report.txt")))
        assertEquals(ResultStatus.DONE, o.status)
        assertArrayEquals("hello".toByteArray(), Base64.getDecoder().decode(o.body.jsonObject.str("base64")))
        share.files["big.bin"] = ByteArray(FilesTool.MAX_BYTES)
        assertEquals(ResultStatus.DONE, tool.run(req(FilesTool.GET_FILE, "path" to s("big.bin"))).status)
        share.files["big.bin"] = ByteArray(FilesTool.MAX_BYTES + 1)
        assertEquals(FilesTool.TOO_LARGE, reason(tool.check(req(FilesTool.GET_FILE, "path" to s("big.bin")))!!))
        assertEquals(FilesTool.NO_FILE, reason(tool.run(req(FilesTool.GET_FILE, "path" to s("docs")))))
    }

    @Test
    fun putFileKeepsToTheSizeLimit() {
        val atLimit = req(FilesTool.PUT_FILE, "path" to s("a.bin"), "base64" to b64(ByteArray(FilesTool.MAX_BYTES)))
        assertEquals(ResultStatus.DONE, tool.run(atLimit).status)
        val over = req(FilesTool.PUT_FILE, "path" to s("b.bin"), "base64" to b64(ByteArray(FilesTool.MAX_BYTES + 1)))
        assertEquals(FilesTool.TOO_LARGE, reason(tool.run(over)))
        assertTrue("b.bin" !in share.files)
        val junk = req(FilesTool.PUT_FILE, "path" to s("c.bin"), "base64" to s("not base64!"))
        assertEquals("base64 is not valid", reason(tool.run(junk)))
    }

    @Test
    fun putFileRefusesOverwriteUnlessTheFlagIsTrueAndTheCardShowsIt() {
        val plain = req(FilesTool.PUT_FILE, "path" to s("notes.txt"), "base64" to b64("new".toByteArray()))
        assertEquals(FilesTool.EXISTS, reason(tool.run(plain)))
        for (flag in listOf(s("true"), JsonPrimitive(1))) {
            val loose = req(FilesTool.PUT_FILE, "path" to s("notes.txt"), "base64" to b64("new".toByteArray()), "overwrite" to flag)
            assertEquals("overwrite must be true or false", reason(tool.run(loose)))
        }
        assertArrayEquals("old".toByteArray(), share.files["notes.txt"])
        val flagged = req(FilesTool.PUT_FILE, "path" to s("notes.txt"), "base64" to b64("new".toByteArray()), "overwrite" to JsonPrimitive(true))
        assertEquals("Size: 3 bytes\nOverwrite: yes, replaces the existing file notes.txt", tool.cardDetail(flagged))
        assertEquals("Size: 3 bytes", tool.cardDetail(plain.copy(args = JsonObject(plain.args + ("path" to s("fresh.txt"))))))
        val o = tool.run(flagged)
        assertEquals(ResultStatus.DONE, o.status)
        assertEquals(JsonPrimitive(true), o.body.jsonObject["replaced"])
        assertArrayEquals("new".toByteArray(), share.files["notes.txt"])
    }

    @Test
    fun putFileCreatesParentFoldersButNeverReplacesAFolder() {
        assertEquals(ResultStatus.DONE, tool.run(req(FilesTool.PUT_FILE, "path" to s("new/deep/a.txt"), "base64" to b64(byteArrayOf(1)))).status)
        assertTrue("new/deep" in share.folders)
        val onFolder = req(FilesTool.PUT_FILE, "path" to s("docs"), "base64" to b64(byteArrayOf(1)), "overwrite" to JsonPrimitive(true))
        assertEquals(FilesTool.IS_FOLDER, reason(tool.run(onFolder)))
    }

    @Test
    fun deleteFileDeletesFilesOnly() {
        assertEquals(FilesTool.NOT_A_FILE, reason(tool.run(req(FilesTool.DELETE_FILE, "path" to s("docs")))))
        assertEquals(FilesTool.NO_FILE, reason(tool.run(req(FilesTool.DELETE_FILE, "path" to s("gone.txt")))))
        assertEquals(
            "Deletes docs/report.txt from the Aevora Share folder. This cannot be undone.",
            tool.cardDetail(req(FilesTool.DELETE_FILE, "path" to s("docs/report.txt"))),
        )
        assertEquals(ResultStatus.DONE, tool.run(req(FilesTool.DELETE_FILE, "path" to s("docs/report.txt"))).status)
        assertTrue("docs/report.txt" !in share.files)
    }
}
