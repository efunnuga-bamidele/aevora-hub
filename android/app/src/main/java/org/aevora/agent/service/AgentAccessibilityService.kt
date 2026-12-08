package org.aevora.agent.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.aevora.agent.link.AppLauncher
import org.aevora.agent.link.Bounds
import org.aevora.agent.link.Capture
import org.aevora.agent.link.Front
import org.aevora.agent.link.ScreenNode
import org.aevora.agent.link.ScreenPort
import org.aevora.agent.link.ScreenTools
import org.aevora.agent.link.ScreenWindow
import org.aevora.agent.link.ScrollDirection
import org.aevora.agent.link.WindowKind

/**
 * The accessibility service behind the screen tools. The app in front is read from the window list
 * when a tool runs ([Front]); window changes only name the windows' classes for refusals. It reads
 * or acts only when a tool runs and keeps nothing else.
 */
class AgentAccessibilityService : AccessibilityService() {
    /** The class each window's last state change named, by window id; read only for windows listed now. */
    private val classes = object : LinkedHashMap<Int, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, String>?) = size > MAX_CLASSES
    }

    override fun onServiceConnected() {
        connected = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val cls = event.className?.toString() ?: return
            synchronized(classes) { classes[event.windowId] = cls }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (connected === this) connected = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    /** The window list for [Front.of], or null when it cannot be read. */
    internal fun windowList(): List<ScreenWindow>? = readWindows()?.let(::views)

    /** The root of the window [Front.of] picks, or null. */
    internal fun frontRoot(): AccessibilityNodeInfo? {
        val all = readWindows() ?: return null
        val id = Front.of(views(all)).windowId ?: return null
        return all.firstOrNull { it.id == id }?.root
    }

    private fun readWindows(): List<AccessibilityWindowInfo>? = try {
        windows
    } catch (e: RuntimeException) {
        null
    }

    /**
     * The package is read for the active, focused and app windows (a root read is a call to the app;
     * an app window beside the app in front may be the agent's own card), the class for the active
     * and focused ones only.
     */
    private fun views(all: List<AccessibilityWindowInfo>): List<ScreenWindow> {
        val known = synchronized(classes) { HashMap(classes) }
        return all.map { w ->
            val read = w.isActive || w.isFocused
            ScreenWindow(
                w.id, kind(w.type), w.isActive, w.isFocused,
                pkg = if (read || w.type == AccessibilityWindowInfo.TYPE_APPLICATION) w.root?.packageName?.toString().orEmpty() else "",
                cls = if (read) known[w.id].orEmpty() else "",
                bounds = Rect().also { w.getBoundsInScreen(it) }.let { Bounds(it.left, it.top, it.right, it.bottom) },
            )
        }
    }

    private fun kind(type: Int): WindowKind = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> WindowKind.APPLICATION
        AccessibilityWindowInfo.TYPE_SYSTEM -> WindowKind.SYSTEM
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> WindowKind.INPUT_METHOD
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> WindowKind.ACCESSIBILITY_OVERLAY
        else -> WindowKind.OTHER
    }

    /**
     * True while the active or focused window, or the active window's tree, is a system window
     * (TYPE_SYSTEM: SystemUI dialogs such as the screen-capture consent or a USB prompt). The
     * window list needs flagRetrieveInteractiveWindows; when it cannot be read this says true.
     */
    internal fun systemWindowActive(): Boolean {
        val all = try {
            windows
        } catch (e: RuntimeException) {
            return true
        }
        if (all.isEmpty()) return true
        if (all.any { (it.isActive || it.isFocused) && it.type == AccessibilityWindowInfo.TYPE_SYSTEM }) return true
        return rootInActiveWindow?.window?.type == AccessibilityWindowInfo.TYPE_SYSTEM
    }

    /** Runs one gesture and waits (bounded) for it to complete. */
    internal fun gesture(path: Path, durationMs: Long): Boolean {
        val done = CountDownLatch(1)
        var ok = false
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val sent = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok = true
                    done.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) = done.countDown()
            },
            null,
        )
        return sent && done.await(GESTURE_WAIT_MS, TimeUnit.MILLISECONDS) && ok
    }

    /**
     * Takes a screenshot of the default display (API 30+), waits (bounded) for it, and returns it
     * as PNG scaled to at most [maxSide] px on its long side. Android's refusals, a window that
     * does not allow screenshots among them, come back as [Capture.Failed].
     */
    internal fun screenshot(maxSide: Int): Capture {
        val done = CountDownLatch(1)
        var shot: AccessibilityService.ScreenshotResult? = null
        var code = 0
        takeScreenshot(
            Display.DEFAULT_DISPLAY, Executor { it.run() },
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    shot = result
                    done.countDown()
                }

                override fun onFailure(errorCode: Int) {
                    code = errorCode
                    done.countDown()
                }
            },
        )
        if (!done.await(SCREENSHOT_WAIT_MS, TimeUnit.MILLISECONDS)) return Capture.Failed("Android did not take the screenshot in time")
        val result = shot ?: return Capture.Failed(failure(code))
        return result.hardwareBuffer.use { buffer ->
            val hardware = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace) ?: return Capture.Failed("the screenshot could not be read")
            val full = hardware.copy(Bitmap.Config.ARGB_8888, false)
            hardware.recycle()
            val (w, h) = ScreenTools.scaledSize(full.width, full.height, maxSide)
            val scaled = if (w == full.width && h == full.height) full else Bitmap.createScaledBitmap(full, w, h, true).also { full.recycle() }
            val png = ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            scaled.recycle()
            Capture.Png(png, w, h)
        }
    }

    private fun failure(code: Int): String = when (code) {
        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "the app in front does not allow screenshots"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "too soon after the last screenshot; try again in a second"
        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "the accessibility service may not take screenshots; turn it off and on again"
        else -> "the screenshot failed (Android error $code)"
    }

    companion object {
        private const val GESTURE_WAIT_MS = 3_000L
        private const val SCREENSHOT_WAIT_MS = 5_000L
        private const val MAX_CLASSES = 32

        @Volatile
        var connected: AgentAccessibilityService? = null
            private set

        fun component(context: Context) = ComponentName(context, AgentAccessibilityService::class.java)

        /** Whether the owner turned the service on in Settings (it may still be connecting). */
        fun turnedOn(context: Context): Boolean {
            val on = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = component(context)
            return on.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}

private class AndroidScreenNode(private val info: AccessibilityNodeInfo) : ScreenNode {
    override val password: Boolean get() = info.isPassword
    override val editable: Boolean get() = info.isEditable
    override val visible: Boolean get() = info.isVisibleToUser
    override val bounds: Bounds
        get() = Rect().also { info.getBoundsInScreen(it) }.let { Bounds(it.left, it.top, it.right, it.bottom) }

    override fun text(): String? = if (info.isPassword) null else info.text?.toString()
    override fun description(): String? = if (info.isPassword) null else info.contentDescription?.toString()
    override fun children(): List<ScreenNode> = (0 until info.childCount).mapNotNull { info.getChild(it)?.let(::AndroidScreenNode) }

    override fun setText(text: String): Boolean {
        if (info.isPassword || !info.isEditable) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return info.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}

/** [ScreenPort] over the connected [AgentAccessibilityService]; everything fails safe while it is off. */
class AndroidScreenPort(private val context: Context) : ScreenPort {
    private val service get() = AgentAccessibilityService.connected

    override fun enabled() = service != null
    override fun windows() = service?.windowList()
    override fun systemWindowActive() = service?.systemWindowActive() ?: true

    override fun settle() {
        val until = System.currentTimeMillis() + SETTLE_MS
        while (windows().orEmpty().any { it.pkg == context.packageName } && System.currentTimeMillis() < until) Thread.sleep(100)
    }

    override fun root(): ScreenNode? = service?.frontRoot()?.let(::AndroidScreenNode)

    override fun tap(x: Int, y: Int): Boolean =
        service?.gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, TAP_MS) ?: false

    override fun scroll(direction: ScrollDirection): Boolean {
        val s = service ?: return false
        val m = s.resources.displayMetrics
        val (w, h) = m.widthPixels.toFloat() to m.heightPixels.toFloat()
        // A finger moves against the scroll: scrolling down drags the content up.
        val (from, to) = when (direction) {
            ScrollDirection.DOWN -> (w / 2 to h * 0.7f) to (w / 2 to h * 0.3f)
            ScrollDirection.UP -> (w / 2 to h * 0.3f) to (w / 2 to h * 0.7f)
            ScrollDirection.RIGHT -> (w * 0.8f to h / 2) to (w * 0.2f to h / 2)
            ScrollDirection.LEFT -> (w * 0.2f to h / 2) to (w * 0.8f to h / 2)
        }
        return s.gesture(Path().apply { moveTo(from.first, from.second); lineTo(to.first, to.second) }, SWIPE_MS)
    }

    override fun back() = service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false
    override fun home() = service?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME) ?: false
    override fun capture(maxSide: Int): Capture = service?.screenshot(maxSide) ?: Capture.Failed(ScreenTools.ACCESSIBILITY_OFF)

    private companion object {
        /** How long an approved action waits for the agent's own card to leave the screen. */
        const val SETTLE_MS = 2_000L
        const val TAP_MS = 50L
        const val SWIPE_MS = 300L
    }
}

/** Opens apps by their launch intent, from the accessibility service while it is connected. */
class AndroidAppLauncher(private val context: Context) : AppLauncher {
    override fun launch(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        // An app with a connected accessibility service may start activities from the background.
        val from: Context = AgentAccessibilityService.connected ?: context
        from.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }

    override fun label(packageName: String): String = try {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        ""
    }
}
