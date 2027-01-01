package com.mrboombastic.buwudzik.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Backspace
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.utils.TimerInput

/**
 * The timer's own length: hours, minutes and seconds typed on digit keys.
 * [exact] = the clock rings to the second (firmware 1.42+); otherwise the seconds box is off and [whyNoSeconds] says why.
 */
@Composable
fun TimerDialog(exact: Boolean, whyNoSeconds: String?, onDismiss: () -> Unit, onStart: (Int) -> Unit) {
    var typed by remember { mutableStateOf(TimerInput(last = if (exact) 2 else 1)) }
    val colors = MaterialTheme.colorScheme
    val haptic = LocalHapticFeedback.current
    fun key(next: TimerInput) {
        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        typed = next
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.timer_ring_in)) },
        text = {
            Column {
                // Times and digit keys run from the left in every language.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                        listOf(R.string.timer_hours, R.string.timer_minutes_label, R.string.timer_seconds).forEachIndexed { i, name ->
                            val on = i < 2 || exact
                            val here = typed.at == i
                            val v = typed.parts[i]
                            if (i > 0) Text(
                                ":", fontSize = 28.sp, fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 14.dp)
                            )
                            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Surface(
                                    onClick = { typed = typed.select(i) },
                                    enabled = on,
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (here) colors.primaryContainer else colors.surfaceContainerHighest,
                                    border = BorderStroke(2.dp, if (here) colors.primary else Color.Transparent),
                                    modifier = Modifier.fillMaxWidth().height(60.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            v.padStart(2, '0'), fontSize = 30.sp, fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurface.copy(alpha = if (!on) 0.3f else if (v.isEmpty()) 0.6f else 1f),
                                            style = TextStyle(fontFeatureSettings = "tnum")
                                        )
                                    }
                                }
                                Text(
                                    stringResource(name), style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSurfaceVariant.copy(alpha = if (on) 1f else 0.4f),
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }
                        }
                    }
                    Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("c", "0", "b")).forEach { line ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                line.forEach { k ->
                                    Surface(
                                        onClick = {
                                            key(when (k) { "c" -> typed.clear(); "b" -> typed.back(); else -> typed.digit(k.toInt()) })
                                        },
                                        shape = RoundedCornerShape(24.dp),
                                        color = if (k == "c" || k == "b") Color.Transparent else colors.surfaceContainerHighest,
                                        modifier = Modifier.weight(1f).height(48.dp)
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            when (k) {
                                                "c" -> Text(stringResource(R.string.timer_clear))
                                                "b" -> Icon(
                                                    Icons.AutoMirrored.Filled.Backspace,
                                                    stringResource(R.string.timer_delete_digit), Modifier.size(22.dp)
                                                )
                                                else -> Text(k, fontSize = 22.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (!exact && whyNoSeconds != null) Text(
                    whyNoSeconds, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }
        },
        confirmButton = {
            Button(enabled = typed.ok, onClick = { onStart(typed.total) }) { Text(stringResource(R.string.timer_start)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}
