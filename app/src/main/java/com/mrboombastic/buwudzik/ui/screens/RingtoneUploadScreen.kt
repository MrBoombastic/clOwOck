package com.mrboombastic.buwudzik.ui.screens

import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.audio.AudioConverter
import com.mrboombastic.buwudzik.audio.AudioTrimmerDialog
import com.mrboombastic.buwudzik.audio.ChannelMode
import com.mrboombastic.buwudzik.audio.PhoneWav
import com.mrboombastic.buwudzik.audio.RingFile
import com.mrboombastic.buwudzik.audio.RingFormat
import com.mrboombastic.buwudzik.audio.getAudioInfo
import com.mrboombastic.buwudzik.data.RingFolder
import com.mrboombastic.buwudzik.data.SettingsRepository
import com.mrboombastic.buwudzik.device.BleConstants
import com.mrboombastic.buwudzik.device.PvvxDeviceController
import com.mrboombastic.buwudzik.device.RingtoneInfo
import com.mrboombastic.buwudzik.ui.components.ConfirmDialog
import com.mrboombastic.buwudzik.ui.components.CustomSnackbarHost
import com.mrboombastic.buwudzik.ui.components.JobProgressDialog
import com.mrboombastic.buwudzik.ui.components.NavCard
import com.mrboombastic.buwudzik.ui.components.SectionHeader
import com.mrboombastic.buwudzik.ui.components.SettingCard
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.components.UnavailableNote
import com.mrboombastic.buwudzik.ui.components.rowClick
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.utils.FileDownloadUtils
import com.mrboombastic.buwudzik.utils.SongName
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import com.mrboombastic.buwudzik.viewmodels.UploadEvent
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "RingtoneUpload"

/** Room for a ringtone on every clock seen so far; used only for cutting before any clock was connected. */
private const val USUAL_ROOM = 900_000L
private const val MINE = "mine:"

/** Where Android's folder window opens the first time. */
private val MUSIC: Uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music")

data class OnlineRingtone(
    val name: String, val url: String, val signature: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as OnlineRingtone
        return name == other.name && url == other.url && signature.contentEquals(other.signature)
    }

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + url.hashCode()
        result = 31 * result + signature.contentHashCode()
        return result
    }

    val hex: String get() = signature.joinToString("") { "%02x".format(it) }
}

