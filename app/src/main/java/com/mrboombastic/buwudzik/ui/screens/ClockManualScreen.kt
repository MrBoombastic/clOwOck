package com.mrboombastic.buwudzik.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen
import com.mrboombastic.buwudzik.utils.AppLogger

private const val TAG = "ClockManual"

/**
 * One way to use the clock's button: [taps] short presses, then a hold ([hold] true), or a hold of [holdSeconds].
 * [orHoldSeconds] is a second way that does the same. [display] is what the clock shows, null = a crossed bell.
 */
private data class Gesture(
    @StringRes val title: Int,
    @StringRes val body: Int,
    val taps: Int = 0,
    val hold: Boolean = false,
    val holdSeconds: Int? = null,
    val orHoldSeconds: Int? = null,
    val display: String? = null
)

private val GESTURES = listOf(
    Gesture(R.string.plus_guide_end_alarm_title, R.string.plus_guide_end_alarm_body, taps = 2, orHoldSeconds = 2),
    Gesture(R.string.plus_guide_alarm1_title, R.string.plus_guide_alarm1_body, taps = 3, hold = true, display = "07:00"),
    Gesture(R.string.plus_guide_set_time_title, R.string.plus_guide_set_time_body, taps = 5, hold = true, display = "2027"),
    Gesture(R.string.plus_guide_all_alarms_title, R.string.plus_guide_all_alarms_body, holdSeconds = 6, display = "AL:ON"),
    Gesture(R.string.plus_guide_bt_off_title, R.string.plus_guide_bt_off_body, holdSeconds = 10, display = "bt:OF"),
    Gesture(R.string.plus_guide_reset_title, R.string.plus_guide_reset_body, holdSeconds = 20, display = "--:--")
)

/** The clock's button, kept in the app: works without internet. Each gesture has a small picture and the same in words. */
@Composable
fun ClockManualScreen(navController: NavController) {
    LaunchedEffect(Unit) { AppLogger.i(TAG, "opened") }
    Scaffold(
        topBar = { StandardTopBar(title = stringResource(R.string.manual_title), navController = navController) }
    ) { padding ->
        AdaptiveScreen(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            columnModifier = Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(8.dp))
            Image(
                painterResource(R.drawable.manual_clock),
                contentDescription = stringResource(R.string.manual_image_desc),
                modifier = Modifier
                    .align(Alignment.CenterHorizontally)
                    .width(180.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.manual_legend),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(12.dp))
            GESTURES.forEach { GestureCard(it) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun GestureCard(g: Gesture) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            GesturePicture(g)
            Text(stringResource(g.title), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(g.body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
    Spacer(Modifier.height(8.dp))
}

/** Dots = short presses, a bar = hold, then an arrow and what the clock's screen shows. */
@Composable
private fun GesturePicture(g: Gesture) {
    val ink = MaterialTheme.colorScheme.onSurface
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(g.taps) { Box(Modifier.size(10.dp).background(ink, CircleShape)) }
        if (g.hold) HoldBar(null)
        g.holdSeconds?.let { HoldBar(it) }
        g.orHoldSeconds?.let {
            Text("/", color = MaterialTheme.colorScheme.onSurfaceVariant)
            HoldBar(it)
        }
        Icon(
            Icons.AutoMirrored.Filled.ArrowForward,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 4.dp).size(20.dp)
        )
        Box(
            Modifier
                .background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(6.dp))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            val onLcd = MaterialTheme.colorScheme.onSecondaryContainer
            if (g.display != null) {
                Text(g.display, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = onLcd)
            } else {
                Icon(Icons.Filled.NotificationsOff, contentDescription = null, tint = onLcd, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun HoldBar(seconds: Int?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(
            Modifier
                .width(28.dp)
                .height(10.dp)
                .background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(5.dp))
        )
        seconds?.let {
            Text(pluralStringResource(R.plurals.seconds_count, it, it), style = MaterialTheme.typography.labelLarge)
        }
    }
}
