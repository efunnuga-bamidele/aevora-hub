package org.aevora.agent.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.aevora.agent.R
import org.aevora.agent.ui.theme.AevoraBrand
import org.aevora.agent.ui.theme.AevoraTheme

/** Shared look for every Aevora screen: the brand bar, section headers, cards and status icons. */
enum class StatusTone { OK, WARN, ERROR }

/** The launcher mark (the open "A" in a ring) on a round background. */
@Composable
fun AppMark(size: Dp, container: Color = AevoraBrand) {
    Box(Modifier.size(size).clip(CircleShape).background(container)) {
        Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.fillMaxSize())
    }
}

/** The brand bar at the top of a screen; it reaches under the status bar when the app is edge to edge. */
@Composable
fun AevoraTopBar(title: String, subtitle: String? = null) {
    val extra = AevoraTheme.extra
    Surface(color = extra.bar, contentColor = extra.onBar) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            AppMark(36.dp, container = Color.White.copy(alpha = 0.14f))
            Column {
                Text(title, style = MaterialTheme.typography.titleLarge, color = extra.onBar)
                subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = extra.onBarMuted) }
            }
        }
    }
}

/**
 * A screen: the brand bar, a body with 16 dp padding (scrolling unless [scroll] is false, e.g. for
 * a list that scrolls itself), and an optional [bottomBar] pinned above the navigation bar.
 */
@Composable
fun AevoraScreen(
    title: String,
    subtitle: String? = null,
    scroll: Boolean = true,
    bottomBar: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        AevoraTopBar(title, subtitle)
        var body = Modifier.weight(1f).fillMaxWidth()
        if (bottomBar == null) body = body.imePadding()
        if (scroll) body = body.verticalScroll(rememberScrollState())
        if (bottomBar == null) body = body.navigationBarsPadding()
        Column(body.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
        if (bottomBar != null) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                Column(
                    Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = bottomBar,
                )
            }
        }
    }
}

@Composable
fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, top = 4.dp),
    )
}

/** A 16 dp card with a hairline border; its content is a column with 16 dp padding. */
@Composable
fun InfoCard(
    modifier: Modifier = Modifier,
    container: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    padding: Dp = 16.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = container),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(padding), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
    }
}

@Composable
fun toneColor(tone: StatusTone): Color = when (tone) {
    StatusTone.OK -> AevoraTheme.extra.ok
    StatusTone.WARN -> AevoraTheme.extra.warn
    StatusTone.ERROR -> MaterialTheme.colorScheme.error
}

/** A small round dot in [tone]'s colour. */
@Composable
fun StatusDot(tone: StatusTone, size: Dp = 10.dp) {
    Box(Modifier.size(size).background(toneColor(tone), CircleShape))
}

/** A round status icon drawn in code (no icon font needed): a check, an exclamation mark or a cross. */
@Composable
fun StatusIcon(tone: StatusTone, description: String, size: Dp = 28.dp) {
    val background = toneColor(tone)
    val mark = when (tone) {
        StatusTone.OK -> AevoraTheme.extra.onOk
        StatusTone.WARN -> AevoraTheme.extra.onWarn
        StatusTone.ERROR -> MaterialTheme.colorScheme.onError
    }
    Canvas(Modifier.size(size).semantics { contentDescription = description }) {
        val s = this.size.minDimension
        val width = s * 0.11f
        fun at(x: Float, y: Float) = Offset(s * x, s * y)
        drawCircle(background)
        when (tone) {
            StatusTone.OK -> {
                val path = Path().apply {
                    moveTo(s * 0.29f, s * 0.52f)
                    lineTo(s * 0.44f, s * 0.67f)
                    lineTo(s * 0.72f, s * 0.37f)
                }
                drawPath(path, mark, style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
            StatusTone.WARN -> {
                drawLine(mark, at(0.5f, 0.27f), at(0.5f, 0.56f), strokeWidth = width, cap = StrokeCap.Round)
                drawCircle(mark, radius = width * 0.7f, center = at(0.5f, 0.73f))
            }
            StatusTone.ERROR -> {
                drawLine(mark, at(0.35f, 0.35f), at(0.65f, 0.65f), strokeWidth = width, cap = StrokeCap.Round)
                drawLine(mark, at(0.65f, 0.35f), at(0.35f, 0.65f), strokeWidth = width, cap = StrokeCap.Round)
            }
        }
    }
}

/** A rounded label, e.g. the approval card's risk badge. */
@Composable
fun TagChip(text: String, container: Color, content: Color) {
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.small) {
        Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

/** A small label over its value, e.g. "Paired as" over the device id. */
@Composable
fun LabelValue(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge)
    }
}
