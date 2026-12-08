package org.aevora.agent.service

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import org.aevora.agent.link.ChatGptApp
import org.aevora.agent.link.ChatGptHandoff

/**
 * The ChatGPT app for the hand-off: a share intent aimed at its package, and, when that does not
 * put the prompt in the message box, ACTION_SET_TEXT on its focused input field through the
 * agent's accessibility service. The only thing read in ChatGPT is that input field, to see whether
 * the shared prompt arrived; replies are never read here, and Send is never pressed.
 */
class AndroidChatGptApp(private val context: Context) : ChatGptApp {
    private val pkg = ChatGptHandoff.CHATGPT_PACKAGE

    override fun installed(): Boolean = try {
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    override fun share(text: String): Boolean {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text).setPackage(pkg)
        if (intent.resolveActivity(context.packageManager) == null) return false
        return start(intent)
    }

    override fun launch(): Boolean = context.packageManager.getLaunchIntentForPackage(pkg)?.let { start(it) } ?: false

    /** From the accessibility service while it is connected: it may start activities from the background. */
    private fun start(intent: Intent): Boolean = try {
        (AgentAccessibilityService.connected ?: context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (e: ActivityNotFoundException) {
        false
    } catch (e: SecurityException) {
        false
    }

    override fun boxShows(text: String): Boolean? {
        if (AgentAccessibilityService.connected == null) return null
        val want = squash(text)
        val until = SystemClock.uptimeMillis() + BOX_WAIT_MS
        while (SystemClock.uptimeMillis() < until) {
            val box = messageBox()
            if (box != null && want in squash(box.text?.toString().orEmpty())) return true
            Thread.sleep(POLL_MS)
        }
        return false
    }

    override fun fillBox(text: String): Boolean {
        val until = SystemClock.uptimeMillis() + OPEN_WAIT_MS
        while (SystemClock.uptimeMillis() < until) {
            messageBox()?.let { box ->
                val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
                return box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            }
            Thread.sleep(POLL_MS)
        }
        return false
    }

    /**
     * ChatGPT's message box while ChatGPT is the active window: its focused editable field, or
     * when nothing has input focus yet, its first editable field. Never a password field.
     */
    private fun messageBox(): AccessibilityNodeInfo? {
        val root = AgentAccessibilityService.connected?.rootInActiveWindow ?: return null
        if (root.packageName?.toString() != pkg) return null
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { usable(it) }?.let { return it }
        return firstEditable(root, 0)
    }

    private fun usable(node: AccessibilityNodeInfo) =
        node.isEditable && !node.isPassword && node.isVisibleToUser && node.packageName?.toString() == pkg

    private fun firstEditable(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (usable(node)) return node
        if (depth > MAX_DEPTH) return null
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child -> firstEditable(child, depth + 1)?.let { return it } }
        }
        return null
    }

    private fun squash(s: String) = s.replace(SPACES, " ").trim()

    private companion object {
        /** How long the shared prompt has to show up in the box. */
        const val BOX_WAIT_MS = 4_000L
        /** How long ChatGPT has to open with a message box before the fallback gives up. */
        const val OPEN_WAIT_MS = 6_000L
        const val POLL_MS = 250L
        const val MAX_DEPTH = 40
        val SPACES = Regex("\\s+")
    }
}