@Composable
fun RingtoneUploadScreen(navController: NavController, viewModel: MainViewModel) {
    val context = LocalContext.current
    val res = LocalResources.current
    val settings by viewModel.deviceSettings.collectAsState()
    val isBusy by viewModel.isBusy.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val repository = remember { SettingsRepository(context) }
    val audioConverter = remember { AudioConverter(context) }
    val connectedNow by viewModel.deviceConnected.collectAsState()
    val isUploading by viewModel.isUploading.collectAsState()
    val isConverting by viewModel.isConverting.collectAsState()
    val clockPlaying by viewModel.clockPlaying.collectAsState()
    val clockRingName by viewModel.ringtoneName.collectAsState()
    val clockRingInfo by viewModel.ringtoneInfo.collectAsState()
    val clockSt by viewModel.clockStatus.collectAsState()

    var ringtoneBaseUrl by remember { mutableStateOf(repository.ringtoneBaseUrl) }

    // ---- what the clock takes ----
    var room by remember { mutableLongStateOf(0L) }
    var clockFormats by remember { mutableStateOf<List<RingFormat>>(emptyList()) }
    var chosenFormat by remember { mutableStateOf(RingFormat.of(repository.ringtoneFormat)) }
    LaunchedEffect(connectedNow) {
        if (connectedNow && !viewModel.originalFirmware && room == 0L) {
            viewModel.clockAction({
                val r = ringtoneRoom(viewModel.clockVersion())
                clockFormats = r.second; room = r.first
                repository.lastRingRoom = room; repository.lastRingFormats = clockFormats.map { it.name }
            }) { r -> AppLogger.i(TAG, "room for a ringtone: $room bytes, formats $clockFormats ${r.exceptionOrNull()?.message ?: ""}") }
        }
    }
    val best16 = RingFormat.G722.takeIf { it in clockFormats || clockFormats.isEmpty() && it.name in repository.lastRingFormats } ?: RingFormat.ADPCM16

    // Away from the clock a part can still be cut and kept: then the room and formats of the clock used last count.
    // (The link can drop while a file is chosen; sending connects again by itself, so a clock seen on this page counts.)
    var seen by remember { mutableStateOf(false) }
    LaunchedEffect(connectedNow) { if (connectedNow) seen = true }
    val away = !connectedNow && !seen
    val roomNow = if (away) repository.lastRingRoom.takeIf { it > 0 } ?: USUAL_ROOM else room
    val original = !away && viewModel.originalFirmware
    val formatsNow = if (away) repository.lastRingFormats.mapNotNull { RingFormat.of(it) } else clockFormats
    val modified = !original && roomNow > 0
    val automatic = when {
        original -> listOf(RingFormat.PCM8)
        !modified -> listOf(if (repository.ringtoneHighQuality) RingFormat.ADPCM16 else RingFormat.ADPCM8)
        !repository.ringtoneHighQuality -> listOf(RingFormat.ADPCM8, RingFormat.ADPCM6, RingFormat.ADPCM5)
        else -> listOf(best16, RingFormat.ADPCM12, RingFormat.ADPCM10, RingFormat.ADPCM8, RingFormat.ADPCM6, RingFormat.ADPCM5)
    }

    val namesOnClock = !viewModel.originalFirmware && (clockSt?.format ?: 0) >= 24
    val currentSignature = settings?.ringtoneSignature

    var trimUri by remember { mutableStateOf<Uri?>(null) }
    var isDownloading by remember { mutableStateOf(false) }
    var isLoadingManifest by remember { mutableStateOf(false) }
    val isTransferInProgress = isUploading || isConverting
    val busy = isTransferInProgress || isDownloading

    fun message(text: String, long: Boolean = true) {
        scope.launch { snackbar.showSnackbar(text, duration = if (long) SnackbarDuration.Long else SnackbarDuration.Short) }
    }

    // A dimmed/locked screen pauses the activity, which would drop the BLE link mid-transfer.
    val view = LocalView.current
    DisposableEffect(isTransferInProgress) {
        view.keepScreenOn = isTransferInProgress
        onDispose { view.keepScreenOn = false }
    }
    BackHandler(enabled = isTransferInProgress) { message(res.getString(R.string.upload_in_progress_msg)) }

    LaunchedEffect(Unit) {
        viewModel.uploadEvents.collect { event ->
            when (event) {
                is UploadEvent.Success -> snackbar.showSnackbar(event.message, duration = SnackbarDuration.Short)
                is UploadEvent.Error -> snackbar.showSnackbar(event.message, duration = SnackbarDuration.Long)
            }
        }
    }

    // ---- phone playback ----
    var playingName by remember { mutableStateOf<String?>(null) }
    val player = remember { arrayOfNulls<MediaPlayer>(1) }
    fun stopPhonePreview() {
        try { player[0]?.stop() } catch (_: Exception) {}
        player[0]?.release(); player[0] = null; playingName = null
    }
    fun playFile(file: File, key: String) {
        stopPhonePreview()
        player[0] = MediaPlayer().apply {
            setDataSource(file.path)
            setOnCompletionListener { stopPhonePreview() }
            prepare(); start()
        }
        playingName = key
    }
    DisposableEffect(Unit) {
        onDispose {
            viewModel.stopOnClock("page left")
            stopPhonePreview()
        }
    }

    // ---- ready-made ringtones from the online list ----
    var onlineRingtones by remember { mutableStateOf<List<OnlineRingtone>>(emptyList()) }
    LaunchedEffect(ringtoneBaseUrl) {
        isLoadingManifest = true
        try {
            val manifest = withContext(Dispatchers.IO) { FileDownloadUtils.downloadFile(ringtoneBaseUrl) }
            val json = org.json.JSONObject(String(manifest).trim())
            val found = mutableListOf<OnlineRingtone>()
            json.keys().forEach { hexKey ->
                try {
                    val o = json.getJSONObject(hexKey)
                    val wav = o.optString("wav", "")
                    if (wav.isNotEmpty()) found.add(
                        OnlineRingtone(
                            name = o.optString("name", res.getString(R.string.ringtones_unnamed)), url = wav,
                            signature = hexKey.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
                        )
                    )
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Failed to parse ringtone entry for $hexKey: ${e.message}")
                }
            }
            onlineRingtones = found
            AppLogger.d(TAG, "Loaded ${found.size} ringtones from JSON manifest")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLogger.e(TAG, "Failed to load ringtones from $ringtoneBaseUrl: ${e.message}")
            onlineRingtones = emptyList()
            message(res.getString(R.string.error_manifest_load_failed, e.message ?: ""))
        } finally {
            isLoadingManifest = false
        }
    }

    /** The ready-made sound as a WAV file in the cache: downloaded once, then reused for listening and sending. */
    suspend fun readyFile(r: OnlineRingtone): File = withContext(Dispatchers.IO) {
        val file = File(File(context.cacheDir, "rings").apply { mkdirs() }, "${r.hex}.wav")
        if (file.length() > 44) return@withContext file
        var wav = FileDownloadUtils.downloadFile(r.url)
        // Some servers answer with the manifest itself (404s or root queries): look the sound up in it.
        if (wav.isNotEmpty() && wav[0].toInt().toChar() == '{') {
            val json = org.json.JSONObject(String(wav))
            val real = if (json.has(r.hex)) json.getJSONObject(r.hex).getString("wav") else
                throw IOException("Could not find ringtone entry in manifest for signature ${r.hex}")
            wav = FileDownloadUtils.downloadFile(real)
        }
        val header = String(wav.take(4).toByteArray())
        if (header != "RIFF") throw IOException("Invalid WAV file. Header: '$header'")
        file.writeBytes(wav)
        file
    }

    fun playReady(r: OnlineRingtone) {
        viewModel.stopOnClock("phone plays")
        if (playingName == r.name) { stopPhonePreview(); return }
        stopPhonePreview()
        scope.launch {
            isDownloading = true
            try {
                playFile(readyFile(r), r.name)
                AppLogger.i(TAG, "phone preview: ${r.name}")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.w(TAG, "phone preview failed: ${e.message}"); stopPhonePreview()
                message(res.getString(R.string.error_download_failed))
            } finally {
                isDownloading = false
            }
        }
    }

    // ---- sending ----
    /** The name a file shows, without its ending. */
    fun titleOf(u: Uri): String? = (try {
        context.contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) { null } ?: u.lastPathSegment)?.substringAfterLast('/')?.substringBeforeLast('.')?.replace('_', ' ')?.trim()?.takeIf { it.isNotEmpty() }

    fun convertAndUpload(uri: Uri, startMs: Long, durationMs: Long, channelMode: ChannelMode, format: RingFormat, targetSignature: ByteArray, name: String?) {
        val formatsThen = clockFormats
        val uploadComplete = res.getString(R.string.upload_complete)
        val uploadFailed = res.getString(R.string.upload_failed)
        val connectFirst = res.getString(R.string.connect_first_msg)
        // Runs in the ViewModel scope on purpose: leaving the screen must not cancel a transfer in flight.
        viewModel.stopOnClock("sending")
        viewModel.runDeviceOperation {
            viewModel.beginUpload()
            try {
                viewModel.setConverting(true)
                AppLogger.d(TAG, "Converting: start=${startMs}ms, dur=${durationMs}ms, mode=$channelMode")
                // Modified firmware: the format's rate and no padding (its container gives the exact length).
                // The original firmware keeps its 8 kHz format with the end marker.
                val isModified = !viewModel.originalFirmware
                val tune = repository.ringtoneSpeakerTuning
                val uploadRate = if (isModified) format.rate else 8000
                val result = withContext(Dispatchers.IO) {
                    audioConverter.convertToPcm(
                        uri, startMs = startMs, durationMs = durationMs, channelMode = channelMode,
                        targetRate = uploadRate, speakerTuning = tune, liftHighs = isModified && format.liftHighs,
                        onProgress = { viewModel.updateUploadProgress(1, it * 0.6f) }
                    )
                }
                AppLogger.i(TAG, "sound: ${if (isModified) format else "original"}, $uploadRate Hz, tuned for the clock speaker: $tune")
                val pcmData = if (isModified) result.pcmData else audioConverter.addPadding(result.pcmData)
                val pcm16 = if (isModified) result.pcm16 else null
                viewModel.updateUploadProgress(1, 0.7f)
                viewModel.setConverting(false)

                // Picking a file opens a system activity, which can drop the BLE link; make sure it is back.
                if (!viewModel.ensureConnected()) {
                    viewModel.sendUploadEvent(UploadEvent.Error(connectFirst))
                    return@runDeviceOperation
                }
                viewModel.awaitClockRead() // the clock can't answer reads while it takes a ringtone
                viewModel.uploadBytes = pcm16?.let { format.size(it.size.toLong()) } ?: pcmData.size.toLong()
                val pvvx = viewModel.deviceController as? PvvxDeviceController
                val success = if (pvvx != null && pcm16 != null) {
                    pvvx.uploadRingtone16(pcm16, targetSignature, format) { step, part ->
                        viewModel.updateUploadProgress(step, if (step == 1) 0.7f + 0.3f * part else part)
                    }
                } else viewModel.deviceController.uploadAudio(audioData = pcmData, signature = targetSignature, sampleRate = uploadRate) {
                    viewModel.updateUploadProgress(2, it)
                }

                if (success) {
                    if (pvvx != null && viewModel.clockVersion() >= 24) {
                        try {
                            // A clock without this format got plain 8-bit.
                            val sent = if (format in formatsThen || formatsThen.isEmpty()) format else RingFormat.PCM8
                            pvvx.writeRingtoneName(name ?: "", sent)
                            viewModel.setRingtoneName(name)
                            pvvx.writeRingtoneTuned(tune) // older firmware just keeps it
                            viewModel.setRingtoneInfo(RingtoneInfo(uploadRate / 1000, tune, sent))
                            AppLogger.i(TAG, "saved on the clock: name ${name ?: "(none)"}, $sent, $uploadRate Hz, tuned=$tune")
                        } catch (e: Exception) {
                            AppLogger.w(TAG, "ringtone name not saved: ${e.message}")
                        }
                    }
                    viewModel.sendUploadEvent(UploadEvent.Success(uploadComplete))
                    viewModel.reloadDeviceSettings()
                } else {
                    viewModel.sendUploadEvent(UploadEvent.Error(uploadFailed))
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "not sent: ${e.message ?: e.javaClass.simpleName}")
                viewModel.sendUploadEvent(UploadEvent.Error(e.message ?: uploadFailed))
            } finally {
                viewModel.endUpload()
            }
        }
    }

    /** A ready-made sound is short and converted already: straight to the clock, no window for choosing a part. */
    fun sendReady(r: OnlineRingtone) {
        if (busy) return
        AppLogger.i(TAG, "tap: send ready-made ${r.name}")
        stopPhonePreview()
        scope.launch {
            isDownloading = true
            try {
                val uri = Uri.fromFile(readyFile(r))
                val duration = getAudioInfo(context, uri).durationMs.takeIf { it > 0 } ?: throw IOException("no sound")
                // The best format for short sounds.
                val format = when {
                    viewModel.originalFirmware -> RingFormat.PCM8
                    repository.ringtoneHighQuality -> best16
                    else -> RingFormat.ADPCM8
                }
                AppLogger.i(TAG, "ready-made sound: ${r.name}, $duration ms, $format")
                convertAndUpload(uri, 0L, duration, ChannelMode.MIX, format, r.signature, r.name)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.w(TAG, "ready-made sound: ${e.message}")
                message(e.message ?: res.getString(R.string.error_download_failed))
            } finally {
                isDownloading = false
            }
        }
    }

    // ---- the user's own ringtones on the phone ----
    val folder = remember { RingFolder(context, repository) }
    var mine by remember { mutableStateOf<List<RingFolder.Ring>?>(emptyList()) }
    var folderName by remember { mutableStateOf(folder.label) }
    var savingLabel by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf<Float?>(null) } // how much of the job is done
    var afterFolder by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun refresh() { scope.launch { mine = folder.list(); folderName = folder.label } }
    // Files can be added or removed in another app meanwhile; the list address can change in the settings.
    LifecycleResumeEffect(Unit) {
        refresh()
        repository.ringtoneBaseUrl.let { if (it != ringtoneBaseUrl) ringtoneBaseUrl = it }
        onPauseOrDispose { }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val next = afterFolder; afterFolder = null
        if (uri == null) { AppLogger.i(TAG, "no folder chosen"); return@rememberLauncherForActivityResult }
        try { folder.choose(uri); refresh(); next?.invoke() } catch (e: Exception) {
            AppLogger.w(TAG, "folder not taken: ${e.javaClass.simpleName}"); message(res.getString(R.string.ringtones_failed))
        }
    }
    fun withFolder(then: () -> Unit) {
        if (folder.chosen && mine != null) { then(); return }
        afterFolder = then
        viewModel.keepLinkThroughPause = true
        folderPicker.launch(MUSIC)
    }

    /** The finished ringtone, as it would be sent: cut, tuned and in the chosen format. */
    fun savePart(uri: Uri, startMs: Long, durationMs: Long, side: ChannelMode, format: RingFormat) = withFolder {
        AppLogger.i(TAG, "save on the phone: $startMs ms, $durationMs ms, $format")
        savingLabel = res.getString(R.string.ringtones_saving); saving = 0f
        val most = if (modified) roomNow else BleConstants.MAX_AUDIO_SIZE.toLong() + RingFile.HEADER
        val tune = repository.ringtoneSpeakerTuning
        val lift = modified && format.liftHighs
        val unnamed = res.getString(R.string.ringtones_unnamed)
        viewModel.launchTask {
            val ok = try {
                val name = withContext(Dispatchers.IO) { titleOf(uri) }?.let { SongName.clean(it) } ?: unnamed
                val ring = withContext(Dispatchers.IO) {
                    val x = audioConverter.convertToPcm(uri, startMs, durationMs, side, format.rate, speakerTuning = tune, liftHighs = lift, onProgress = { saving = it * 0.9f })
                    RingFile.of(format, x.pcm16 ?: throw IOException("no sound"), most, name, tune)
                }
                folder.save(ring)
                true
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.w(TAG, "not saved: ${e.javaClass.simpleName} ${e.message}"); false
            } finally { saving = null }
            refresh()
            message(res.getString(if (ok) R.string.ringtones_saved else R.string.ringtones_not_saved))
        }
    }

    fun playMine(r: RingFolder.Ring) {
        viewModel.stopOnClock("phone plays")
        if (playingName == MINE + r.uri) { stopPhonePreview(); return }
        stopPhonePreview()
        scope.launch {
            try {
                val ring = folder.open(r) ?: run { message(res.getString(R.string.ringtones_damaged)); return@launch }
                val x = withContext(Dispatchers.Default) { ring.samples() } ?: return@launch
                val file = File(context.cacheDir, "listen.wav")
                withContext(Dispatchers.IO) { file.writeBytes(PhoneWav.bytes(x, ring.rate)) }
                playFile(file, MINE + r.uri)
                AppLogger.i(TAG, "phone plays one of the user's own: ${r.format}")
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.w(TAG, "the user's own not played: ${e.message}"); stopPhonePreview(); message(res.getString(R.string.ringtones_failed))
            }
        }
    }

    /** The user's own ringtone from the clock into the folder, exactly as it is there. */
    fun backUp() = withFolder {
        AppLogger.i(TAG, "back up the clock's ringtone")
        viewModel.stopOnClock("copying the ringtone"); stopPhonePreview()
        savingLabel = res.getString(R.string.ringtones_copying); saving = 0f
        val unnamed = res.getString(R.string.ringtones_unnamed)
        viewModel.launchTask {
            val said = try {
                if (!viewModel.ensureConnected()) res.getString(R.string.connect_first_msg)
                else viewModel.exclusive(dropLink = false) {
                    val name = viewModel.ringtoneName.value?.takeIf { it.isNotBlank() } ?: unnamed
                    val info = viewModel.ringtoneInfo.value
                    val sound = viewModel.clock.readRingtoneSound { saving = it }
                    if (sound == null) res.getString(R.string.ringtones_no_own)
                    else {
                        folder.save(RingFile(sound, name, info.format?.mark ?: 0, info.tuned))
                        res.getString(R.string.ringtones_saved)
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                AppLogger.w(TAG, "ringtone not backed up: ${e.javaClass.simpleName} ${e.message}")
                res.getString(R.string.ringtones_not_copied)
            } finally { saving = null }
            refresh()
            message(said)
        }
    }

    /** Sends a saved ringtone exactly as it is. */
    fun sendMine(r: RingFolder.Ring) {
        stopPhonePreview()
        val damaged = res.getString(R.string.ringtones_damaged)
        val needsPlus = res.getString(R.string.needs_plus_firmware)
        val noRoom = res.getString(R.string.ringtones_too_long_for_clock)
        val noFormat = res.getString(R.string.ringtones_no_format)
        val uploadComplete = res.getString(R.string.upload_complete)
        val uploadFailed = res.getString(R.string.upload_failed)
        val connectFirst = res.getString(R.string.connect_first_msg)
        val isOriginal = viewModel.originalFirmware
        val formatsThen = clockFormats
        val roomThen = room
        viewModel.stopOnClock("sending")
        viewModel.runDeviceOperation {
            viewModel.beginUpload()
            try {
                val ring = folder.open(r)
                val problem = when {
                    ring == null -> damaged
                    // The original firmware has one format and about 12 seconds.
                    isOriginal -> if (ring.codec != 1 || ring.rate != 8000) needsPlus else if (ring.data().size > BleConstants.MAX_AUDIO_SIZE) noRoom else null
                    formatsThen.none { it.codec == ring.codec } -> noFormat
                    ring.sound.size - 24 > roomThen -> noRoom
                    else -> null
                }
                if (problem != null || ring == null) {
                    AppLogger.w(TAG, "saved ringtone not sent: in order=${ring != null}")
                    viewModel.sendUploadEvent(UploadEvent.Error(problem ?: damaged)); return@runDeviceOperation
                }
                if (!viewModel.ensureConnected()) { viewModel.sendUploadEvent(UploadEvent.Error(connectFirst)); return@runDeviceOperation }
                viewModel.awaitClockRead()
                viewModel.uploadBytes = ring.sound.size.toLong()
                val sig = BleConstants.getCustomSlotSignature(currentSignature)
                if (isOriginal) {
                    val done = viewModel.deviceController.uploadAudio(audioConverter.addPadding(ring.data()), sig, 8000) { viewModel.updateUploadProgress(2, it) }
                    viewModel.sendUploadEvent(if (done) UploadEvent.Success(uploadComplete) else UploadEvent.Error(uploadFailed))
                    if (done) viewModel.reloadDeviceSettings()
                    return@runDeviceOperation
                }
                val clock = viewModel.clock
                clock.uploadRingFile(ring, sig) { step, part -> viewModel.updateUploadProgress(step, part) }
                try {
                    clock.writeRingtoneName(r.name, ring.format)
                    viewModel.setRingtoneName(r.name)
                    ring.tuned?.let { clock.writeRingtoneTuned(it) }
                    viewModel.setRingtoneInfo(RingtoneInfo(ring.rate / 1000, ring.tuned, ring.format))
                } catch (e: Exception) { AppLogger.w(TAG, "ringtone name not saved: ${e.message}") }
                viewModel.sendUploadEvent(UploadEvent.Success(uploadComplete))
                viewModel.reloadDeviceSettings()
            } catch (e: Exception) {
                AppLogger.w(TAG, "saved ringtone not sent: ${e.message}")
                viewModel.sendUploadEvent(UploadEvent.Error(uploadFailed))
            } finally { viewModel.endUpload() }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { trimUri = it }
    }

    trimUri?.let { uri ->
        AudioTrimmerDialog(
            uri = uri,
            // Modified firmware: the whole room of the clock's memory. The 12 s limit is the original firmware's.
            maxBytes = if (modified) roomNow else BleConstants.MAX_AUDIO_SIZE.toLong(),
            automatic = automatic,
            formats = if (modified) formatsNow else emptyList(),
            chosen = chosenFormat,
            sendSpeed = if (modified) repository.sendSpeed else null,
            onFormat = { chosenFormat = it; repository.ringtoneFormat = it?.name },
            canSend = !away,
            onSave = { startMs, durationMs, side, format ->
                trimUri = null
                savePart(uri, startMs, durationMs, side, format)
            },
            onConfirm = { startMs, durationMs, channelMode, format ->
                trimUri = null
                val name = titleOf(uri)?.let { SongName.clean(it) }
                convertAndUpload(uri, startMs, durationMs, channelMode, format, BleConstants.getCustomSlotSignature(currentSignature), name)
            },
            onDismiss = { trimUri = null }
        )
    }

    // ---- the page ----
    val current = onlineRingtones.firstOrNull {
        if (namesOnClock) clockRingName != null && (clockRingName == it.name || clockRingName == SongName.clean(it.name))
        else currentSignature != null && currentSignature.contentEquals(it.signature)
    }?.name
    var askSend by remember { mutableStateOf<OnlineRingtone?>(null) }
    var openMine by remember { mutableStateOf<RingFolder.Ring?>(null) }
    var renameMine by remember { mutableStateOf<RingFolder.Ring?>(null) }
    var deleteMine by remember { mutableStateOf<RingFolder.Ring?>(null) }
    val connectFirstShort = stringResource(R.string.connect_first)

    Scaffold(
        snackbarHost = { CustomSnackbarHost(snackbar) },
        topBar = {
            StandardTopBar(
                title = stringResource(R.string.ringtones_title),
                navController = navController,
                showProgress = isBusy || isTransferInProgress || isDownloading || isLoadingManifest,
                navigationEnabled = !isTransferInProgress
            )
        }
    ) { padding ->
        AdaptiveScreen(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier.fillMaxSize().padding(padding),
            columnModifier = Modifier.padding(horizontal = 16.dp).verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(8.dp))
            // What is on the clock now
            val onClock = when {
                viewModel.originalFirmware -> settings?.getRingtoneName() ?: stringResource(R.string.custom_ringtone_name)
                namesOnClock -> listOfNotNull(clockRingName ?: stringResource(R.string.ringtone_no_name), clockRingInfo.short(false)).joinToString(" · ")
                else -> settings?.getRingtoneName() ?: stringResource(R.string.custom_ringtone_name)
            }
            fun playClock() {
                AppLogger.i(TAG, "tap: play on the clock (playing=$clockPlaying)"); stopPhonePreview()
                if (viewModel.originalFirmware) settings?.let { st -> viewModel.deviceController.enqueueCommand { viewModel.deviceController.previewRingtone(st) } }
                else if (clockPlaying) viewModel.stopOnClock("tap") else viewModel.playOnClock(whole = true)
            }
            SettingCard(
                title = stringResource(R.string.ringtones_on_clock),
                subtitle = if (connectedNow) onClock else connectFirstShort,
                enabled = connectedNow && !busy,
                onClick = { playClock() },
            ) { PlayButton(clockPlaying, enabled = connectedNow && !busy) { playClock() } }

            val backUpWhy = when {
                !connectedNow -> connectFirstShort
                !namesOnClock -> stringResource(R.string.needs_plus_firmware)
                current != null -> stringResource(R.string.ringtones_ready_made_on_clock)
                else -> null
            }
            NavCard(
                title = stringResource(R.string.ringtones_back_up),
                subtitle = backUpWhy ?: stringResource(R.string.ringtones_back_up_desc),
                enabled = backUpWhy == null && !busy
            ) { backUp() }

            NavCard(
                title = stringResource(R.string.ringtones_choose_song),
                subtitle = stringResource(R.string.ringtones_from_phone),
                enabled = (away || viewModel.originalFirmware || room > 0) && !busy
            ) {
                AppLogger.i(TAG, "tap: choose a song")
                stopPhonePreview(); viewModel.stopOnClock("choosing a song")
                viewModel.keepLinkThroughPause = true
                filePicker.launch("audio/*")
            }

            // My ringtones
            SectionHeader(stringResource(R.string.ringtones_mine))
            mine?.forEach { r ->
                val length = "%d:%02d".format(r.ms / 60_000, r.ms / 1000 % 60)
                SettingCard(
                    title = r.name,
                    subtitle = r.format?.let { stringResource(R.string.ringtones_length_format, length, it) } ?: length,
                    enabled = !busy,
                    onClick = { openMine = r }
                ) { PlayButton(playingName == MINE + r.uri, enabled = !busy && r.plays) { playMine(r) } }
            }
            if (mine?.isEmpty() == true && folder.chosen) UnavailableNote(stringResource(R.string.ringtones_mine_empty))
            NavCard(
                title = stringResource(R.string.ringtones_folder),
                subtitle = when {
                    folderName == null -> stringResource(R.string.ringtones_folder_not_chosen)
                    mine == null -> stringResource(R.string.ringtones_folder_not_found)
                    else -> folderName
                },
                enabled = !busy
            ) {
                AppLogger.i(TAG, "tap: ringtones folder")
                viewModel.keepLinkThroughPause = true
                afterFolder = null
                folderPicker.launch(MUSIC)
            }

            // Ready-made
            SectionHeader(stringResource(R.string.ringtones_ready_made))
            when {
                isLoadingManifest && onlineRingtones.isEmpty() -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                onlineRingtones.isEmpty() -> SettingCard(
                    title = stringResource(R.string.no_ringtones_available),
                    subtitle = stringResource(R.string.check_repository_url)
                )
                else -> onlineRingtones.forEach { r ->
                    val isCurrent = current == r.name
                    SettingCard(
                        title = r.name,
                        subtitle = if (isCurrent) stringResource(R.string.ringtones_current) else null,
                        onClick = if (!isCurrent && connectedNow && !busy) ({ askSend = r }) else null,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (isCurrent) Icon(
                                Icons.Default.Check, contentDescription = stringResource(R.string.ringtones_current),
                                tint = MaterialTheme.colorScheme.primary
                            )
                            PlayButton(playingName == r.name, enabled = !isTransferInProgress) { playReady(r) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    askSend?.let { r ->
        ConfirmDialog(
            title = stringResource(R.string.ringtones_send_ask),
            text = r.name,
            confirm = stringResource(R.string.ringtones_send),
            onDismiss = { askSend = null }
        ) { askSend = null; sendReady(r) }
    }
    openMine?.let { r ->
        val actions = listOfNotNull(
            if (!away) "send" to stringResource(R.string.ringtones_send_to_clock) else null,
            "rename" to stringResource(R.string.ringtones_rename),
            "share" to stringResource(R.string.ringtones_share),
            "delete" to stringResource(R.string.ringtones_delete)
        )
        AlertDialog(
            onDismissRequest = { openMine = null },
            title = { Text(r.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    actions.forEach { (key, label) ->
                        Text(
                            label,
                            color = if (key == "delete") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier
                                .fillMaxWidth()
                                .rowClick {
                                    openMine = null
                                    AppLogger.i(TAG, "tap: $key one of the user's own (${r.format})")
                                    when (key) {
                                        "send" -> sendMine(r)
                                        "rename" -> renameMine = r
                                        "share" -> try {
                                            context.startActivity(
                                                Intent.createChooser(
                                                    Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                                                        .putExtra(Intent.EXTRA_STREAM, r.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null
                                                )
                                            )
                                        } catch (e: Exception) {
                                            AppLogger.w(TAG, "not shared: ${e.javaClass.simpleName}"); message(res.getString(R.string.ringtones_failed))
                                        }
                                        else -> deleteMine = r
                                    }
                                }
                                .padding(vertical = 14.dp)
                        )
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { openMine = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    renameMine?.let { r ->
        var typed by remember(r) { mutableStateOf(r.name) }
        AlertDialog(
            onDismissRequest = { renameMine = null },
            title = { Text(stringResource(R.string.ringtones_rename)) },
            text = { OutlinedTextField(typed, { typed = it.take(60) }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                TextButton(
                    onClick = {
                        renameMine = null
                        val name = typed.trim()
                        if (name != r.name) {
                            stopPhonePreview()
                            scope.launch { if (!folder.rename(r, name)) message(res.getString(R.string.ringtones_failed)); refresh() }
                        }
                    },
                    enabled = typed.isNotBlank()
                ) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { renameMine = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    deleteMine?.let { r ->
        ConfirmDialog(
            title = stringResource(R.string.ringtones_delete_ask),
            text = r.name,
            confirm = stringResource(R.string.ringtones_delete),
            danger = true,
            onDismiss = { deleteMine = null }
        ) {
            deleteMine = null
            stopPhonePreview()
            scope.launch { if (!folder.delete(r)) message(res.getString(R.string.ringtones_failed)); refresh() }
        }
    }
    saving?.let { JobProgressDialog(savingLabel, it) }
}

/** Play on the phone or on the clock; Stop while it plays. */
@Composable
private fun PlayButton(playing: Boolean, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled) {
        if (playing) Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.ringtones_stop), tint = MaterialTheme.colorScheme.primary)
        else Icon(Icons.Default.PlayArrow, contentDescription = stringResource(R.string.ringtones_play))
    }
}
