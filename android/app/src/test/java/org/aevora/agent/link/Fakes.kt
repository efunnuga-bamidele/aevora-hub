package org.aevora.agent.link

import kotlinx.serialization.json.JsonObject
import org.aevora.agent.core.Envelope

class MemoryKv : KeyValueStore {
    val values = HashMap<String, Any>()
    override fun getString(key: String) = values[key] as String?
    override fun getLong(key: String) = values[key] as Long?
    override fun getBoolean(key: String) = values[key] as Boolean?
    override fun putString(key: String, value: String) { values[key] = value }
    override fun putLong(key: String, value: Long) { values[key] = value }
    override fun putBoolean(key: String, value: Boolean) { values[key] = value }
    override fun remove(keys: Collection<String>) { keys.forEach { values.remove(it) } }
}

class FakeClock(var now: Long = 1_765_152_000L) : Clock {
    override fun now() = now
}

/** Runs scheduled tasks only when the test advances time. */
class ManualScheduler : Scheduler {
    private class Task(val at: Long, val run: () -> Unit, var cancelled: Boolean = false)

    var nowMs = 0L
        private set
    private val tasks = mutableListOf<Task>()
    val delays = mutableListOf<Long>()

    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        delays += delayMs
        val t = Task(nowMs + delayMs, task)
        tasks += t
        return Cancellable { t.cancelled = true }
    }

    val pending: Int get() = tasks.count { !it.cancelled }

    fun advance(ms: Long) {
        val until = nowMs + ms
        while (true) {
            val next = tasks.filter { !it.cancelled && it.at <= until }.minByOrNull { it.at } ?: break
            tasks.remove(next)
            nowMs = next.at
            next.run()
        }
        nowMs = until
    }
}

/** A socket whose other end is the test. */
class FakeSocket(val url: String, val listener: SocketListener) : LinkSocket {
    val sent = mutableListOf<String>()
    var closed = false

    /** Writes never finish: [awaitWritten] sleeps its whole timeout and returns false. */
    var stalled = false

    /** "send", "await" and "close", in the order they happened. */
    val events = mutableListOf<String>()

    override fun send(text: String): Boolean {
        if (closed) return false
        sent += text
        events += "send"
        return true
    }

    override fun awaitWritten(timeoutMs: Long): Boolean {
        events += "await"
        if (!stalled) return true
        Thread.sleep(timeoutMs)
        return false
    }

    override fun close() {
        closed = true
        events += "close"
    }

    fun frames(): List<Envelope> = sent.map { Envelope.parse(it) }

    fun open() = listener.onOpen(this)

    fun receive(env: Envelope) = listener.onMessage(env.encode())

    fun drop(reason: String = "network lost") {
        closed = true
        listener.onClosed(reason)
    }
}

class FakeSockets(private val autoOpen: Boolean = true, private val onOpen: (FakeSocket) -> Unit = {}) : SocketFactory {
    val opened = mutableListOf<FakeSocket>()

    override fun open(url: String, listener: SocketListener): LinkSocket {
        val s = FakeSocket(url, listener)
        opened += s
        if (autoOpen) {
            s.open()
            onOpen(s)
        }
        return s
    }

    val last: FakeSocket get() = opened.last()
}

class FakeStatus(var batteryLevel: Int? = 81) : DeviceStatusSource {
    /** Only device_status reads charging, so this counts executions of the tool. */
    var statusReads = 0

    override fun battery() = batteryLevel
    override fun charging(): Boolean {
        statusReads++
        return true
    }
    override fun wifi() = true
    override fun tailnetReachable() = false
}

fun JsonObject.str(name: String): String = (this[name] as kotlinx.serialization.json.JsonPrimitive).content

/** HMAC-SHA256 under a random software key (the Keystore holds it on the device). */
class SoftGrantKey : org.aevora.agent.guardian.GrantKey {
    private val key = javax.crypto.spec.SecretKeySpec(ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }, "HmacSHA256")

    override fun mac(data: ByteArray): ByteArray =
        javax.crypto.Mac.getInstance("HmacSHA256").run {
            init(key)
            doFinal(data)
        }
}

class FakeLock(var unlocked: Boolean = true, var secure: Boolean = true) : DeviceLock {
    override fun unlocked() = unlocked
    override fun secure() = secure
}

class FakeNotifications(
    var granted: Boolean = true,
    var started: Boolean = true,
    val items: MutableList<DeviceNotification> = mutableListOf(),
) : NotificationSource {
    /** Counts executions of list_notifications. */
    var reads = 0

    override fun state() = when {
        !granted -> NotificationAccess.OFF
        !started -> NotificationAccess.NOT_STARTED
        else -> NotificationAccess.ON
    }
    override fun active(): List<DeviceNotification> {
        reads++
        return items.toList()
    }
}

class MemoryAudit : org.aevora.agent.guardian.AuditLog {
    val rows = mutableListOf<org.aevora.agent.guardian.AuditRow>()
    override fun append(row: org.aevora.agent.guardian.AuditRow) {
        rows += row
    }
}

