package org.aevora.agent.setup

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TermuxCommandsTest {
    @Test
    fun theAllowListIsExactlyTheFourFixedCommands() {
        val home = "/data/data/com.termux/files/home"
        val bash = "/data/data/com.termux/files/usr/bin/bash"
        val scripts = "$home/aevora-hub/hub/termux"
        val expected = mapOf(
            HubAction.INSTALL_UPDATE to TermuxCommand(bash, listOf("$scripts/install-hub-termux.sh"), home, background = false),
            HubAction.START to TermuxCommand(bash, listOf("$scripts/aevora-hub-boot.sh", "start"), home, background = true),
            HubAction.STOP to TermuxCommand(bash, listOf("$scripts/aevora-hub-boot.sh", "stop"), home, background = true),
            HubAction.STATUS to TermuxCommand("$home/.local/share/aevora-hub-host/venv/bin/aevora-hub", listOf("status"), home, background = false),
        )
        assertEquals(expected.keys, HubAction.entries.toSet())
        assertEquals(expected, HubAction.entries.associateWith { TermuxCommands.forAction(it) })
    }

    @Test
    fun everyCommandIsAnAbsolutePathInsideTermux() {
        for (action in HubAction.entries) {
            val cmd = TermuxCommands.forAction(action)
            assertTrue(cmd.path, cmd.path.startsWith("/data/data/com.termux/files/"))
            val scripts = cmd.arguments.filter { it.startsWith("/") }
            scripts.forEach { assertTrue(it, it.startsWith("/data/data/com.termux/files/home/aevora-hub/hub/termux/")) }
            assertTrue(cmd.arguments.none { it.contains(' ') || it.contains(';') || it.contains('$') })
        }
    }

    /**
     * Tap-only: the RUN_COMMAND sender ([org.aevora.agent.ui.TermuxRunner]) is used only by the setup
     * checklist screen in ui/, so nothing the Hub can reach (link/ tool dispatch, service/, guardian/, core/)
     * can start a Termux command. A plain source scan, so it also holds for code this test cannot compile.
     */
    @Test
    fun onlyUiReferencesTheTermuxSender() {
        val root = listOf("src/main/java/org/aevora/agent", "android/app/src/main/java/org/aevora/agent")
            .map(::File).firstOrNull { it.isDirectory } ?: error("main sources not found from ${File(".").absolutePath}")
        val sources = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("found no link/ sources", sources.any { it.parentFile.name == "link" })
        val senderNames = listOf("TermuxRunner", "RUN_COMMAND")
        val offenders = sources.filter { file ->
            val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
            val allowed = rel == "ui/TermuxRunner.kt" || rel == "ui/ChecklistScreen.kt"
            !allowed && senderNames.any { file.readText().contains(it) }
        }.map { it.relativeTo(root).path }
        assertEquals("only the checklist screen may reference the Termux sender", emptyList<String>(), offenders)
        val link = sources.filter { it.parentFile.name == "link" }
        val linkHits = link.filter { f -> (senderNames + listOf("TermuxCommands", "HubAction", "com.termux")).any { f.readText().contains(it) } }
        assertEquals("link/ must never reach Termux", emptyList<File>(), linkHits)
    }
}
