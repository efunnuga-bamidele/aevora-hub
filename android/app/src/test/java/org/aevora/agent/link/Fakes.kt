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

    override fun send(text: String): Boolean {
        if (closed) return false
        sent += text
        return true
    }

    override fun close() {
        closed = true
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

class FakeLock(var unlocked: Boolean = true) : DeviceLock {
    override fun unlocked() = unlocked
}

class FakeNotifications(
    var granted: Boolean = true,
    val items: MutableList<DeviceNotification> = mutableListOf(),
) : NotificationSource {
    /** Counts executions of list_notifications. */
    var reads = 0

    override fun accessGranted() = granted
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
