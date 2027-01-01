package com.mrboombastic.buwudzik.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.device.BleConstants.MAX_AUDIO_SIZE
import com.mrboombastic.buwudzik.ui.components.ChoiceDialog
import com.mrboombastic.buwudzik.ui.components.SettingCard
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.utils.SendTime
import com.mrboombastic.buwudzik.utils.TimeFormatUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.milliseconds

private const val TAG = "AudioTrimmer"

/**
 * Wave of the whole file for drawing: every bar covers its own piece of the song, placed by time.
 * Of a long bar only its first 0.4 s is read, so long files open fast too.
 */
suspend fun extractWaveform(
    context: Context,
    uri: Uri,
    targetSamples: Int = 150,
    channelMode: ChannelMode = ChannelMode.MIX,
    /** Part of the file that was gone through, in whole hundredths. */
    onProgress: (Float) -> Unit = {}
): FloatArray = withContext(Dispatchers.IO) {
    val amplitudes = FloatArray(targetSamples)
    try {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        var audioTrackIdx = -1
        var audioFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                audioFormat = format
                break
            }
        }
        if (audioTrackIdx < 0 || audioFormat == null) {
            extractor.release()
            return@withContext amplitudes
        }
        extractor.selectTrack(audioTrackIdx)

        val mime = audioFormat.getString(MediaFormat.KEY_MIME)!!
        val channels = audioFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val durationUs = if (audioFormat.containsKey(MediaFormat.KEY_DURATION)) audioFormat.getLong(MediaFormat.KEY_DURATION) else 0L
        if (durationUs <= 0L) {
            extractor.release()
            return@withContext amplitudes
        }

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(audioFormat, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        val begun = System.currentTimeMillis()
        val wave = WaveBars(targetSamples, durationUs)
        val barUs = wave.barUs
        val readUs = 400_000L
        val canSkip = barUs > readUs * 5 / 4
        var told = 0
        var pieceUs = 0L // where the piece being read began

        while (!outputDone && isActive) {
            while (!inputDone) {
                val inputIdx = codec.dequeueInputBuffer(0)
                if (inputIdx < 0) break
                val inputBuffer = codec.getInputBuffer(inputIdx)!!
                val sampleSize = extractor.readSampleData(inputBuffer, 0)
                if (sampleSize < 0) {
                    codec.queueInputBuffer(inputIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    inputDone = true
                } else {
                    val at = extractor.sampleTime
                    codec.queueInputBuffer(inputIdx, 0, sampleSize, wave.fed(at), 0)
                    extractor.advance()
                    val part = (at * 100 / durationUs).toInt().coerceIn(0, 100)
                    if (part > told) {
                        told = part; onProgress(part / 100f)
                    }
                    val bar = at / barUs
                    if (canSkip && at - pieceUs >= readUs) {
                        // A little past the border, so the piece doesn't begin in the bar before.
                        extractor.seekTo((bar + 1) * barUs + 60_000L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                        // Some files (opus) only jump to a border further back: step over the rest without decoding it.
                        val next = (bar + 1) * barUs
                        while (extractor.sampleTime in 0 until next && extractor.advance()) { /* skipped */ }
                        pieceUs = extractor.sampleTime
                    }
                }
            }

            val outputIdx = codec.dequeueOutputBuffer(info, 10000)
            if (outputIdx >= 0) {
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                if (info.size > 0) {
                    val outputBuffer = codec.getOutputBuffer(outputIdx)!!
                    val rawSamples = ShortArray(info.size / 2)
                    outputBuffer.asShortBuffer().get(rawSamples)
                    val monoSamples = if (channels > 1) {
                        ShortArray(rawSamples.size / channels) { i ->
                            when (channelMode) {
                                ChannelMode.LEFT -> rawSamples[i * channels]
                                ChannelMode.RIGHT -> rawSamples[i * channels + 1]
                                ChannelMode.MIX -> {
                                    var sum = 0
                                    for (c in 0 until channels) sum += rawSamples[i * channels + c]
                                    (sum / channels).toShort()
                                }
                            }
                        }
                    } else rawSamples
                    wave.decoded(info.presentationTimeUs, monoSamples)
                }
                codec.releaseOutputBuffer(outputIdx, false)
            }
        }

        codec.stop()
        codec.release()
        extractor.release()
        wave.result().copyInto(amplitudes)
        AppLogger.i(
            TAG, "wave: $mime, ${durationUs / 1000} ms, ${amplitudes.count { it > 0f }} of $targetSamples bars, " +
                "pieces=$canSkip, read in ${System.currentTimeMillis() - begun} ms"
        )
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        AppLogger.e(TAG, "Error extracting waveform", e)
    }
    amplitudes
}

data class AudioInfo(val durationMs: Long, val channelCount: Int)

suspend fun getAudioInfo(context: Context, uri: Uri): AudioInfo = withContext(Dispatchers.IO) {
    try {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                val durationUs = format.getLong(MediaFormat.KEY_DURATION)
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                extractor.release()
                return@withContext AudioInfo(durationUs / 1000, channels)
            }
        }
        extractor.release()
    } catch (e: Exception) {
        AppLogger.e(TAG, "Error getting info", e)
    }
    AudioInfo(0L, 1)
}

