package org.aevora.agent.link

/*
 * The seams between the link logic and Android, so pairing, heartbeats, requests and the kill
 * switch run in plain JVM unit tests: a clock, key-value storage, a WebSocket, a scheduler and
 * the device status readings.
 */

/** Whole Unix seconds. */
fun interface Clock {
    fun now(): Long

    companion object {
        val SYSTEM = Clock { System.currentTimeMillis() / 1000 }
    }
}

/** Small persistent key-value storage (DataStore on the device). Writes are durable on return. */
interface KeyValueStore {
    fun getString(key: String): String?
    fun getLong(key: String): Long?
    fun getBoolean(key: String): Boolean?
    fun putString(key: String, value: String)
    fun putLong(key: String, value: Long)
    fun putBoolean(key: String, value: Boolean)
    fun remove(keys: Collection<String>)
}

/**
 * Events of one WebSocket connection; [onOpen] hands over the socket to send on, and [onClosed]
 * is called once, for a close or a failure.
 */
interface SocketListener {
    fun onOpen(socket: LinkSocket)
    fun onMessage(text: String)
    fun onClosed(reason: String)
}

interface LinkSocket {
    /** Queues [text]; false if the socket is already closing. */
    fun send(text: String): Boolean

    /** Blocks at most [timeoutMs] until everything queued has been written; true if it was. */
    fun awaitWritten(timeoutMs: Long): Boolean
    fun close()
}

fun interface SocketFactory {
    fun open(url: String, listener: SocketListener): LinkSocket
}

fun interface Cancellable {
    fun cancel()
}

/** Runs tasks later; the link never blocks a thread to wait. */
fun interface Scheduler {
    fun schedule(delayMs: Long, task: () -> Unit): Cancellable
}

/** Which Ed25519 key the device signs with (shown in the app and in device_status). */
enum class KeyPath(val id: String, val label: String) {
    HARDWARE("hardware", "Hardware key"),
    WRAPPED("wrapped", "Wrapped key"),
}

/** Live readings for the heartbeat and the device_status tool. */
interface DeviceStatusSource {
    /** Battery percent, or null if unknown. */
    fun battery(): Int?
    fun charging(): Boolean
    fun wifi(): Boolean
    fun tailnetReachable(): Boolean
}

/** One active notification as the listener sees it; [postedAt] is whole Unix seconds. */
data class DeviceNotification(
    val packageName: String,
    val appLabel: String,
    val postedAt: Long,
    val title: String,
    val text: String,
    val key: String,
)

/** [NOT_STARTED]: access is granted but the listener service is unbound (seen on HyperOS). */
enum class NotificationAccess { OFF, NOT_STARTED, ON }

/** The device's active notifications (a NotificationListenerService on the device). */
interface NotificationSource {
    /** Whether the owner turned on notification access, and whether the reader service is bound. */
    fun state(): NotificationAccess
    fun active(): List<DeviceNotification>
}

/** The device's screen lock, as approvals need it. */
interface DeviceLock {
    /** True only while the device is unlocked: no keyguard showing and no credential needed. */
    fun unlocked(): Boolean

    /** True when a PIN, pattern, password or biometric lock is set; without one nothing is approved. */
    fun secure(): Boolean
}

/** Edges of a node on screen, in screen pixels. */
data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Long get() = (right - left).toLong() * (bottom - top).toLong()

    fun contains(x: Int, y: Int) = x in left until right && y in top until bottom

    override fun toString() = "[$left,$top,$right,$bottom]"
}

/**
 * One node of the accessibility tree (an AccessibilityNodeInfo on the device). [text] and
 * [description] are never called on a [password] node.
 */
interface ScreenNode {
    val password: Boolean
    val editable: Boolean
    val visible: Boolean
    val bounds: Bounds
    fun text(): String?
    fun description(): String?
    fun children(): List<ScreenNode>
    /** ACTION_SET_TEXT; false if the field refused it. */
    fun setText(text: String): Boolean
}

/** A window's kind, from AccessibilityWindowInfo's type. */
enum class WindowKind(val label: String) {
    APPLICATION("app window"),
    SYSTEM("system window"),
    INPUT_METHOD("keyboard window"),
    /** Drawn by an accessibility service (another one's lock screen, a screen reader's highlight). */
    ACCESSIBILITY_OVERLAY("accessibility overlay"),
    OTHER("other window"),
}

