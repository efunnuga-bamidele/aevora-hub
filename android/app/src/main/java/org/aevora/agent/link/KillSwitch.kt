package org.aevora.agent.link

import java.util.concurrent.Executor

/**
 * The kill switch, quick on the thread that flips it (the tile, the notification's Stop, the app):
 * persist kill=true first (from then on no card is shown or approved, and an approved action in
 * flight checks it before it acts and stops), void every card and grant at once, end a Full
 * control grant ([endGrant]), then on [background] answer the voided cards and stop the link.
 * If the link is connected, stopping it first sends one device-signed Heartbeat with kill=true and
 * waits at most [HubLink.KILL_REPORT_MS] for it to be written before closing; if it is not, it just
 * stops, and it never reconnects while killed. Stopping the link and answering a card wait for the
 * link's lock, which an allowed action holds while it runs (for seconds, at worst), so neither is
 * done on the caller's thread.
 */
class KillSwitch(
    private val store: AgentStore,
    private val approvals: Approvals,
    private val background: Executor,
    private val endGrant: () -> Unit = {},
) {
    fun kill(slot: LinkSlot?) {
        store.kill = true
        approvals.voidAll(background)
        endGrant() // ends here at once; the Hub ends its copy on the kill=true Heartbeat sent below, if the link is open
        slot?.let { close(it) }
    }

    /** Stops [slot]'s link on [background], then runs [then] there (in order with any earlier close). */
    fun close(slot: LinkSlot, then: () -> Unit = {}) = background.execute {
        slot.close()
        then()
    }
}
