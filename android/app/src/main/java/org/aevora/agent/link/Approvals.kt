package org.aevora.agent.link

import java.util.concurrent.Executor
import org.aevora.agent.core.ActionRequest
import org.aevora.agent.core.ResultStatus
import org.aevora.agent.guardian.ApprovalCard
import org.aevora.agent.guardian.Grant
import org.aevora.agent.guardian.Grants
import org.aevora.agent.guardian.Guardian

/**
 * On-device approval cards for Guardian's `ask_first`. One card is shown at a time; up to
 * [MAX_QUEUED] more wait behind it and any further request is answered "busy". A card left
 * unanswered until its request expires (at most [MAX_WAIT_S]) is denied "no answer".
 *
 * Approve works only while [lock] says a screen lock is set and the device is unlocked. It mints a single-use grant bound
 * to the request id, tool and exact args, and the action runs only if that grant still matches at
 * execution time. [voidAll] (the kill switch, or the agent stopping) clears every card and grant.
 * While [halted] (the kill switch is on) no card is shown or approved and no granted action runs.
 *
 * Callbacks ([onChange], each request's run and reply) are made without holding this object's
 * lock, so they may call back into the link. [approve] runs on a worker thread of the card's
 * screen, so nothing a run or reply throws escapes it: a run that throws is answered ERROR naming
 * only the exception class, and a reply that throws is dropped (the Hub times out).
 */
class Approvals(
    private val guardian: Guardian,
    private val grants: Grants,
    private val scheduler: Scheduler,
    private val clock: Clock,
    private val lock: DeviceLock,
    private val halted: () -> Boolean = { false },
) {
    private class Pending(
        val req: ActionRequest,
        val card: ApprovalCard,
        val run: (ActionRequest) -> ToolOutcome,
        val reply: (ToolOutcome) -> Unit,
    ) {
        var timer: Cancellable? = null
    }

    private var active: Pending? = null
    private val queue = ArrayDeque<Pending>()

    /** Called after the shown card changes; read [current] for the new one. */
    @Volatile
    var onChange: () -> Unit = {}

    /** The card on screen now, or null. */
    @Synchronized
    fun current(): ApprovalCard? = active?.card

    /**
     * Shows or queues a card for [req], with [detail] as an extra line and [action] as its title
     * (null: the tool's own); false when the queue is full (the caller answers "busy") or the
     * kill switch is on.
     */
    fun submit(
        req: ActionRequest,
        run: (ActionRequest) -> ToolOutcome,
        detail: String? = null,
        action: String? = null,
        reply: (ToolOutcome) -> Unit,
    ): Boolean {
        synchronized(this) {
            if (halted()) return false
            if (active != null && queue.size >= MAX_QUEUED) return false
            val now = clock.now()
            val deadline = minOf(req.expiresAt, now + MAX_WAIT_S)
            val pending = Pending(req, ApprovalCard.of(req, guardian, deadline, detail, action), run, reply)
            pending.timer = scheduler.schedule(maxOf(0L, deadline - now) * 1000) { timeout(pending) }
            if (active == null) active = pending else queue.addLast(pending)
        }
        onChange()
        return true
    }

    /**
     * The owner approved the card for [requestId] on the device. Refused (false, nothing runs)
     * unless it is the card on screen, the device is unlocked and the card has not run out of time.
     */
    fun approve(requestId: String): Boolean {
        val pending: Pending
        val grant: Grant
        synchronized(this) {
            pending = active?.takeIf { it.req.id == requestId } ?: return false
            if (halted() || !lock.secure() || !lock.unlocked()) return false
            val now = clock.now()
            if (now >= pending.card.deadline) return false // its timer answers "no answer"
            pending.timer?.cancel()
            active = queue.removeFirstOrNull()
            grant = grants.mint(pending.req.id, pending.req.tool, pending.req.args, minOf(pending.card.deadline, now + GRANT_S))
        }
        onChange()
        val outcome = try {
            runGranted(grant, pending.req, pending.run)
        } catch (t: Throwable) {
            ToolOutcome.failed(t)
        }
        try {
            pending.reply(outcome)
        } catch (t: Throwable) {
            // Nothing to answer with: the Hub times out. Never let it reach the worker thread.
        }
        return true
    }

    /**
     * The owner denied the card on screen ([reason] [DENIED_ON_DEVICE]), or the card refused it
     * because no screen lock is set ([NO_SCREEN_LOCK]). Works whether or not the device is locked.
     */
    fun deny(requestId: String, reason: String = DENIED_ON_DEVICE): Boolean {
        require(reason == DENIED_ON_DEVICE || reason == NO_SCREEN_LOCK) { "unknown reason: $reason" }
        val pending: Pending
        synchronized(this) {
            pending = active?.takeIf { it.req.id == requestId } ?: return false
            pending.timer?.cancel()
            active = queue.removeFirstOrNull()
        }
        onChange()
        pending.reply(ToolOutcome.reason(ResultStatus.DENIED, reason))
        return true
    }

    /**
     * The kill switch or the agent stopping: every card and every unused grant is void at once; the
     * voided cards are answered "stopped" on [replyOn] (the caller's thread unless given), since an
     * answer waits for the link's lock.
     */
    fun voidAll(replyOn: Executor = Executor { it.run() }) {
        val voided: List<Pending>
        synchronized(this) {
            voided = listOfNotNull(active) + queue
            active = null
            queue.clear()
            voided.forEach { it.timer?.cancel() }
            grants.voidAll()
        }
        if (voided.isEmpty()) return
        onChange()
        replyOn.execute { voided.forEach { it.reply(ToolOutcome.reason(ResultStatus.DENIED, STOPPED)) } }
    }

    /** Runs [req] only if [grant] is live and bound to exactly its id, tool and args, and the kill switch is off. */
    internal fun runGranted(grant: Grant, req: ActionRequest, run: (ActionRequest) -> ToolOutcome): ToolOutcome = when {
        !grants.consume(grant, req.id, req.tool, req.args) -> ToolOutcome.reason(ResultStatus.DENIED, GRANT_REFUSED)
        halted() -> ToolOutcome.stopped()
        else -> run(req)
    }

    private fun timeout(pending: Pending) {
        synchronized(this) {
            when {
                active === pending -> active = queue.removeFirstOrNull()
                queue.remove(pending) -> Unit
                else -> return // already answered
            }
        }
        onChange()
        pending.reply(ToolOutcome.reason(ResultStatus.DENIED, NO_ANSWER))
    }

    companion object {
        /** Requests waiting behind the card on screen. */
        const val MAX_QUEUED = 5
        /** The longest a card waits for an answer, in seconds. */
        const val MAX_WAIT_S = 120L
        /** How long a minted grant stays valid; it is used straight away. */
        const val GRANT_S = 30L

        const val NO_ANSWER = "no answer"
        const val BUSY = "busy"
        const val DENIED_ON_DEVICE = "denied on the device"
        const val NO_SCREEN_LOCK = "no screen lock"
        const val STOPPED = "the agent stopped"
        const val GRANT_REFUSED = "the approval does not match this action"
    }
}
