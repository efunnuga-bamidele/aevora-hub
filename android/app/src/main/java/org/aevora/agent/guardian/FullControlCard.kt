package org.aevora.agent.guardian

/** One line of the Full control card; [bold] lines are shown in bold. */
data class CardLine(val text: String, val bold: Boolean = false)

/**
 * What the Full control grant card (`fullcontrol_grant`, DESIGN section 12) shows, independent of
 * the UI. It replaces the ordinary card's body: the OpenAI Terms of Use [WARNING] in bold on every
 * render, then the requested scope in plain words. The daily auto-send limit stepper sits under
 * these lines; its value is the device's own setting ([DAILY_LIMIT_MIN] to [DAILY_LIMIT_MAX]) and
 * this card is the only place it can be changed. There is no "don't ask again".
 */
data class FullControlCard(val scope: String, val scopeText: String, val lines: List<CardLine>) {
    companion object {
        const val TOOL = "fullcontrol_grant"

        const val WARNING = "Full control conflicts with OpenAI's terms (no automatic or programmatic extraction " +
            "of output) and could put your ChatGPT account at risk."

        const val DAILY_LIMIT_DEFAULT = 10
        const val DAILY_LIMIT_MIN = 0
        const val DAILY_LIMIT_MAX = 100

        /** The longest grant the design allows, and the length of a per-task grant. */
        const val MAX_GRANT_S = 4 * 3600L

        private val SCOPE = Regex("^(task:[A-Za-z0-9_-]{1,64}|minutes:(15|60|120|240))$")

        /** The grant's length in seconds for a valid [scope], or null. */
        fun seconds(scope: String): Long? = when {
            !SCOPE.matches(scope) -> null
            scope.startsWith("task:") -> MAX_GRANT_S
            else -> minOf(scope.removePrefix("minutes:").toLong() * 60, MAX_GRANT_S)
        }

        /** "for this task" or "for N minutes"; null for a scope the protocol does not allow. */
        fun scopeText(scope: String): String? = when {
            !SCOPE.matches(scope) -> null
            scope.startsWith("task:") -> "for this task"
            else -> "for ${scope.removePrefix("minutes:")} minutes"
        }

        /** The stepper: one step from [value], kept within the allowed range. */
        fun step(value: Int, delta: Int): Int = (value + delta).coerceIn(DAILY_LIMIT_MIN, DAILY_LIMIT_MAX)

        /** The card for a valid [scope], or null. */
        fun of(scope: String): FullControlCard? {
            val text = scopeText(scope) ?: return null
            return FullControlCard(
                scope, text,
                listOf(
                    CardLine(WARNING, bold = true),
                    CardLine("Let Aevora type, press Send and read ChatGPT's replies $text."),
                    CardLine("At the daily limit below, the hand-off goes back to Ask me (you press Send)."),
                ),
            )
        }
    }
}