/** "1:05" */
private fun length(ms: Long) = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

/**
 * Cuts a part of a song for the clock. The whole song is shown; the part is as long as fits unless an end is chosen.
 */
@Composable
fun AudioTrimmerDialog(
    uri: Uri,
    onConfirm: (startMs: Long, durationMs: Long, channelMode: ChannelMode, format: RingFormat) -> Unit,
    onDismiss: () -> Unit,
    /** Room on the clock: the original firmware's 8-bit 8 kHz unless told otherwise. */
    maxBytes: Long = MAX_AUDIO_SIZE.toLong(),
    /** Best quality first; the best one that still fits the chosen length is used. */
    automatic: List<RingFormat> = listOf(RingFormat.PCM8),
    /** What the clock can play, to choose from; empty = no choice. */
    formats: List<RingFormat> = emptyList(),
    chosen: RingFormat? = null,
    /** Bytes a second of the last sending, for the time it takes; null = not shown. */
    sendSpeed: Double? = null,
    onFormat: (RingFormat?) -> Unit = {},
    /** False while no clock is connected: the part can still be kept on the phone. */
    canSend: Boolean = true,
    /** Keeps the part on the phone without sending it; null = not offered. */
    onSave: ((startMs: Long, durationMs: Long, channelMode: ChannelMode, format: RingFormat) -> Unit)? = null
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var waveform by remember { mutableStateOf<FloatArray?>(null) }
    var totalDurationMs by remember { mutableLongStateOf(0L) }
    var channelCount by remember { mutableIntStateOf(1) }
    var isLoading by remember { mutableStateOf(true) }
    var loadedPart by remember { mutableFloatStateOf(0f) }
    var selectedChannelMode by remember { mutableStateOf(ChannelMode.MIX) }

    var marks by remember { mutableStateOf(PartMarks()) }
    var grabbed by remember { mutableStateOf(PartMarks()) } // as it was when the finger took an edge
    val selectionStartMs = marks.start

    var isPlaying by remember { mutableStateOf(false) }
    var isPreviewLoading by remember { mutableStateOf(false) }
    var songMs by remember { mutableLongStateOf(0L) } // the place in the song that is playing
    var playUntilMs by remember { mutableLongStateOf(0L) }
    var mediaPlayer by remember { mutableStateOf<MediaPlayer?>(null) }
    var previewJob by remember { mutableStateOf<Job?>(null) }

    // Whole blocks only: the size is rounded up to a block, so the longest choice must still fit.
    val limit = maxBytes / AudioConverter.PADDING_BOUNDARY * AudioConverter.PADDING_BOUNDARY
    val picked = chosen?.takeIf { it in formats } // null = automatic
    val qualities = if (picked != null) listOf(picked) else automatic
    val maxDurationMs = qualities.last().longestMs(limit)

    val selectionDurationMs = marks.real(maxDurationMs, totalDurationMs)
    val selectionEndMs = selectionStartMs + selectionDurationMs
    val format = qualities.firstOrNull { selectionDurationMs <= it.longestMs(limit) } ?: qualities.last()

    val rawSize = format.size(selectionDurationMs * format.rate / 1000).toInt()
    val paddingNeeded = if (rawSize % AudioConverter.PADDING_BOUNDARY == 0) 0
    else AudioConverter.PADDING_BOUNDARY - (rawSize % AudioConverter.PADDING_BOUNDARY)
    val estimatedSize = rawSize + paddingNeeded
    val isValidSize = estimatedSize <= limit && selectionDurationMs > 0

    DisposableEffect(Unit) {
        onDispose {
            mediaPlayer?.release()
            mediaPlayer = null
        }
    }

    LaunchedEffect(uri) {
        isLoading = true
        loadedPart = 0f
        val info = getAudioInfo(context, uri)
        totalDurationMs = info.durationMs
        channelCount = info.channelCount
        waveform = extractWaveform(context, uri, 150, selectedChannelMode) { loadedPart = it }
        isLoading = false
    }

    LaunchedEffect(selectedChannelMode) {
        if (!isLoading) waveform = extractWaveform(context, uri, 150, selectedChannelMode)
    }

    // The song's clock while it plays
    LaunchedEffect(isPlaying, mediaPlayer) {
        val mp = mediaPlayer ?: return@LaunchedEffect
        try {
            while (isActive && isPlaying && mp.isPlaying) {
                songMs = mp.currentPosition.toLong()
                if (songMs >= playUntilMs) {
                    mp.pause()
                    isPlaying = false
                }
                delay(50.milliseconds)
            }
        } catch (_: IllegalStateException) { /* closed meanwhile */ }
    }

    /** Plays the song itself from [fromMs] until [untilMs]: starts at once, nothing is converted first. */
    fun playPreview(fromMs: Long, untilMs: Long) {
        previewJob?.cancel()
        isPlaying = false
        songMs = fromMs
        playUntilMs = untilMs
        previewJob = coroutineScope.launch {
            try {
                mediaPlayer?.release()
                mediaPlayer = null
                isPreviewLoading = true
                val begun = System.currentTimeMillis()
                val mp = MediaPlayer()
                mediaPlayer = mp // released with the window, also when it closes while loading
                val ready = CompletableDeferred<Unit>()
                mp.setOnErrorListener { _, what, extra ->
                    ready.completeExceptionally(Exception("player error $what $extra")); isPlaying = false; true
                }
                mp.setOnCompletionListener { isPlaying = false }
                mp.setOnSeekCompleteListener { ready.complete(Unit) }
                mp.setOnPreparedListener { it.seekTo(fromMs, MediaPlayer.SEEK_CLOSEST) }
                mp.setDataSource(context, uri)
                mp.prepareAsync()
                withTimeout(10_000.milliseconds) { ready.await() }
                when (selectedChannelMode) {
                    ChannelMode.LEFT -> mp.setVolume(1f, 0f)
                    ChannelMode.RIGHT -> mp.setVolume(0f, 1f)
                    else -> {}
                }
                mp.start()
                isPlaying = true
                AppLogger.i(TAG, "played on the phone: from $fromMs to $untilMs ms, ready in ${System.currentTimeMillis() - begun} ms")
                isPreviewLoading = false
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                AppLogger.e(TAG, "Error playing preview", e)
                isPlaying = false
                isPreviewLoading = false
            }
        }
    }

    fun stopPreview() {
        previewJob?.cancel()
        isPreviewLoading = false
        try {
            mediaPlayer?.let { if (it.isPlaying) it.pause() }
        } catch (_: IllegalStateException) {}
        isPlaying = false
    }

    /** "Start here": the song plays on. "End here": it stops. */
    fun markHere(end: Boolean) {
        val m = if (end) marks.endAt(songMs, maxDurationMs, totalDurationMs) else marks.startAt(songMs, maxDurationMs, totalDurationMs)
        AppLogger.i(TAG, "tap: ${if (end) "end" else "start"} here at $songMs ms: part $selectionStartMs-$selectionEndMs -> ${m.start}-${m.start + m.real(maxDurationMs, totalDurationMs)} ms")
        if (end) stopPreview()
        marks = m
    }

    fun setStart(ms: Long) { stopPreview(); marks = marks.startAt(ms, maxDurationMs, totalDurationMs) }
    fun setEnd(ms: Long) { stopPreview(); marks = marks.endAt(ms, maxDurationMs, totalDurationMs) }

    /** From a place on the wave: inside the part until its end, elsewhere on through the song. */
    fun listenFrom(ms: Long, how: String) {
        val inside = ms in selectionStartMs..<selectionEndMs
        AppLogger.i(TAG, "$how: listen from $ms ms${if (inside) ", inside the part" else ""}")
        playPreview(ms, if (inside) selectionEndMs else totalDurationMs)
    }

    var typeMark by remember { mutableStateOf<Boolean?>(null) } // false = the start, true = the end
    var scrubbing by remember { mutableStateOf(false) }
    var pickSide by remember { mutableStateOf(false) }
    var pickFormat by remember { mutableStateOf(false) }
    val sides = listOf(
        ChannelMode.MIX to stringResource(R.string.ringtones_channel_mono),
        ChannelMode.LEFT to stringResource(R.string.ringtones_channel_left),
        ChannelMode.RIGHT to stringResource(R.string.ringtones_channel_right)
    )
    val tnum = LocalTextStyle.current.copy(fontFeatureSettings = "tnum")

    AlertDialog(
        onDismissRequest = { stopPreview(); onDismiss() },
        title = { Text(stringResource(R.string.ringtones_trim_title)) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (isLoading) {
                    Text(stringResource(R.string.loading_audio))
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(progress = { loadedPart }, modifier = Modifier.fillMaxWidth())
                    return@Column
                }
                waveform?.let { wf ->
                    WaveformView(
                        modifier = Modifier.fillMaxWidth().height(116.dp).clip(RoundedCornerShape(16.dp)),
                        waveform = wf, totalDurationMs = totalDurationMs,
                        selectionStartMs = selectionStartMs, selectionDurationMs = selectionDurationMs,
                        playingMs = if (isPlaying || isPreviewLoading || scrubbing) songMs else null,
                        onTap = { listenFrom(it, "tap") },
                        onGrab = { grip -> stopPreview(); grabbed = marks; scrubbing = grip == WaveGrip.LISTEN },
                        onDrag = { grip, at, moved ->
                            when (grip) {
                                WaveGrip.LISTEN -> songMs = at.coerceIn(selectionStartMs, (selectionEndMs - 200).coerceAtLeast(selectionStartMs))
                                WaveGrip.START -> marks = grabbed.edgeAt(grabbed.start + moved, maxDurationMs, totalDurationMs)
                                WaveGrip.END -> marks = grabbed.endAt(grabbed.start + grabbed.real(maxDurationMs, totalDurationMs) + moved, maxDurationMs, totalDurationMs)
                                WaveGrip.MOVE -> marks = grabbed.moveTo(grabbed.start + moved, maxDurationMs, totalDurationMs)
                            }
                        },
                        onDrop = { grip ->
                            if (grip == WaveGrip.LISTEN) {
                                scrubbing = false; listenFrom(songMs, "drag")
                            } else AppLogger.i(TAG, "drag: $grip, part $selectionStartMs-$selectionEndMs ms")
                        })
                }
                // A timeline: left to right in every language.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    val shown = if (isPlaying || isPreviewLoading || scrubbing) songMs else selectionStartMs
                    Row(Modifier.padding(top = 14.dp)) {
                        Text(
                            TimeFormatUtils.formatTimeInput(shown), Modifier.alignByBaseline(),
                            style = tnum.copy(fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold),
                            maxLines = 1, softWrap = false, color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "  /  " + length(totalDurationMs), Modifier.alignByBaseline(),
                            style = tnum.copy(fontSize = 15.sp), maxLines = 1, softWrap = false,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        MarkButton(
                            stringResource(R.string.ringtones_trim_start_here),
                            isPlaying && songMs <= totalDurationMs - PartMarks.SHORTEST, Modifier.weight(1f)
                        ) { markHere(end = false) }
                        FilledIconButton(
                            onClick = {
                                AppLogger.i(TAG, "tap: play the part (playing=$isPlaying)")
                                if (isPlaying) stopPreview() else playPreview(selectionStartMs, selectionEndMs)
                            },
                            modifier = Modifier.size(56.dp)
                        ) {
                            when {
                                isPreviewLoading -> CircularProgressIndicator(
                                    Modifier.size(24.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary
                                )
                                isPlaying -> Icon(Icons.Default.Stop, stringResource(R.string.content_desc_stop))
                                else -> Icon(Icons.Default.PlayArrow, stringResource(R.string.content_desc_play_preview))
                            }
                        }
                        MarkButton(
                            stringResource(R.string.ringtones_trim_end_here),
                            isPlaying && marks.canEndAt(songMs, maxDurationMs), Modifier.weight(1f)
                        ) { markHere(end = true) }
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TimeSteps(stringResource(R.string.ringtones_trim_start), selectionStartMs, Modifier.weight(1f), { setStart(selectionStartMs + it) }) {
                            stopPreview(); typeMark = false
                        }
                        TimeSteps(stringResource(R.string.ringtones_trim_end), selectionEndMs, Modifier.weight(1f), { setEnd(selectionEndMs + it) }) {
                            stopPreview(); typeMark = true
                        }
                    }
                }
                // Ends where the clock's room or the song itself ends
                val most = min(maxDurationMs, totalDurationMs).coerceAtLeast(PartMarks.SHORTEST + 1)
                val used = (selectionDurationMs * 100 / maxDurationMs.coerceAtLeast(1)).coerceIn(1, 100).toInt()
                Row(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                    Text(
                        length(selectionDurationMs), Modifier.alignByBaseline(),
                        style = tnum.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold), maxLines = 1
                    )
                    Text(
                        " " + stringResource(R.string.ringtones_trim_of_max, length(maxDurationMs)),
                        Modifier.weight(1f).alignByBaseline(), style = tnum.copy(fontSize = 13.sp), maxLines = 1,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.ringtones_trim_used, used), Modifier.alignByBaseline(),
                        style = tnum.copy(fontSize = 13.sp), maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val room = (most - PartMarks.SHORTEST).toFloat() // the bar goes from the shortest part (0) to the longest (1)
                Slider(
                    value = ((selectionDurationMs - PartMarks.SHORTEST) / room).coerceIn(0f, 1f),
                    onValueChange = {
                        stopPreview(); marks = marks.withLength(PartMarks.SHORTEST + (it * room).toLong(), maxDurationMs, totalDurationMs)
                    },
                    onValueChangeFinished = { AppLogger.i(TAG, "length bar: part $selectionStartMs-$selectionEndMs ms, $used% of $maxDurationMs ms") },
                    modifier = Modifier.fillMaxWidth()
                )
                if (!isValidSize) {
                    Text(
                        stringResource(R.string.ringtones_trim_too_long, length(maxDurationMs)),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
                    )
                } else if (sendSpeed != null) {
                    Text(
                        stringResource(
                            R.string.ringtones_trim_sending_time,
                            sendingTime(estimatedSize / sendSpeed + estimatedSize / SendTime.CHECK + 4)
                        ),
                        style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (formats.isNotEmpty() || channelCount > 1) {
                    Spacer(Modifier.height(16.dp))
                    if (formats.isNotEmpty()) SettingCard(
                        stringResource(R.string.ringtones_format),
                        subtitle = if (picked == null) stringResource(R.string.ringtones_format_automatic_value, format.label) else format.label,
                        onClick = { pickFormat = true }
                    )
                    if (channelCount > 1) SettingCard(
                        stringResource(R.string.channel_mode_label),
                        subtitle = sides.first { it.first == selectedChannelMode }.second,
                        onClick = { pickSide = true }
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    stopPreview()
                    AppLogger.i(
                        TAG, "send: from $selectionStartMs ms, $selectionDurationMs ms, $selectedChannelMode, " +
                            "$format (${if (picked == null) "automatic" else "chosen"}), $estimatedSize of $limit bytes"
                    )
                    onConfirm(selectionStartMs, selectionDurationMs, selectedChannelMode, format)
                },
                enabled = canSend && !isLoading && isValidSize
            ) { Text(stringResource(R.string.ringtones_send)) }
        },
        dismissButton = {
            TextButton(onClick = { stopPreview(); onDismiss() }) { Text(stringResource(R.string.cancel)) }
            if (onSave != null) TextButton(
                onClick = {
                    stopPreview()
                    AppLogger.i(TAG, "save on the phone: from $selectionStartMs ms, $selectionDurationMs ms, $selectedChannelMode, $format")
                    onSave(selectionStartMs, selectionDurationMs, selectedChannelMode, format)
                },
                enabled = !isLoading && isValidSize
            ) { Text(stringResource(R.string.save)) }
        }
    )

    if (pickFormat) {
        FormatDialog(
            formats = formats,
            picked = picked,
            upTo = { stringResource(R.string.ringtones_format_up_to, length(it.longestMs(limit))) },
            onDismiss = { pickFormat = false }
        ) { f ->
            pickFormat = false
            stopPreview(); onFormat(f); AppLogger.i(TAG, "ringtone format=${f?.name ?: "automatic"}")
        }
    }
    if (pickSide) {
        ChoiceDialog(stringResource(R.string.channel_mode_label), sides, selectedChannelMode, onDismiss = { pickSide = false }) {
            pickSide = false
            stopPreview(); selectedChannelMode = it; AppLogger.i(TAG, "stereo side=$it")
        }
    }
    typeMark?.let { end ->
        var typed by remember { mutableStateOf(TimeFormatUtils.formatTimeInput(if (end) selectionEndMs else selectionStartMs)) }
        val at = TimeFormatUtils.parseTimeInput(typed.trim())
        AlertDialog(
            onDismissRequest = { typeMark = null },
            title = { Text(stringResource(if (end) R.string.ringtones_trim_end else R.string.ringtones_trim_start)) },
            text = {
                OutlinedTextField(
                    typed, { typed = it }, singleLine = true, isError = at == null, modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text(stringResource(R.string.ringtones_trim_example, "1:23.5")) },
                    textStyle = TextStyle(fontSize = 22.sp, textAlign = TextAlign.Center, textDirection = TextDirection.Ltr)
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        typeMark = null
                        AppLogger.i(TAG, "${if (end) "end" else "start"} typed: $typed")
                        at?.let { if (end) setEnd(it) else setStart(it) }
                    },
                    enabled = at != null
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { typeMark = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
}

/** An estimate in words, so it isn't taken for a place in the song: "40 sec", "5 min". */
@Composable
private fun sendingTime(seconds: Double): String {
    if (seconds < 55) {
        val s = ((seconds / 10).roundToLong() * 10).coerceAtLeast(10).toInt()
        return pluralStringResource(R.plurals.ringtones_about_seconds, s, s)
    }
    val m = (seconds / 60).roundToLong().toInt()
    return pluralStringResource(R.plurals.ringtones_about_minutes, m, m)
}

/** Automatic first, then what the clock plays, each with how long a part can be. */
@Composable
private fun FormatDialog(
    formats: List<RingFormat>,
    picked: RingFormat?,
    upTo: @Composable (RingFormat) -> String,
    onDismiss: () -> Unit,
    onSelect: (RingFormat?) -> Unit,
) {
    val options: List<Triple<RingFormat?, String, String>> =
        listOf(Triple(null, stringResource(R.string.ringtones_format_automatic), stringResource(R.string.ringtones_format_best))) +
            formats.map { Triple(it, it.label, upTo(it)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ringtones_format)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { (f, label, sub) ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = f == picked, role = Role.RadioButton) { onSelect(f) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = f == picked, onClick = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(label)
                            Text(sub, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

/** Marks the place that is playing; grey while nothing plays or the part can't begin or end there. */
@Composable
private fun MarkButton(name: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(
        onClick, modifier.height(44.dp), enabled = enabled,
        contentPadding = PaddingValues(horizontal = 4.dp),
        border = BorderStroke(1.dp, if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
    ) {
        Text(name, maxLines = 1, softWrap = false)
    }
}

/** A name over its time between two small steps; the time can be typed. */
@Composable
private fun TimeSteps(name: String, ms: Long, modifier: Modifier, step: (Long) -> Unit, type: () -> Unit) {
    Surface(
        modifier, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                name, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ step(-200) }, Modifier.size(34.dp, 48.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowLeft, name + ", " + stringResource(R.string.content_desc_rewind),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Box(
                    Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = type),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        TimeFormatUtils.formatTimeInput(ms), maxLines = 1, softWrap = false,
                        style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    )
                }
                IconButton({ step(200) }, Modifier.size(34.dp, 48.dp)) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight, name + ", " + stringResource(R.string.content_desc_fast_forward),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * The wave of the whole song with the chosen part. An edge can be dragged; inside the part a drag moves the
 * place to listen from; outside, it moves the whole part. A tap plays from that place.
 */
@Composable
private fun WaveformView(
    modifier: Modifier = Modifier,
    waveform: FloatArray,
    totalDurationMs: Long,
    selectionStartMs: Long,
    selectionDurationMs: Long,
    playingMs: Long? = null,
    onTap: (atMs: Long) -> Unit,
    onGrab: (WaveGrip) -> Unit,
    onDrag: (WaveGrip, atMs: Long, movedMs: Long) -> Unit,
    onDrop: (WaveGrip) -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    val unselectedColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.3f)
    val backgroundColor = MaterialTheme.colorScheme.surfaceVariant
    val playheadColor = MaterialTheme.colorScheme.onSurface
    val part by rememberUpdatedState(selectionStartMs to selectionStartMs + selectionDurationMs)
    val tap by rememberUpdatedState(onTap)
    val grab by rememberUpdatedState(onGrab)
    val drag by rememberUpdatedState(onDrag)
    val drop by rememberUpdatedState(onDrop)
    var held by remember { mutableStateOf<WaveGrip?>(null) }
    val measurer = rememberTextMeasurer()

    Box(
        modifier = modifier
            .background(backgroundColor)
            .pointerInput(totalDurationMs) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (size.width == 0 || totalDurationMs <= 0) return@awaitEachGesture
                    val msPerPx = totalDurationMs.toFloat() / size.width
                    fun at(x: Float) = (x * msPerPx).toLong().coerceIn(0L, totalDurationMs)
                    val grip = WaveGrip.at(down.position.x, part.first / msPerPx, part.second / msPerPx, 24.dp.toPx(), size.width.toFloat())
                    val slop = awaitHorizontalTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                    if (slop == null) { // lifted without a drag, or the page is being scrolled
                        val last = currentEvent.changes.firstOrNull { it.id == down.id }
                        if (last != null && !last.pressed && !last.isConsumed) tap(at(down.position.x))
                        return@awaitEachGesture
                    }
                    held = grip
                    grab(grip)
                    drag(grip, at(slop.position.x), 0)
                    horizontalDrag(slop.id) { change ->
                        drag(grip, at(change.position.x), ((change.position.x - slop.position.x) * msPerPx).toLong())
                        change.consume()
                    }
                    held = null
                    drop(grip)
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val barWidth = size.width / waveform.size
            val centerY = size.height / 2
            val startFraction = if (totalDurationMs > 0) selectionStartMs.toFloat() / totalDurationMs else 0f
            val endFraction = if (totalDurationMs > 0) (selectionStartMs + selectionDurationMs).toFloat() / totalDurationMs else 1f

            waveform.forEachIndexed { index, amplitude ->
                val x = index * barWidth
                val position = index.toFloat() / waveform.size
                val barColor = if (position in startFraction..endFraction) primaryColor else unselectedColor
                val barHeight = (amplitude * size.height * 0.9f).coerceAtLeast(4f)
                drawRect(barColor, Offset(x, centerY - barHeight / 2), Size(barWidth * 0.85f, barHeight))
            }

            val startX = startFraction * size.width
            val endX = endFraction * size.width
            drawRect(Color.Black.copy(alpha = 0.4f), Offset(0f, 0f), Size(startX, size.height))
            drawRect(Color.Black.copy(alpha = 0.4f), Offset(endX, 0f), Size(size.width - endX, size.height))
            drawRect(primaryColor, Offset(startX, 0f), Size(endX - startX, size.height), style = Stroke(width = 3f))

            // Something to hold on both edges, inside the part
            val w = min(10.dp.toPx(), (endX - startX) / 3)
            for (x in listOf(startX, endX - w)) {
                drawRoundRect(primaryColor, Offset(x, 0f), Size(w, size.height), CornerRadius(w / 2))
                drawLine(onPrimary, Offset(x + w / 2, size.height * 0.4f), Offset(x + w / 2, size.height * 0.6f), 2.dp.toPx(), StrokeCap.Round)
            }

            // The time at an edge, only while it is dragged
            if (held == WaveGrip.START || held == WaveGrip.END) {
                val end = held == WaveGrip.END
                val text = measurer.measure(
                    TimeFormatUtils.formatTimeInput(if (end) selectionStartMs + selectionDurationMs else selectionStartMs),
                    TextStyle(color = onPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFeatureSettings = "tnum")
                )
                val bw = text.size.width + 16.dp.toPx()
                val bh = text.size.height + 6.dp.toPx()
                val at = Offset(
                    (if (end) endX - bw - w - 4.dp.toPx() else startX + w + 4.dp.toPx()).coerceIn(4.dp.toPx(), (size.width - bw - 4.dp.toPx()).coerceAtLeast(4.dp.toPx())),
                    6.dp.toPx()
                )
                drawRoundRect(primaryColor, at, Size(bw, bh), CornerRadius(bh / 2))
                drawText(text, topLeft = Offset(at.x + 8.dp.toPx(), at.y + 3.dp.toPx()))
            }

            playingMs?.let {
                val x = it.toFloat() / totalDurationMs.coerceAtLeast(1) * size.width
                drawLine(playheadColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 4f)
            }
        }
    }
}
