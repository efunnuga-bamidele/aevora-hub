package org.aevora.agent.guardian

/** What the approval card screen shows, from the device's lock state. */
enum class CardMode {
    /** No secure screen lock: nothing can be approved, and the card is answered "no screen lock". */
    NO_LOCK,

    /** Locked, or the screen went off since the owner last unlocked: only [LockedCardView]. */
    LOCKED,

    /** Unlocked: the request's details, Approve and Deny. */
    OPEN;

    companion object {
        /** The card's words when there is no secure screen lock. */
        const val NO_LOCK_MESSAGE = "Set a screen lock (PIN, pattern or fingerprint) to approve requests"

        /**
         * [secure]: a PIN, pattern, password or biometric lock is set. [locked]: the keyguard is up
         * or a credential is needed. [screenOff]: the screen went off since the owner last unlocked.
         */
        fun of(secure: Boolean, locked: Boolean, screenOff: Boolean): CardMode = when {
            !secure -> NO_LOCK
            locked || screenOff -> LOCKED
            else -> OPEN
        }
    }
}

/**
 * Guards the card's Approve against a card swap (the Hub timing one card's expiry so another
 * takes its place under the owner's finger). Approve is live only [ARM_MS] after a card's details
 * appear, and a press approves only the request whose card was shown when the finger went down,
 * and only if that card is still the one shown when it lifts.
 */
class ApproveGate(private val nowMs: () -> Long) {
    private var shownId: String? = null
    private var shownAt = 0L
    private var pressedId: String? = null

    /** The request whose details are on screen now, or null for none; a change restarts the wait. */
    @Synchronized
    fun shown(id: String?) {
        if (id == shownId) return
        shownId = id
        shownAt = nowMs()
        pressedId = null
    }

    /** Milliseconds until Approve is live; 0 once it is. */
    @Synchronized
    fun waitMs(): Long = if (shownId == null) ARM_MS else maxOf(0L, ARM_MS - (nowMs() - shownAt))

    @Synchronized
    fun armed(): Boolean = shownId != null && waitMs() == 0L

    /** ACTION_DOWN on Approve; false (the press is ignored) while Approve is not live. */
    @Synchronized
    fun down(): Boolean {
        val live = armed()
        pressedId = if (live) shownId else null // the card under the finger now
        return live
    }

    /**
     * ACTION_UP on Approve: the request id to approve, or null when the press did not start on a
     * live Approve or the card shown changed since it did.
     */
    @Synchronized
    fun up(): String? {
        val id = pressedId ?: return null
        pressedId = null
        return id.takeIf { it == shownId && armed() }
    }

    /** ACTION_CANCEL. */
    @Synchronized
    fun cancel() {
        pressedId = null
    }

    /**
     * A press Android flagged as obscured by another window (an OEM floating ball or edge handle):
     * it approves nothing, and the card says why ([OBSCURED_MESSAGE]). Deny is not affected.
     */
    @Synchronized
    fun obscured(): String {
        pressedId = null
        return OBSCURED_MESSAGE
    }

    companion object {
        /** How long Approve stays greyed out after a card's details appear. */
        const val ARM_MS = 1_500L

        const val OBSCURED_MESSAGE = "Something is covering this card. Close floating windows and try again."
    }
}