/** A node of a fake accessibility tree; counts every read of its text. */
class FakeNode(
    private val label: String? = null,
    private val desc: String? = null,
    override val bounds: Bounds = Bounds(0, 0, 100, 50),
    override val password: Boolean = false,
    override val editable: Boolean = false,
    override val visible: Boolean = true,
    val kids: MutableList<FakeNode> = mutableListOf(),
) : ScreenNode {
    var textReads = 0
    val typed = mutableListOf<String>()

    override fun text(): String? {
        textReads++
        return label
    }

    override fun description(): String? {
        textReads++
        return desc
    }

    override fun children(): List<ScreenNode> = kids
    override fun setText(text: String): Boolean {
        typed += text
        return true
    }
}

class FakeScreen(
    var on: Boolean = true,
    var front: String = "org.example.chat",
    var tree: FakeNode? = null,
) : ScreenPort {
    /** Every action that reached the screen, e.g. "tap 50,25", "back". */
    val acts = mutableListOf<String>()
    /** Virtual time in ms: [pause] moves it on and never really sleeps. */
    var now = 0L
    var pauses = 0
    /** Runs inside [pause], i.e. while the screen tools wait for the screen to settle after a card. */
    var onPause: () -> Unit = {}
    /** Runs inside [capture], i.e. while the screenshot is being taken. */
    var onCapture: () -> Unit = {}
    var shot: Capture = Capture.Png(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()), 576, 1280)
    var captures = 0

    /** A system window (TYPE_SYSTEM) is the active one, e.g. the screen-capture consent. */
    var systemWindow = false

    /** The window list as the device reports it; null: one focused, active app window of [front]. */
    var windowList: List<ScreenWindow>? = null
    /** The window list cannot be read. */
    var unreadable = false

    override fun enabled() = on
    override fun windows(): List<ScreenWindow>? =
        if (unreadable) null else windowList ?: listOf(ScreenWindow(1, WindowKind.APPLICATION, active = true, focused = true, pkg = front))
    override fun systemWindowActive() = systemWindow
    override fun uptimeMs() = now
    override fun pause(ms: Long) {
        now += ms
        pauses++
        onPause()
    }

    /**
     * The window list goes through [steps] one per [pause] (null: the default list of [front]), then
     * stays on the last one.
     */
    fun steps(vararg steps: List<ScreenWindow>?) {
        var i = 0
        windowList = steps[0]
        onPause = { if (i < steps.lastIndex) windowList = steps[++i] }
    }

    /**
     * The agent's approval card is still focused; at the first [pause] it has gone (the default list
     * of [front]) and [then] runs, i.e. as the card closed and before the re-check.
     */
    fun cardClosing(then: () -> Unit) {
        windowList = listOf(ScreenWindow(9, WindowKind.APPLICATION, active = true, focused = true, pkg = "org.aevora.agent", cls = "org.aevora.agent.ui.ApprovalActivity"))
        onPause = {
            windowList = null
            onPause = {}
            then()
        }
    }
    override fun root(): ScreenNode? = tree
    override fun tap(x: Int, y: Int) = acts.add("tap $x,$y")
    override fun scroll(direction: ScrollDirection) = acts.add("scroll ${direction.id}")
    override fun back() = acts.add("back")
    override fun home() = acts.add("home")
    override fun capture(maxSide: Int): Capture {
        captures++
        onCapture()
        return shot
    }
}

/** An Aevora Share folder in memory; [touched] records every path that reached it. */
class MemoryShare(var chosen: Boolean = true) : ShareFolder {
    val files = linkedMapOf<String, ByteArray>()
    val folders = mutableSetOf<String>()
    val touched = mutableListOf<List<String>>()

    private fun key(path: List<String>): String {
        touched += path
        return path.joinToString("/")
    }

    override fun chosen() = chosen

    override fun stat(path: List<String>): ShareEntry? {
        val k = key(path)
        return when {
            path.isEmpty() || k in folders -> ShareEntry(path.lastOrNull().orEmpty(), true, 0, 0)
            k in files -> ShareEntry(path.last(), false, files.getValue(k).size.toLong(), 1_765_000_000L)
            else -> null
        }
    }

    override fun list(path: List<String>): List<ShareEntry> {
        val k = key(path)
        val prefix = if (k.isEmpty()) "" else "$k/"
        fun direct(name: String) = name.startsWith(prefix) && '/' !in name.removePrefix(prefix)
        return folders.filter(::direct).map { ShareEntry(it.removePrefix(prefix), true, 0, 0) } +
            files.filterKeys(::direct).map { (n, b) -> ShareEntry(n.removePrefix(prefix), false, b.size.toLong(), 1_765_000_000L) }
    }

    override fun read(path: List<String>, maxBytes: Int): ByteArray? =
        files[key(path)]?.let { it.copyOf(minOf(it.size, maxBytes + 1)) }

    override fun write(path: List<String>, bytes: ByteArray, replace: Boolean): Boolean {
        val k = key(path)
        if (k in folders || (k in files && !replace)) return false
        for (i in 1 until path.size) folders += path.take(i).joinToString("/")
        files[k] = bytes
        return true
    }

    override fun delete(path: List<String>): Boolean = files.remove(key(path)) != null
}

class FakeLauncher(val labels: Map<String, String> = emptyMap()) : AppLauncher {
    val launched = mutableListOf<String>()
    override fun launch(packageName: String) = launched.add(packageName)
    override fun label(packageName: String) = labels[packageName].orEmpty()
}