/**
 * One window of the accessibility window list, top first. [pkg] is its root node's package and
 * [cls] the class the window's last state change named (an activity or dialog), both "" when
 * unknown; the port reads [pkg] for the active, focused and app windows, [cls] for the active and
 * focused ones only. [bounds] is where it is on the screen, null when unknown.
 */
data class ScreenWindow(
    val id: Int,
    val kind: WindowKind,
    val active: Boolean,
    val focused: Boolean,
    val pkg: String = "",
    val cls: String = "",
    val bounds: Bounds? = null,
)

enum class ScrollDirection(val id: String) {
    UP("up"), DOWN("down"), LEFT("left"), RIGHT("right");

    companion object {
        fun fromId(id: String): ScrollDirection? = entries.firstOrNull { it.id == id }
    }
}

/** The agent's accessibility service, as the screen tools use it. */
interface ScreenPort {
    /** True while the agent's accessibility service is on and connected. */
    fun enabled(): Boolean
    /**
     * The windows on screen now (getWindows, with flagRetrieveInteractiveWindows), or null when
     * they cannot be read. The app in front is picked from this list alone ([Front.of]).
     */
    fun windows(): List<ScreenWindow>?
    /** Milliseconds on a clock that only moves forward (SystemClock.uptimeMillis on the device). */
    fun uptimeMs(): Long
    /** Blocks the calling worker thread for [ms]; the wait after an approval card closes polls with it. */
    fun pause(ms: Long)
    /**
     * True while the active or focused window is a system window (AccessibilityWindowInfo.TYPE_SYSTEM:
     * a SystemUI dialog such as the screen-capture consent or a USB prompt, or the shade). True as
     * well when the windows cannot be read, so acting fails safe.
     */
    fun systemWindowActive(): Boolean
    /** The tree of the window [Front.of] picks from [windows], or null. */
    fun root(): ScreenNode?
    fun tap(x: Int, y: Int): Boolean
    fun scroll(direction: ScrollDirection): Boolean
    fun back(): Boolean
    fun home(): Boolean
    /** A screenshot of the default display as JPEG, scaled to at most [maxSide] px on its long side. */
    fun capture(maxSide: Int): Capture
}

/** What [ScreenPort.capture] produced. */
sealed interface Capture {
    class Jpeg(val bytes: ByteArray, val width: Int, val height: Int) : Capture
    /** [reason] is the agent's own words, for the result. */
    class Failed(val reason: String) : Capture
}

/** Starts apps by their launch intent. */
interface AppLauncher {
    /** False when [packageName] has no launch intent visible to the agent. */
    fun launch(packageName: String): Boolean
    /** The app's display name, or "" when unknown; Guardian's heuristic also matches names. */
    fun label(packageName: String): String
}

/** One entry of the Aevora Share folder; [modified] is whole Unix seconds (0 when unknown). */
data class ShareEntry(val name: String, val folder: Boolean, val size: Long, val modified: Long)

/**
 * The Aevora Share folder the owner chose (a Storage Access Framework tree on the device). Every
 * [path] is a list of plain names under the folder, already checked by [SharePath]; the empty
 * list is the folder itself.
 */
interface ShareFolder {
    /** False until the owner chose the folder, and again if Android no longer grants it. */
    fun chosen(): Boolean
    /** What is at [path], or null when nothing is. */
    fun stat(path: List<String>): ShareEntry?
    /** The entries of the folder at [path]; empty when it is not a folder. */
    fun list(path: List<String>): List<ShareEntry>
    /** The file at [path], at most [maxBytes] + 1 bytes of it; null when it is not a file. */
    fun read(path: List<String>, maxBytes: Int): ByteArray?
    /**
     * Writes [bytes] to the file at [path], creating missing parent folders. Replaces an existing
     * file only when [replace]; false when it could not write.
     */
    fun write(path: List<String>, bytes: ByteArray, replace: Boolean): Boolean
    /** Deletes the file at [path]; false when there is no such file or it could not. */
    fun delete(path: List<String>): Boolean
}
