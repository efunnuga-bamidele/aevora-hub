package org.aevora.agent.link

/**
 * Holds the one [HubLink] of one service lifetime. Once [close] has run, [open] never makes or
 * starts a link, and a [close] that arrives while [open] is still starting the link waits for it
 * and then stops it, so a Stop or kill during start-up never leaves a link open.
 */
class LinkSlot(private val make: () -> HubLink) {
    private var link: HubLink? = null
    private var closed = false

    /** Makes and starts the link; false if this slot is closed or the link refused to start. */
    @Synchronized
    fun open(): Boolean {
        if (closed) return false
        link?.let { return it.state != LinkState.STOPPED }
        val next = make()
        link = next
        return next.start()
    }

    /** The link, while open (Bring back sends its reply on it). */
    @Synchronized
    fun current(): HubLink? = link

    @Synchronized
    fun close() {
        closed = true
        link?.stop()
        link = null
    }
}
