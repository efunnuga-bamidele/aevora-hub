package org.aevora.agent.link

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.ActionResult
import org.aevora.agent.core.Envelope
import org.aevora.agent.core.EnvelopeType
import org.aevora.agent.core.HandoffReply
import org.aevora.agent.core.Heartbeat
import org.aevora.agent.core.ProtocolException
import org.aevora.agent.core.ReplayException
import org.aevora.agent.core.ReplayGuard
import org.aevora.agent.core.ReplayReason
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.core.SignedKind
import org.aevora.agent.core.Signer
import org.aevora.agent.core.Signing
import org.aevora.agent.guardian.AuditLog
import org.aevora.agent.guardian.AuditRow
import org.aevora.agent.guardian.Decision
import org.aevora.agent.guardian.Guardian

enum class LinkState { STOPPED, CONNECTING, CONNECTED, RECONNECTING }

/** A [Scheduler] on one background thread. */
class ExecutorScheduler(
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(),
) : Scheduler {
    override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
        val future = executor.schedule(Runnable { task() }, delayMs, TimeUnit.MILLISECONDS)
        return Cancellable { future.cancel(false) }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}

/**
 * The paired device's link to its Hub: one WebSocket, reconnected with [Backoff]; a signed
 * Heartbeat on connect and every [HEARTBEAT_MS]; each ActionRequest checked (Hub signature, this
 * device, ReplayGuard, Guardian) and answered with a device-signed ActionResult. Runs
 * `device_status`, `list_notifications`, the accessibility tools ([ScreenTools], whose app in
 * front is Guardian's foregroundApp) and the Aevora Share folder tools ([FilesTool]); `screenshot`
 * (nothing in it can be hidden), `delete_file` and `put_file` with overwrite=true always get a card,
 * whatever the preset. Right before any tool
 * runs, the app in front is checked again (a sensitive app or the agent itself refuses it). Guardian's `ask_first` goes to an on-device card
 * ([Approvals]) and is answered when the card is. `list_notifications` and the accessibility
 * tools answer "pick your banking apps first" until the owner has seen the banking-apps picklist. Every request that reaches Guardian gets one
 * generic [audit] row. The kill switch ([kill], or `store.kill` set elsewhere) closes everything,
 * voids cards and grants, and keeps it closed; an approved action still in flight checks it again
 * right before it acts and stops. A [stop] with the kill switch on and the link connected first
 * sends one last signed Heartbeat with kill=true and waits at most [KILL_REPORT_MS] for it to be
 * written, so the Hub learns of the kill at once.
 *
 * Every callback carries the connection generation it belongs to; [stop] bumps it, so a late
 * callback from a closed socket or a cancelled timer does nothing.
 *
 * Nothing a tool or its answer throws escapes: running a tool, and building, signing and sending
 * its ActionResult, are guarded; a failure is answered ERROR naming only the exception class
 * (signed scheme v2, so small), kept as the store's [AgentStore.lastError], and, if even that
 * cannot be signed, logged and dropped (the Hub times out).
 */
