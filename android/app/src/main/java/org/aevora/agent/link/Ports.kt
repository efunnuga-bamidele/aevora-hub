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

/** The device's active notifications (a NotificationListenerService on the device). */
interface NotificationSource {
    /** False until the owner turns on notification access for the agent. */
    fun accessGranted(): Boolean
    fun active(): List<DeviceNotification>
}

/** True only while the device is unlocked: no keyguard showing and no credential needed. */
fun interface DeviceLock {
    fun unlocked(): Boolean
}
