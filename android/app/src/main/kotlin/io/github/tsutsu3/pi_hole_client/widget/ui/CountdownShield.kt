package io.github.tsutsu3.pi_hole_client.widget.ui

import android.os.SystemClock
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.height
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import io.github.tsutsu3.pi_hole_client.R
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetStatus
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetTheme
import io.github.tsutsu3.pi_hole_client.widget.data.BlockingCountdown
import io.github.tsutsu3.pi_hole_client.widget.data.Countdown

/** The countdown to show under the shield, or null for the plain shield. */
@Composable
fun countdownFor(serverId: String, status: WidgetStatus): Countdown? {
    if (status != WidgetStatus.BLOCKING_OFF || serverId.isEmpty()) return null
    return BlockingCountdown.getInstance(LocalContext.current).countdownFor(serverId)
}

/**
 * The toggle's shield. While Pi-hole is disabled it gets smaller and shows
 * the time left under it (42:15, 1:05:12), or ∞ when there is no end.
 */
@Composable
fun CountdownShield(
    status: WidgetStatus,
    actionsEnabled: Boolean,
    countdown: Countdown?,
    iconSize: Dp,
    contentDescription: String,
    modifier: GlanceModifier = GlanceModifier,
) {
    val icon = ImageProvider(WidgetTheme.toggleIcon(status, actionsEnabled))
    if (countdown == null) {
        Image(provider = icon, contentDescription = contentDescription, modifier = modifier.size(iconSize))
        return
    }
    val smallIcon = iconSize * 0.62f
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Image(provider = icon, contentDescription = contentDescription, modifier = GlanceModifier.size(smallIcon))
        when (countdown) {
            Countdown.Indefinite -> Text(
                text = "∞",
                style = TextStyle(
                    fontSize = textSize(iconSize, 1.6f),
                    fontWeight = FontWeight.Bold,
                    color = ColorProvider(Color.White),
                ),
            )
            // A fixed size: Glance can't measure the Chronometer and cut it to "59:".
            is Countdown.Until -> AndroidRemoteViews(
                remoteViews = chronometer(countdown.endsAtMs, R.layout.widget_countdown, 12f),
                modifier = GlanceModifier.width(minOf(56.dp, iconSize * 1.45f)).height(16.dp),
            )
        }
    }
}

/** Time left as plain text in the widget's text color, for small buttons. */
@Composable
fun CountdownLabel(countdown: Countdown, fontSize: TextUnit) {
    when (countdown) {
        Countdown.Indefinite -> Text(
            text = "∞",
            style = TextStyle(
                fontSize = (fontSize.value * 1.4f).sp,
                fontWeight = FontWeight.Bold,
                color = ColorProvider(R.color.widget_text_primary),
            ),
        )
        // A fixed size: Glance can't measure the Chronometer, and without one it
        // takes the whole row and pushes out the name and the toggle.
        is Countdown.Until -> AndroidRemoteViews(
            remoteViews = chronometer(countdown.endsAtMs, R.layout.widget_countdown_label, fontSize.value),
            modifier = GlanceModifier
                .width((fontSize.value * 4.6f).dp)
                .height((fontSize.value * 1.5f).dp),
        )
    }
}

private fun textSize(iconSize: Dp, factor: Float): TextUnit = (iconSize.value * 0.27f * factor).sp

@Composable
private fun chronometer(endsAtMs: Long, layout: Int, textSizeSp: Float): RemoteViews {
    val views = RemoteViews(LocalContext.current.packageName, layout)
    views.setTextViewTextSize(R.id.widget_countdown, TypedValue.COMPLEX_UNIT_SP, textSizeSp)
    val remainingMs = (endsAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
    views.setChronometer(R.id.widget_countdown, SystemClock.elapsedRealtime() + remainingMs, null, true)
    views.setChronometerCountDown(R.id.widget_countdown, true)
    return views
}
