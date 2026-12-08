package org.aevora.agent.ui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.Button as ViewButton
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.aevora.agent.AgentApplication
import org.aevora.agent.guardian.ApprovalCard
import org.aevora.agent.guardian.ApproveGate
import org.aevora.agent.guardian.ArgLine
import org.aevora.agent.guardian.CardMode
import org.aevora.agent.guardian.FullControlCard
import org.aevora.agent.guardian.LockedCardView
import org.aevora.agent.link.Approvals
import org.aevora.agent.link.Clock
import org.aevora.agent.ui.theme.AevoraTheme

/**
 * The approval card ([CardMode]). Over the lock screen, and from the moment the screen goes off,
 * it shows only [LockedCardView] (which device, unlock to view) with Unlock and Deny; the action,
 * target and args appear once the device is unlocked. Without a secure screen lock nothing can be
 * approved: the card says so and answers the request "no screen lock". The lock is checked on
 * resume, when the screen goes off and every quarter second; the agent checks again that a lock is
 * set and the device is unlocked before it mints the grant. Deny always works.
 *
 * Against tapjacking: other apps' overlay windows are hidden while the card is up, Approve drops
 * touches that pass through another window, and [ApproveGate] keeps Approve greyed out for 1.5 s
 * after any card's details appear and approves only the card that was shown when the finger went
 * down. The Full control grant card ([FullControlBody]) uses the same lock checks, Approve button
 * and gate; only its body differs.
 *
 * Once its card is answered, expired, cancelled or killed the card leaves for good, with its own
 * task ([close]), whether or not it is on screen, so no Aevora window stays behind; a notice left
 * unread when the owner moves away goes too.
 */
