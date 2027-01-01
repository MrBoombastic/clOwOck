package com.mrboombastic.buwudzik.ui.screens

import androidx.compose.ui.platform.LocalConfiguration
import android.graphics.Paint
import android.icu.text.DateIntervalFormat
import android.icu.util.DateInterval
import android.text.format.DateFormat
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.data.SettingsRepository
import com.mrboombastic.buwudzik.data.TempUnits
import com.mrboombastic.buwudzik.ui.components.CustomSnackbarHost
import com.mrboombastic.buwudzik.ui.components.SectionHeader
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.components.SwitchCard
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.utils.Dates
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs

private const val TAG = "History"

/** Chart ranges. The span runs back from the newest reading. */
private enum class HistoryRange(val seconds: Long, val label: Int) {
    DAY(86_400L, R.string.history_range_day),
    WEEK(7 * 86_400L, R.string.history_range_week),
    MONTH(30 * 86_400L, R.string.history_range_month),
    YEAR(365 * 86_400L, R.string.history_range_year),
}

/** Temperature and humidity over time, stored by the clock (modified firmware, format 5+). */
@Composable
fun HistoryScreen(navController: NavController, viewModel: MainViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val connected by viewModel.deviceConnected.collectAsState()
    val status by viewModel.clockStatus.collectAsState()
    val state by viewModel.historyState.collectAsState()
    val points by viewModel.history.collectAsState()
    val syncing by viewModel.historySyncing.collectAsState()
    val tempF = remember { SettingsRepository(context).tempF }
    var range by remember { mutableIntStateOf(HistoryRange.WEEK.ordinal) }
    var busy by remember { mutableStateOf(false) }
    val original = viewModel.originalFirmware
    val capable = connected && !original && (status?.format ?: 0) >= 5
    val failed = stringResource(R.string.action_failed_move_closer)

    LaunchedEffect(Unit) { viewModel.loadHistoryCache() }
    LaunchedEffect(capable) { if (capable) viewModel.syncHistory() }

    Scaffold(
        snackbarHost = { CustomSnackbarHost(snackbar) },
        topBar = {
            StandardTopBar(
                title = stringResource(R.string.history_title),
                navController = navController,
                showProgress = busy || syncing
            )
        }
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
            SwitchCard(
                title = stringResource(R.string.history_keep),
                checked = state?.on ?: false,
                subtitle = when {
                    !connected -> stringResource(R.string.history_connect_to_change)
                    original -> stringResource(R.string.needs_plus_firmware)
                    !capable -> stringResource(R.string.history_needs_fw)
                    syncing -> stringResource(R.string.history_reading)
                    else -> stringResource(R.string.history_every_half_hour)
                },
                enabled = capable && !busy
            ) { on ->
                busy = true
                AppLogger.i(TAG, "keep history=$on")
                viewModel.setHistoryEnabled(on) { r ->
                    busy = false
                    if (r.isFailure) scope.launch { snackbar.showSnackbar(failed) }
                }
            }

            Spacer(Modifier.height(8.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                HistoryRange.entries.forEach { r ->
                    SegmentedButton(
                        selected = range == r.ordinal,
                        onClick = {
                            range = r.ordinal
                            AppLogger.i(TAG, "range: ${r.name.lowercase()}")
                        },
                        shape = SegmentedButtonDefaults.itemShape(r.ordinal, HistoryRange.entries.size),
                        label = { Text(stringResource(r.label)) }
                    )
                }
            }

            val newest = points.lastOrNull()?.at ?: 0L
            val span = HistoryRange.entries[range].seconds
            val shown = points.filter { it.at > newest - span }

            if (shown.size < 2) {
                Text(
                    stringResource(R.string.history_no_readings),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp, horizontal = 4.dp)
                )
            } else {
                Text(
                    pluralStringResource(R.plurals.history_readings_count, shown.size, shown.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, top = 8.dp)
                )
                SectionHeader(stringResource(R.string.history_temperature))
                HistoryChart(
                    shown.map { it.at to TempUnits.show(it.t, tempF) }, range,
                    MaterialTheme.colorScheme.primary, TempUnits.symbol(tempF)
                )
                SectionHeader(stringResource(R.string.history_humidity))
                HistoryChart(shown.map { it.at to it.h }, range, MaterialTheme.colorScheme.tertiary, "%")
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** The clock stores its own local time as seconds; read them back without a zone. */
private fun clockTime(at: Long): LocalDateTime = LocalDateTime.ofEpochSecond(at, 0, ZoneOffset.UTC)

/** "21–27 Dec", "28 Dec – 3 Jan" (in the phone's language). [first] = the week's Monday. */
internal fun weekText(first: LocalDate, locale: Locale = Locale.getDefault()): String {
    val zone = ZoneId.systemDefault()
    fun ms(d: LocalDate) = d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
    return DateIntervalFormat.getInstance("dMMM", locale).format(DateInterval(ms(first), ms(first.plusDays(6))))
}

/**
 * What stands under the bars of the year (one bar a week): bar -> (month or week, year).
 * Few weeks: the week's days. More: each month once, at its first bar. The year stands under the
 * first label and again where a new one begins.
 */
internal fun yearLabels(weeks: List<LocalDate>, locale: Locale = Locale.getDefault()): Map<Int, Pair<String, String?>> {
    val few = weeks.size <= 4 // more would not have room for both days
    val at = weeks.indices.filter { few || it == 0 || weeks[it].monthValue != weeks[it - 1].monthValue }.toMutableList()
    // The first month may have a single bar left: its name would run into the next one.
    if (!few && at.size > 1 && at[1] < 4) at.removeAt(0)
    return at.mapIndexed { n, i ->
        val d = weeks[i]
        i to ((if (few) weekText(d, locale) else d.month.getDisplayName(TextStyle.SHORT, locale)) to
            (if (n == 0 || weeks[at[n - 1]].year != d.year) "${d.year}" else null))
    }.toMap()
}

/** Low, high and average of one day (week/month) or one week (year). */
private data class Bucket(val start: Long, val lo: Float, val hi: Float, val avg: Float)

/**
 * A row of Now / Low / High / Average, then:
 * day = line with a soft fill and hours under it; week and month = one bar per day from low to high
 * with the day's average as a dot; year = the same, one bar per week. Touch the chart to read a value.
 */
@Composable
private fun HistoryChart(data: List<Pair<Long, Float>>, range: Int, color: Color, unit: String) {
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    fun fmt(v: Float) = String.format(locale, "%.1f%s", v, unit)
    val values = data.map { it.second }
    val is24 = remember { DateFormat.is24HourFormat(context) }
    val hourFmt = remember(is24, locale) {
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, if (is24) "HH" else "ha"), locale)
    }
    val timeFmt = remember(is24, locale) {
        DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, if (is24) "Hm" else "hm"), locale)
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 8.dp, horizontal = 8.dp)) {
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                listOf(
                    R.string.history_stat_now to values.last(),
                    R.string.history_stat_low to values.min(),
                    R.string.history_stat_high to values.max(),
                    R.string.history_stat_average to values.average().toFloat()
                ).forEach { (label, v) ->
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(fmt(v), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = color)
                        Text(
                            stringResource(label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Week/month: one bucket a day. Year: one a week (Monday start; 1.1.1970 was a Thursday, so shift by 3 days).
            val bucket = if (range == 3) 7 * 86_400L else 86_400L
            val shift = if (range == 3) 3 * 86_400L else 0L
            val buckets = if (range == 0) emptyList() else data.groupBy { (it.first + shift) / bucket }.toSortedMap().map { (d, l) ->
                val v = l.map { it.second }
                Bucket(d * bucket - shift, v.min(), v.max(), v.average().toFloat())
            }
            val yearLabels = if (range == 3) yearLabels(buckets.map { clockTime(it.start).toLocalDate() }, locale) else emptyMap()
            val weekdayNames = remember(locale) {
                java.time.DayOfWeek.entries.map { it.getDisplayName(TextStyle.SHORT, locale) }
            }
            var touch by remember(data, range) { mutableStateOf<Float?>(null) }
            val grid = MaterialTheme.colorScheme.outlineVariant
            val ink = MaterialTheme.colorScheme.onSurfaceVariant
            val lo = values.min()
            val hi = values.max()
            val pad = ((hi - lo) * 0.15f).coerceAtLeast(0.5f)
            val vMin = lo - pad
            val vMax = hi + pad

            // The touched value, written above the chart (a fixed line, so nothing moves).
            val label = touch?.let { fx ->
                if (range == 0) {
                    val t0 = data.first().first
                    val t1 = data.last().first
                    val at = t0 + ((t1 - t0) * fx).toLong()
                    val near = data.minBy { abs(it.first - at) }
                    clockTime(near.first).format(timeFmt) + " · " + fmt(near.second)
                } else buckets.getOrNull((fx * buckets.size).toInt().coerceIn(0, buckets.size - 1))?.let { d ->
                    val day = clockTime(d.start).toLocalDate()
                    (if (range == 3) weekText(day, locale) else Dates.text(day)) + " · " + fmt(d.lo) + " - " + fmt(d.hi)
                }
            }
            Text(
                label ?: " ",
                style = MaterialTheme.typography.bodySmall,
                color = color,
                modifier = Modifier.padding(start = 6.dp)
            )

            // Time runs left to right in every language.
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(170.dp)
                        .padding(horizontal = 6.dp)
                        .pointerInput(data, range) {
                            awaitPointerEventScope {
                                while (true) {
                                    val e = awaitPointerEvent()
                                    val p = e.changes.firstOrNull() ?: continue
                                    touch = if (p.pressed) (p.position.x / size.width).coerceIn(0f, 1f) else null
                                }
                            }
                        }
                ) {
                    // Year: a second line under the months, for the year itself.
                    val bottom = size.height - (if (range == 3) 32 else 18).dp.toPx()
                    fun y(v: Float) = bottom * (1f - (v - vMin) / (vMax - vMin))
                    for (k in 0..3) {
                        val yy = bottom * k / 3f
                        drawLine(grid, Offset(0f, yy), Offset(size.width, yy), 1f)
                    }
                    val paint = Paint().apply {
                        this.color = ink.toArgb()
                        textSize = 11.sp.toPx()
                        isAntiAlias = true
                        textAlign = Paint.Align.CENTER
                    }
                    val text = drawContext.canvas.nativeCanvas
                    if (range == 0) {
                        val t0 = data.first().first
                        val t1 = data.last().first
                        val spanS = (t1 - t0).coerceAtLeast(1).toFloat()
                        fun x(t: Long) = size.width * (t - t0) / spanS
                        val line = Path()
                        val fill = Path()
                        data.forEachIndexed { i, (t, v) ->
                            if (i == 0) {
                                line.moveTo(x(t), y(v)); fill.moveTo(x(t), bottom); fill.lineTo(x(t), y(v))
                            } else {
                                line.lineTo(x(t), y(v)); fill.lineTo(x(t), y(v))
                            }
                        }
                        fill.lineTo(x(t1), bottom)
                        fill.close()
                        drawPath(fill, Brush.verticalGradient(listOf(color.copy(alpha = 0.35f), color.copy(alpha = 0.02f)), endY = bottom))
                        drawPath(line, color, style = Stroke(width = 2.5.dp.toPx()))
                        // Hours every 6 hours.
                        var h = (t0 / 21_600 + 1) * 21_600
                        while (h < t1) {
                            val xx = x(h)
                            drawLine(grid, Offset(xx, 0f), Offset(xx, bottom), 1f)
                            text.drawText(clockTime(h).format(hourFmt), xx, size.height - 3.dp.toPx(), paint)
                            h += 21_600
                        }
                        touch?.let { fx -> drawLine(color, Offset(size.width * fx, 0f), Offset(size.width * fx, bottom), 2f) }
                    } else if (buckets.isNotEmpty()) {
                        val slot = size.width / buckets.size
                        val bw = (slot * 0.5f).coerceAtMost(14.dp.toPx())
                        buckets.forEachIndexed { i, d ->
                            val cx = slot * (i + 0.5f)
                            val sel = touch?.let { (it * buckets.size).toInt().coerceIn(0, buckets.size - 1) == i } ?: false
                            drawRoundRect(
                                color.copy(alpha = if (sel) 0.9f else 0.45f), Offset(cx - bw / 2, y(d.hi)),
                                Size(bw, (y(d.lo) - y(d.hi)).coerceAtLeast(3f)), CornerRadius(bw / 2)
                            )
                            drawCircle(color, 3.dp.toPx(), Offset(cx, y(d.avg)))
                            val t = clockTime(d.start)
                            val lbl = when (range) {
                                1 -> weekdayNames[t.dayOfWeek.value - 1]
                                3 -> yearLabels[i]?.first
                                // Month: every day while few days are kept, else the 1st and every 5th.
                                else -> if (buckets.size <= 10 || t.dayOfMonth == 1 || t.dayOfMonth % 5 == 0) "${t.dayOfMonth}" else null
                            }
                            if (lbl != null) text.drawText(lbl, cx, size.height - (if (range == 3) 17 else 3).dp.toPx(), paint)
                            if (range == 3) yearLabels[i]?.second?.let {
                                text.drawText(it, cx.coerceAtLeast(14.dp.toPx()), size.height - 3.dp.toPx(), paint)
                            }
                        }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}
