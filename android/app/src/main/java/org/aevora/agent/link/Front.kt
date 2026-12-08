package org.aevora.agent.link

/**
 * The app in front, picked from the window list alone: the focused window, else the active one,
 * never an accessibility overlay (another service's lock screen or highlight). Nothing remembered
 * from earlier window changes decides it. [pkg] is "" when unknown (the list could not be read, no
 * window is focused or active, the picked window's root cannot be read, or an active window that is
 * not the picked one cannot be read); the screen tools refuse then.
 *
 * The active window can differ from the focused one (a screen reader's touch exploration, or the
 * system still holding on to a window that has left); [alsoActive] is then the active window's
 * package, which the sensitive-app and off-limits checks read as well. When the front is unknown
 * because that active window cannot be read, [alsoActive] is the focused window's package, so the
 * sensitive-app check still reads it. [seen] says what the device saw, for refusals about the app
 * in front: packages, class names and window kinds, never text, and never a package [hidden] rates
 * sensitive ("a protected app" instead).
 */
class Front(val pkg: String, val seen: String, val windowId: Int?, val alsoActive: String? = null) {
    companion object {
        /** [seen] is at most this long, so a refusal stays within the protocol's 200-character reason. */
        const val SEEN_MAX = 120

        /** What [seen] says in place of a window whose package [of]'s `hidden` rates sensitive. */
        const val PROTECTED = "a protected app"

        fun of(windows: List<ScreenWindow>?, hidden: (String) -> Boolean = { false }): Front {
            if (windows == null) return Front("", "window list unreadable", null)
            val listed = windows.filter { it.kind != WindowKind.ACCESSIBILITY_OVERLAY }
            val active = listed.firstOrNull { it.active }
            val picked = listed.firstOrNull { it.focused } ?: active
                ?: return Front("", cap("no focused or active window (${windows.size} listed)"), null)
            if (active != null && active.id != picked.id && active.pkg.isEmpty()) {
                // An active window that cannot be read could be anything, a banking app among them.
                return Front("", cap(describe(picked, hidden) + "; active: " + describe(active, hidden)), null, picked.pkg.ifEmpty { null })
            }
            val other = active?.takeIf { it.id != picked.id && it.pkg.isNotEmpty() && it.pkg != picked.pkg }
            val seen = cap(describe(picked, hidden) + (other?.let { "; active: ${describe(it, hidden)}" } ?: ""))
            return Front(picked.pkg, seen, picked.id, other?.pkg)
        }

        private fun describe(w: ScreenWindow, hidden: (String) -> Boolean): String = buildString {
            if (w.pkg.isNotEmpty() && hidden(w.pkg)) return PROTECTED
            append(if (w.pkg.isEmpty()) "unreadable" else if (NAME.matches(w.pkg)) w.pkg else "unnamed")
            if (NAME.matches(w.cls)) append('/').append(w.cls.substringAfterLast('.'))
            if (w.kind != WindowKind.APPLICATION) append(" (").append(w.kind.label).append(')')
        }

        private fun cap(text: String) = if (text.length <= SEEN_MAX) text else text.take(SEEN_MAX - 3) + "..."

        /** A package or class name; anything else (an app can name its own window events) is not shown. */
        private val NAME = Regex("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
    }
}