class HubLink(
    private val store: AgentStore,
    private val signer: Signer,
    private val keyPath: KeyPath,
    private val guardian: Guardian,
    private val sockets: SocketFactory,
    private val scheduler: Scheduler,
    private val clock: Clock,
    private val status: DeviceStatusSource,
    private val appVersion: String,
    private val approvals: Approvals,
    private val notifications: NotificationsTool,
    private val screen: ScreenTools,
    private val files: FilesTool,
    private val audit: AuditLog = AuditLog {},
    private val backoff: Backoff = Backoff(),
    private val log: (String) -> Unit = {},
    private val onState: (LinkState) -> Unit = {},
    private val handoff: ChatGptHandoff? = null,
) {
    private val replay = ReplayGuard(clock = clock::now).apply { linkStartedAt = store.linkStartedAt }
    private var running = false
    private var generation = 0
    private var socket: LinkSocket? = null
    private var heartbeatTimer: Cancellable? = null
    private var reconnectTimer: Cancellable? = null

    var state: LinkState = LinkState.STOPPED
        private set

    /** Connects unless the kill switch is on or the device is not paired; true if running. */
    @Synchronized
    fun start(): Boolean {
        if (store.kill) {
            log("kill switch is on: not starting")
            return false
        }
        if (store.pairing == null) return false
        if (running) return true
        running = true
        // A new link session: requests issued before it were either answered or are not ours to run.
        val startedAt = clock.now()
        store.linkStartedAt = startedAt
        replay.linkStartedAt = startedAt
        backoff.reset()
        connect()
        return running
    }

    /**
     * The kill switch: persist kill=true, report it to the Hub and close the socket ([stop]; this
     * can block the caller for up to [KILL_REPORT_MS], so the app goes through [KillSwitch]), void
     * everything pending and end a Full control grant.
     */
    @Synchronized
    fun kill() {
        store.kill = true
        stop()
        handoff?.endGrant()
    }

    /**
     * Bring back's Send to Claude: a device-signed HandoffReply on the current connection. False
     * (nothing sent) while not connected or the kill switch is on.
     */
    @Synchronized
    fun sendHandoffReply(handoffId: String, text: String): Boolean {
        val pairing = store.pairing ?: return false
        val open = socket?.takeIf { running && state == LinkState.CONNECTED && !store.kill } ?: return false
        val reply = HandoffReply(handoffId, pairing.deviceId, text, clock.now())
        val signed = try {
            Signing.sign(reply.toJson(), SignedKind.HandoffReply, signer)
        } catch (e: ProtocolException) {
            return false
        }
        return open.send(Envelope(EnvelopeType.HANDOFF_REPLY, signed).encode())
    }

    /**
     * Closes the socket and voids timers, in-flight callbacks, approval cards and grants. With the
     * kill switch on and the link connected, it first reports the kill ([reportKill]).
     */
    @Synchronized
    fun stop() {
        reportKill()
        running = false
        generation++
        heartbeatTimer?.cancel()
        reconnectTimer?.cancel()
        heartbeatTimer = null
        reconnectTimer = null
        socket?.close()
        socket = null
        setState(LinkState.STOPPED)
        approvals.voidAll()
    }

    /**
     * One last device-signed Heartbeat with kill=true (next seq, current issued_at) on the open
     * connection, given at most [KILL_REPORT_MS] to be written before the socket closes. Nothing
     * when the kill switch is off or the link is not connected.
     */
    private fun reportKill() {
        if (!store.kill || state != LinkState.CONNECTED) return
        val open = socket ?: return
        if (sendHeartbeat()) open.awaitWritten(KILL_REPORT_MS)
    }

    private fun setState(next: LinkState) {
        if (state != next) {
            state = next
            onState(next)
        }
    }

    private fun connect() {
        val pairing = store.pairing ?: return stop()
        if (store.kill) return stop()
        val gen = ++generation
        setState(if (state == LinkState.RECONNECTING) LinkState.RECONNECTING else LinkState.CONNECTING)
        val opened = sockets.open(pairing.hubUrl, Listener(gen))
        if (gen == generation && socket == null) socket = opened
    }

    private inner class Listener(private val gen: Int) : SocketListener {
        override fun onOpen(socket: LinkSocket) {
            synchronized(this@HubLink) { onOpenLocked(socket) }
        }

        private fun onOpenLocked(socket: LinkSocket) {
            if (gen != generation) return socket.close()
            this@HubLink.socket = socket
            backoff.reset()
            setState(LinkState.CONNECTED)
            sendHeartbeat()
            scheduleHeartbeat(gen)
        }

        override fun onMessage(text: String) {
            synchronized(this@HubLink) { onMessageLocked(text) }
        }

        private fun onMessageLocked(text: String) {
            if (gen != generation) return
            val env = try {
                Envelope.parse(text)
            } catch (e: ProtocolException) {
                return log("dropped frame: ${e.message}")
            }
            when (env.type) {
                EnvelopeType.ACTION_REQUEST -> try {
                    send(answer(env.msg))
                } catch (t: Throwable) {
                    log("could not answer an action request (${ToolOutcome.exceptionName(t)})")
                }
                EnvelopeType.ERROR -> log("hub error: ${env.msg["reason"]}")
                else -> log("ignored ${env.type.id} frame")
            }
        }

        override fun onClosed(reason: String) {
            synchronized(this@HubLink) { onClosedLocked(reason) }
        }

        private fun onClosedLocked(reason: String) {
            if (gen != generation) return
            heartbeatTimer?.cancel()
            socket = null
            log("connection closed: $reason")
            if (!running) return
            setState(LinkState.RECONNECTING)
            val delay = backoff.nextDelayMs()
            reconnectTimer = scheduler.schedule(delay) {
                synchronized(this@HubLink) { if (running && gen == generation) connect() }
            }
        }
    }

    private fun scheduleHeartbeat(gen: Int) {
        heartbeatTimer = scheduler.schedule(HEARTBEAT_MS) {
            synchronized(this@HubLink) {
                if (running && gen == generation) {
                    sendHeartbeat()
                    scheduleHeartbeat(gen)
                }
            }
        }
    }

    private fun preset(): String = store.preset?.takeIf { it in guardian.presetIds } ?: guardian.defaultPreset

    /** Sends a signed Heartbeat on the current connection; true if it was queued. */
    private fun sendHeartbeat(): Boolean {
        val pairing = store.pairing ?: return false
        val hb = Heartbeat(
            pairing.deviceId, clock.now(), store.nextSeq(), status.battery(), preset(), store.kill, appVersion,
        )
        return socket?.send(Envelope(EnvelopeType.HEARTBEAT, Signing.sign(hb.toJson(), SignedKind.Heartbeat, signer)).encode()) ?: false
    }

    /** The signed ActionResult for one ActionRequest, or null when it is dropped unanswered. */
    internal fun answer(msg: JsonObject): JsonObject? {
        val pairing = store.pairing ?: return null
        if (!Signing.verify(msg, SignedKind.ActionRequest, pairing.hubPubkey)) {
            log("dropped action request: hub signature does not verify")
            return null
        }
        val req = try {
            ActionRequest.fromJson(msg)
        } catch (e: ProtocolException) {
            log("dropped action request: ${e.message}")
            return null
        }
        if (req.device != pairing.deviceId) {
            log("dropped action request for another device")
            return null
        }
        return try {
            answerChecked(req, pairing)
        } catch (t: Throwable) {
            result(req, failure(req, t))
        }
    }

    /** [answer] for a request whose signature and device were checked. */
    private fun answerChecked(req: ActionRequest, pairing: HubPairing): JsonObject? {
        try {
            replay.accept(req)
        } catch (e: ReplayException) {
            return when (e.reason) {
                ReplayReason.REPLAYED -> null.also { log("dropped replayed action request ${req.id}") }
                ReplayReason.EXPIRED -> result(req, ResultStatus.EXPIRED, reason("expired"))
                else -> result(req, ResultStatus.BLOCKED, reason(e.reason.id))
            }
        }
        val category = guardian.tools[req.tool]
            ?: return result(req, ResultStatus.BLOCKED, reason("unknown tool"))
        if (category != req.category) return result(req, ResultStatus.BLOCKED, reason("category does not match the tool"))
        val foreground = screen.foreground()
        val decided = guardian.decide(category, preset(), foreground, floorArgs(req), req.tool)
        val decision = if (decided == Decision.ALLOW && alwaysAsk(req)) Decision.ASK_FIRST else decided
        if (decision == Decision.BLOCK) return finish(req, decision, ToolOutcome.reason(ResultStatus.BLOCKED, "blocked by the device guardian"))
        val onHandoff = handoff != null && req.tool in ChatGptHandoff.TOOLS
        if (req.tool !in RUNNABLE && !onHandoff) return finish(req, decision, ToolOutcome.reason(ResultStatus.BLOCKED, "not available yet"))
        gate(req)?.let { return finish(req, decision, it) }
        val halted = { store.kill }
        val onScreen = req.tool in ScreenTools.TOOLS
        val onShare = req.tool in FilesTool.TOOLS
        val aim = if (onScreen) screen.aim(req) else ScreenTools.Aim(null, null)
        aim.refused?.let { return finish(req, decision, it) }
        if (onShare) files.check(req)?.let { return finish(req, decision, it) }
        if (onHandoff) handoff!!.check(req)?.let { return finish(req, decision, it) }
        // The action runs only while the app decided on here is still in front, aimed as the card
        // showed; every tool checks the kill switch again right before it acts. A screen tool's
        // checks run again inside screen.run, once the screen has settled after the card.
        fun runChecked(r: ActionRequest): ToolOutcome =
            gate(r, screenCheck = false) ?: if (onScreen) {
                screen.run(r, foreground, aim.target, halted)
            } else if (onHandoff) {
                // Acts in ChatGPT, not on the app in front: refused only while a sensitive app is in front.
                screen.checkSensitiveFront(r.category) ?: handoff!!.run(r, pairing.deviceId, signer, halted)
            } else {
                screen.checkFront(r.category) ?: when {
                    onShare -> files.run(r, halted) // checks the folder, path and file again
                    halted() -> ToolOutcome.stopped()
                    else -> runTool(r)
                }
            }
        val run = { r: ActionRequest -> guarded(r) { runChecked(r) } }
        val detail = when {
            onScreen -> screen.cardDetail(req.tool, foreground, aim.target)
            onShare -> files.cardDetail(req)
            onHandoff -> handoff!!.cardDetail(req)
            else -> null
        }
        val action = if (onScreen) screen.cardAction(req.tool, foreground) else null
        return when {
            decision == Decision.ALLOW -> finish(req, decision, run(req))
            approvals.submit(req, run, detail, action) { outcome -> replyLater(req, outcome) } -> null
            halted() -> finish(req, decision, ToolOutcome.stopped())
            else -> finish(req, decision, ToolOutcome.reason(ResultStatus.DENIED, Approvals.BUSY))
        }
    }

    /** `screenshot`, `delete_file`, and `put_file` replacing a file, get a card whatever the preset. */
    private fun alwaysAsk(req: ActionRequest): Boolean =
        req.tool in ALWAYS_ASK || (req.tool == FilesTool.PUT_FILE && (req.args["overwrite"] as? JsonPrimitive)?.booleanOrNull == true)

    /**
     * The args Guardian's secret-text floor reads: all of them, except `put_file`'s file bytes,
     * which are base64 and not text (long base64 often looks like an IBAN). Its path is still read.
     */
    private fun floorArgs(req: ActionRequest): JsonObject =
        if (req.tool == FilesTool.PUT_FILE) JsonObject(req.args - "base64") else req.args

    /**
     * Refusals that come before any card, checked again at execution: the kill switch on, the
     * picklist not yet seen, accessibility off, a sensitive app in front. At execution
     * ([screenCheck] false) the screen checks are left to ScreenTools.run, which runs them once the
     * screen has settled after the card.
     */
    private fun gate(req: ActionRequest, screenCheck: Boolean = true): ToolOutcome? {
        if (store.kill) return ToolOutcome.stopped()
        if (req.tool in PICKLIST_FIRST && !store.picklistSeen) return ToolOutcome.reason(ResultStatus.ERROR, PICKLIST_NOT_SEEN)
        return if (screenCheck && req.tool in ScreenTools.TOOLS) screen.check(req.tool) else null
    }

    /**
     * Sends the answer to a card on the current connection, if there is one. If building or
     * sending it throws, a small ERROR goes instead; if that throws too, it is logged and dropped.
     */
    private fun replyLater(req: ActionRequest, outcome: ToolOutcome): Unit = synchronized(this) {
        try {
            send(finish(req, Decision.ASK_FIRST, outcome))
        } catch (t: Throwable) {
            try {
                send(result(req, failure(req, t)))
            } catch (again: Throwable) {
                log("dropped the answer to ${req.id} (${ToolOutcome.exceptionName(again)})")
            }
        }
    }

    private fun send(result: JsonObject?) {
        if (result != null) socket?.send(Envelope(EnvelopeType.ACTION_RESULT, result).encode())
    }

    /** [block]'s outcome, or, if it throws, the [failure] answer. */
    private inline fun guarded(req: ActionRequest, block: () -> ToolOutcome): ToolOutcome =
        try {
            block()
        } catch (t: Throwable) {
            failure(req, t)
        }

    /**
     * [req] failed with [t]: logs and keeps it as the last error (time, tool, exception class only)
     * and gives the ERROR to answer with.
     */
    private fun failure(req: ActionRequest, t: Throwable): ToolOutcome {
        val name = ToolOutcome.exceptionName(t)
        log("${req.tool} ${req.id} failed (${name})")
        try {
            store.lastError = LastError(clock.now(), req.tool, name)
        } catch (ignored: Throwable) {
            log("could not keep the last error")
        }
        return ToolOutcome.failed(t)
    }

    private fun runTool(req: ActionRequest): ToolOutcome = when (req.tool) {
        DEVICE_STATUS -> ToolOutcome(ResultStatus.DONE, deviceStatus())
        NotificationsTool.TOOL -> notifications.run()
        else -> ToolOutcome.reason(ResultStatus.BLOCKED, "not available yet")
    }

    /**
     * Signs [req]'s ActionResult and audits what is sent (never its args or the result body); null
     * when not even an ERROR could be signed.
     */
    private fun finish(req: ActionRequest, decision: Decision, outcome: ToolOutcome): JsonObject? {
        val (sent, signed) = signed(req, outcome)
        val why = (sent.body as? JsonObject)?.get("reason")?.let { (it as? JsonPrimitive)?.content }
        val text = if (sent.status == ResultStatus.DONE || why == null) sent.status.id else "${sent.status.id}: $why"
        audit.append(AuditRow(clock.now(), req.id, req.tool, req.category, decision.id, text))
        return signed
    }

    private fun deviceStatus(): JsonObject = JsonObject(
        mapOf(
            "battery" to (status.battery()?.let { JsonPrimitive(it) } ?: JsonNull),
            "charging" to JsonPrimitive(status.charging()),
            "wifi" to JsonPrimitive(status.wifi()),
            "tailnet_reachable" to JsonPrimitive(status.tailnetReachable()),
            "app_version" to JsonPrimitive(appVersion),
            "key_path" to JsonPrimitive(keyPath.id),
        ),
    )

    private fun reason(text: String) = JsonObject(mapOf("reason" to JsonPrimitive(text)))

    private fun result(req: ActionRequest, status: ResultStatus, body: JsonElement): JsonObject? =
        signed(req, ToolOutcome(status, body)).second

    private fun result(req: ActionRequest, outcome: ToolOutcome): JsonObject? = result(req, outcome.status, outcome.body)

    /**
     * [outcome] and its signed ActionResult; if building or signing it throws (the Keystore refuses
     * a signature, say), the [failure] ERROR and its signed result instead, or null with it when
     * even that cannot be signed.
     */
    private fun signed(req: ActionRequest, outcome: ToolOutcome): Pair<ToolOutcome, JsonObject?> =
        try {
            outcome to sign(req, outcome)
        } catch (t: Throwable) {
            val error = failure(req, t)
            error to try {
                sign(req, error)
            } catch (again: Throwable) {
                log("dropped the answer to ${req.id}: the error could not be signed (${ToolOutcome.exceptionName(again)})")
                null
            }
        }

    private fun sign(req: ActionRequest, outcome: ToolOutcome): JsonObject =
        Signing.sign(ActionResult(req.id, outcome.status, outcome.body, "android-${req.id}").toJson(), SignedKind.ActionResult, signer)

    companion object {
        const val HEARTBEAT_MS = 30_000L

        /** How long a kill waits for its kill=true Heartbeat to be written before closing. */
        const val KILL_REPORT_MS = 1_000L
        const val DEVICE_STATUS = "device_status"

        /** The tools this version can run; any other tool is refused before a card is shown. */
        val RUNNABLE = setOf(DEVICE_STATUS, NotificationsTool.TOOL) + ScreenTools.TOOLS + FilesTool.TOOLS

        /** Tools that get a card even where the preset would allow them (and `put_file` with overwrite=true); the hand-off tools always do. */
        val ALWAYS_ASK = setOf(ScreenTools.SCREENSHOT, FilesTool.DELETE_FILE) + ChatGptHandoff.TOOLS

        /** Tools that read or act on what the owner sees: refused until the banking-apps picklist was seen. */
        val PICKLIST_FIRST = setOf(NotificationsTool.TOOL) + ScreenTools.TOOLS
        const val PICKLIST_NOT_SEEN = "pick your banking apps first"
    }
}
