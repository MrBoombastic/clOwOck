package com.mrboombastic.buwudzik.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.device.PinAsk
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import kotlinx.coroutines.delay

/** Pop-ups shown over every page: ringtone sending, firmware jobs and the clock's PIN question. */
@Composable
fun ClockJobOverlays(viewModel: MainViewModel) {
    val sendingRing by viewModel.isUploading.collectAsState()
    if (sendingRing) {
        val step by viewModel.uploadStep.collectAsState()
        val part by viewModel.uploadProgress.collectAsState()
        var left by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(Unit) {
            while (true) {
                left = viewModel.uploadEndsAt.value?.let { (it - System.currentTimeMillis()).coerceAtLeast(1_000) }
                delay(200)
            }
        }
        // A new box for each step: the bar starts again from 0 instead of running backwards.
        key(step) { JobProgressDialog(ringtoneProgressText(step, left), part) }
    }

    val installing = viewModel.jobStep.intValue
    if (installing > 0) {
        var left by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(Unit) {
            while (true) {
                left = viewModel.jobEndsAt?.let { (it - System.currentTimeMillis()).coerceAtLeast(1_000) }
                delay(200)
            }
        }
        key(installing) {
            JobProgressDialog(
                installProgressText(installing, left.takeIf { installing == 2 }, viewModel.jobActivates.value),
                viewModel.jobProgress.floatValue, known = installing == 2
            )
        }
    } else if (viewModel.jobProgress.floatValue >= 0f) {
        JobProgressDialog(viewModel.jobLabel.value, viewModel.jobProgress.floatValue)
    }

    val pinAsk by viewModel.pinAsk.collectAsState()
    pinAsk?.let { ask ->
        val reason = when (ask) {
            PinAsk.NEEDED -> stringResource(R.string.pin_ask_needed)
            PinAsk.WRONG -> stringResource(R.string.pin_ask_wrong)
            PinAsk.WAIT -> stringResource(R.string.pin_ask_wait)
        }
        PinDialog(
            title = stringResource(R.string.pin_title),
            text = reason + "\n\n" + stringResource(R.string.pin_forgot),
            action = stringResource(R.string.connect),
            onDismiss = { viewModel.dismissPin() }
        ) { viewModel.enterPin(it) }
    }
}

@Composable
fun ringtoneProgressText(step: Int, leftMs: Long?): String {
    val name = stringResource(
        when (step) {
            1 -> R.string.job_step_preparing
            2 -> R.string.job_step_sending
            else -> R.string.job_step_checking
        }
    )
    return stepText(step, name, leftMs)
}

@Composable
fun installProgressText(step: Int, leftMs: Long?, activates: Boolean = false): String {
    val activating = MainViewModel.ACTIVATING
    val number = if (!activates || step == 1) step else if (step == activating) 2 else step + 1
    val name = stringResource(
        when (step) {
            1 -> R.string.job_step_connecting
            activating -> R.string.job_step_activating
            2 -> R.string.job_step_sending
            else -> R.string.job_step_restarting
        }
    )
    return stepText(number, name, leftMs, if (activates) 4 else 3)
}

@Composable
private fun stepText(step: Int, name: String, leftMs: Long?, of: Int = 3): String {
    val head = stringResource(R.string.job_step_of, step, of) + " · " + name
    val time = leftMs?.let { ms ->
        val s = (ms + 999) / 1000
        stringResource(R.string.job_time_left, "%d:%02d".format(s / 60, s % 60))
    }
    return if (time != null) "$head\n$time" else head
}