class ApprovalActivity : ComponentActivity() {
    private val app get() = application as AgentApplication
    private var message by mutableStateOf<String?>(null)
    /** Shown after the card left, e.g. why it was refused. */
    private var notice by mutableStateOf<String?>(null)
    private var secure by mutableStateOf(true)
    private var locked by mutableStateOf(true)
    private var screenOff by mutableStateOf(false)
    private val gate = ApproveGate { SystemClock.uptimeMillis() }
    /** One thread, in order: daily-limit writes, then approvals. */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    /** Runs while the activity exists, on screen or not (Compose stops recomposing once it is stopped). */
    private val scope = MainScope()

    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOff = true // hide the details now, before the keyguard comes up
                    gate.shown(null)
                }
                Intent.ACTION_USER_PRESENT -> {
                    screenOff = false
                    refreshLock()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.setHideOverlayWindows(true)
        refreshLock()
        registerReceiver(
            screenEvents,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            },
            RECEIVER_NOT_EXPORTED,
        )
        setContent {
            AevoraTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val card by app.approvalNotifier.card.collectAsState()
                    val shown = card
                    val shownNotice = notice
                    when {
                        shown != null -> CardScreen(shown)
                        shownNotice != null -> NoticeScreen(shownNotice)
                        else -> LaunchedEffect(Unit) { close() }
                    }
                }
            }
        }
        scope.launch { app.approvalNotifier.card.collect { if (it == null && notice == null) close() } }
    }

    override fun onStop() {
        super.onStop()
        if (app.approvalNotifier.card.value == null) close() // a notice the owner moved away from
    }

    override fun onResume() {
        super.onResume()
        refreshLock()
    }

    override fun onDestroy() {
        scope.cancel()
        worker.shutdown() // queued work still runs
        unregisterReceiver(screenEvents)
        super.onDestroy()
    }

    /** Finishes and removes the card's own task (taskAffinity ""), so nothing of it lingers. */
    private fun close() {
        if (!isFinishing) finishAndRemoveTask()
    }

    private fun refreshLock() {
        secure = getSystemService(KeyguardManager::class.java).isDeviceSecure
        locked = deviceLocked()
    }

    private fun mode() = CardMode.of(secure, locked, screenOff)

    private fun deviceLocked(): Boolean {
        val km = getSystemService(KeyguardManager::class.java)
        return km.isKeyguardLocked || km.isDeviceLocked
    }

    /** Asks Android for the unlock screen; the card shows its details once that succeeded. */
    private fun unlock() {
        message = null
        if (!deviceLocked()) { // only the screen went off; the owner is here
            screenOff = false
            return refreshLock()
        }
        getSystemService(KeyguardManager::class.java).requestDismissKeyguard(
            this,
            object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    screenOff = false
                    refreshLock()
                }
                override fun onDismissCancelled() {
                    message = "Unlock the device to view."
                }
                override fun onDismissError() {
                    message = "Unlock the device to view."
                }
            },
        )
    }

    /** Approves [requestId], the card [ApproveGate] says was under the owner's finger. */
    private fun approve(requestId: String) {
        message = null
        refreshLock()
        if (mode() != CardMode.OPEN) {
            message = "Unlock the device to approve."
            return
        }
        answer(on = worker) { app.approvals.approve(requestId) }
    }

    private fun deny(requestId: String) = answer { app.approvals.deny(requestId) }

    /** No secure screen lock: the card is refused and the owner told how to fix it. */
    private fun refuseNoLock(requestId: String) {
        notice = CardMode.NO_LOCK_MESSAGE
        Thread { app.approvals.deny(requestId, Approvals.NO_SCREEN_LOCK) }.start()
    }

    /**
     * Approve's touches: obscured ones never count, and say what is in the way (the button drops
     * fully obscured touches itself, see [onApproveFiltered]); see [ApproveGate] for the rest.
     */
    private fun onApproveTouch(event: MotionEvent) {
        val obscured = (event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED)) != 0
        val open = mode() == CardMode.OPEN
        gate.shown(app.approvalNotifier.card.value?.requestId?.takeIf { open })
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (obscured) message = gate.obscured() else gate.down()
            MotionEvent.ACTION_UP -> if (obscured) message = gate.obscured() else gate.up()?.let { approve(it) }
            MotionEvent.ACTION_CANCEL -> gate.cancel()
        }
    }

    /** A touch the button dropped for being obscured (filterTouchesWhenObscured): nothing is approved. */
    private fun onApproveFiltered(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) message = gate.obscured()
    }

    /**
     * Answers off the main thread (the action may run straight after an approval). Approvals run
     * on [worker], after any daily-limit change the owner made on a Full control card.
     */
    private fun answer(on: Executor = Executor { Thread(it).start() }, block: () -> Boolean) {
        on.execute {
            if (!block()) runOnUiThread { message = "Not approved: unlock the device and try again, or the card has expired." }
        }
    }

    @Composable
    private fun CardScreen(card: ApprovalCard) {
        var now by remember { mutableLongStateOf(Clock.SYSTEM.now()) }
        val mode = mode()
        gate.shown(card.requestId.takeIf { mode == CardMode.OPEN }) // a new card or newly shown details restart the wait
        var waitMs by remember(card.requestId, mode) { mutableLongStateOf(gate.waitMs()) }
        LaunchedEffect(card.requestId, mode) { if (mode != CardMode.NO_LOCK) notice = null }
        LaunchedEffect(card.requestId) {
            while (true) {
                now = Clock.SYSTEM.now()
                refreshLock()
                waitMs = gate.waitMs()
                delay(250)
            }
        }
        when (mode) {
            CardMode.NO_LOCK -> {
                LaunchedEffect(card.requestId) { refuseNoLock(card.requestId) }
                return NoticeScreen(CardMode.NO_LOCK_MESSAGE)
            }
            CardMode.LOCKED -> return LockedScreen(card.locked(Build.MODEL), now)
            CardMode.OPEN -> Unit
        }
        val fullControl = card.fullControl
        val live = waitMs == 0L
        val armed by animateFloatAsState(
            targetValue = 1f - waitMs.toFloat() / ApproveGate.ARM_MS,
            animationSpec = tween(durationMillis = 250, easing = LinearEasing),
            label = "approve arming",
        )
        val scheme = MaterialTheme.colorScheme
        val approveColors = ApproveColors(
            container = scheme.primary.toArgb(),
            content = scheme.onPrimary.toArgb(),
            disabledContainer = scheme.onSurface.copy(alpha = 0.12f).toArgb(),
            disabledContent = scheme.onSurface.copy(alpha = 0.38f).toArgb(),
        )
        AevoraScreen(
            title = "Approval needed",
            subtitle = "Aevora Agent on ${Build.MODEL}",
            bottomBar = {
                ArmIndicator(live, armed)
                message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { deny(card.requestId) },
                        modifier = Modifier.weight(1f).height(BUTTON_HEIGHT),
                    ) { Text("Deny") }
                    AndroidView(
                        factory = { context ->
                            object : ViewButton(context) {
                                override fun onFilterTouchEventForSecurity(event: MotionEvent): Boolean =
                                    super.onFilterTouchEventForSecurity(event).also { if (!it) onApproveFiltered(event) }
                            }.apply {
                                filterTouchesWhenObscured = true
                                setOnTouchListener { view, event ->
                                    onApproveTouch(event)
                                    if (event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
                                    true
                                }
                            }
                        },
                        modifier = Modifier.weight(1f).height(BUTTON_HEIGHT),
                        update = { button ->
                            button.isEnabled = live
                            button.text = if (live) "Approve" else "Approve (${(waitMs + 999) / 1000} s)"
                            styleApprove(button, live, approveColors)
                        },
                    )
                }
            },
        ) {
            if (fullControl != null) {
                FullControlBody(card, fullControl)
            } else {
                Text(card.action, style = MaterialTheme.typography.headlineSmall)
                TierBadge(card.category, card.tier)
                val target = card.target
                val detail = card.detail
                if (target != null || detail != null) {
                    InfoCard(container = MaterialTheme.colorScheme.surfaceVariant) {
                        target?.let { LabelValue("To / on", it) }
                        detail?.lines()?.filter { it.isNotBlank() }?.forEach { DetailText(it) }
                    }
                }
                if (card.args.isNotEmpty()) {
                    SectionHeader("Sent with the request")
                    InfoCard { card.args.forEach { ArgRow(it) } }
                }
            }
            Text(
                "If you do not answer, this is denied in ${(card.deadline - now).coerceAtLeast(0)} s.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /** The Approve button's colours, read from the theme for the framework button below. */
    private data class ApproveColors(val container: Int, val content: Int, val disabledContainer: Int, val disabledContent: Int)

    /**
     * Styles the framework Approve button like a Material 3 filled button. Looks only: its touch
     * path (filterTouchesWhenObscured, [onApproveTouch]) is set up once in the factory above.
     */
    private fun styleApprove(button: ViewButton, live: Boolean, colors: ApproveColors) {
        val key = live to colors
        if (button.tag == key) return
        button.tag = key
        val radius = BUTTON_HEIGHT.value / 2 * button.resources.displayMetrics.density
        val shape = GradientDrawable().apply {
            cornerRadius = radius
            setColor(if (live) colors.container else colors.disabledContainer)
        }
        val ripple = ColorStateList.valueOf(android.graphics.Color.argb(48, 255, 255, 255))
        button.background = RippleDrawable(ripple, shape, null)
        button.stateListAnimator = null
        button.elevation = 0f
        button.isAllCaps = false
        button.textSize = 15f
        button.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        button.setTextColor(if (live) colors.content else colors.disabledContent)
    }

    /** Shows the existing 1.5 s arming wait ([ApproveGate.ARM_MS]) filling up; display only. */
    @Composable
    private fun ArmIndicator(live: Boolean, progress: Float) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            LinearProgressIndicator(
                progress = { if (live) 1f else progress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = if (live) AevoraTheme.extra.ok else MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Text(
                if (live) "Check the details, then approve or deny." else "Approve is held for a moment, so a stray tap cannot approve.",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /** The category and tier as a chip: tonal for low tiers, amber for 2 and 3, red for 4 and up. */
    @Composable
    private fun TierBadge(category: String, tier: Int) {
        val scheme = MaterialTheme.colorScheme
        val extra = AevoraTheme.extra
        val (container, content) = when {
            tier <= 1 -> scheme.secondaryContainer to scheme.onSecondaryContainer
            tier <= 3 -> extra.warnContainer to extra.onWarnContainer
            else -> scheme.errorContainer to scheme.onErrorContainer
        }
        TagChip("$category · tier $tier", container, content)
    }

    /** One line of the card's detail: "App in front: …" style lines get a label, others show as they are. */
    @Composable
    private fun DetailText(line: String) {
        val labelled = DETAIL_LABEL.matchEntire(line)
        if (labelled != null) LabelValue(labelled.groupValues[1], labelled.groupValues[2])
        else Text(line, style = MaterialTheme.typography.bodyLarge)
    }

    /**
     * The Full control grant card's body, in place of the ordinary one: its lines (the OpenAI
     * Terms of Use warning in bold, every time, then the scope), and the daily auto-send limit
     * stepper, the only place that limit can be changed. Approve and Deny are the ordinary card's.
     */
    @Composable
    private fun FullControlBody(card: ApprovalCard, fullControl: FullControlCard) {
        var limit by remember { mutableStateOf<Int?>(null) }
        LaunchedEffect(Unit) { limit = withContext(Dispatchers.IO) { app.store.fullControlDailyLimit } }
        Text("Give Aevora Full control of ChatGPT?", style = MaterialTheme.typography.headlineSmall)
        Text("For: ${fullControl.scopeText}", style = MaterialTheme.typography.titleMedium)
        TierBadge(card.category, card.tier)
        InfoCard(container = MaterialTheme.colorScheme.surfaceVariant) {
            fullControl.lines.forEach {
                Text(it.text, style = MaterialTheme.typography.bodyLarge, fontWeight = if (it.bold) FontWeight.Bold else null)
            }
        }
        InfoCard {
            Text("Daily auto-send limit", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                val current = limit
                fun change(delta: Int) {
                    val next = FullControlCard.step(current ?: return, delta)
                    limit = next
                    worker.execute { app.store.fullControlDailyLimit = next } // in order, before any Approve
                }
                OutlinedButton(onClick = { change(-1) }, enabled = current != null && current > FullControlCard.DAILY_LIMIT_MIN) { Text("−") }
                Text(current?.let { "$it sends a day" } ?: "…", style = MaterialTheme.typography.titleMedium)
                OutlinedButton(onClick = { change(1) }, enabled = current != null && current < FullControlCard.DAILY_LIMIT_MAX) { Text("+") }
            }
        }
    }

    /** A message with Close, e.g. after a card was refused for want of a screen lock. */
    @Composable
    private fun NoticeScreen(text: String) {
        AevoraScreen(
            title = "Aevora Agent",
            subtitle = "Approval request",
            bottomBar = {
                Button(onClick = { close() }, modifier = Modifier.fillMaxWidth().height(BUTTON_HEIGHT)) { Text("Close") }
            },
        ) {
            InfoCard {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusIcon(StatusTone.WARN, description = "Notice")
                    Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                }
            }
        }
    }

    /** The lock-screen card: built from [LockedCardView] alone, so it cannot show the request. */
    @Composable
    private fun LockedScreen(view: LockedCardView, now: Long) {
        AevoraScreen(
            title = "Approval needed",
            subtitle = "Aevora Agent",
            bottomBar = {
                message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = { deny(view.requestId) }, modifier = Modifier.weight(1f).height(BUTTON_HEIGHT)) { Text("Deny") }
                    Button(onClick = { unlock() }, modifier = Modifier.weight(1f).height(BUTTON_HEIGHT)) { Text("Unlock to view") }
                }
            },
        ) {
            InfoCard {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppMark(40.dp)
                    Text(view.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                }
                Text(
                    "If you do not answer, this is denied in ${(view.deadline - now).coerceAtLeast(0)} s.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                "The details stay hidden until this device is unlocked.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    @Composable
    private fun ArgRow(line: ArgLine) {
        var all by remember(line) { mutableStateOf(false) }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(line.name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (all) line.full else line.shown, style = MaterialTheme.typography.bodyLarge)
            if (line.truncated && !all) TextButton(onClick = { all = true }) { Text("Show all") }
        }
    }

    private companion object {
        val BUTTON_HEIGHT = 52.dp

        /** "Label: value" detail lines, e.g. "App in front: Chrome" or "Target: Search". */
        val DETAIL_LABEL = Regex("^([A-Z][A-Za-z /]{0,23}): (.+)$")
    }
}
