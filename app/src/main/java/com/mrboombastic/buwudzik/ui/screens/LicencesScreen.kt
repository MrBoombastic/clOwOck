package com.mrboombastic.buwudzik.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.ui.components.SectionHeader
import com.mrboombastic.buwudzik.ui.components.SettingCard
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen

private data class Credit(val name: String, val what: Int, val licence: String, val url: String)

private val appCredits = listOf(
    Credit("QingTools · walnutcog", R.string.licence_what_qingtools, "WTFPL", "https://github.com/walnutcog/QingTools"),
    Credit("CherryAVP", R.string.licence_what_sound_codecs, "Apache-2.0", "https://github.com/cherry-embedded/CherryAVP"),
)

private val firmwareCredits = listOf(
    Credit("pvvx · ATC_MiThermometer", R.string.licence_what_firmware_base, "MIT", "https://github.com/pvvx/ATC_MiThermometer"),
    Credit("redblue-pkt", R.string.licence_what_cgd1_port, "MIT", "https://github.com/pvvx/ATC_MiThermometer"),
    Credit("QingTools · walnutcog", R.string.licence_what_cgd1_plus, "MIT", "https://github.com/walnutcog/QingTools"),
    Credit("CherryAVP", R.string.licence_what_g722_adpcm, "Apache-2.0", "https://github.com/cherry-embedded/CherryAVP"),
    Credit("BlueZ SBC", R.string.licence_what_sbc, "LGPL-2.1-or-later", "https://github.com/MrBoombastic/bUwUdzik/tree/master/firmware/src/decoders"),
    Credit("FreeRTOS", R.string.licence_what_freertos, "MIT", "https://www.freertos.org"),
    Credit("Telink TLSR825x SDK", R.string.licence_what_telink, "Telink", "https://github.com/MrBoombastic/bUwUdzik/tree/master/firmware/SDK"),
    Credit("TelinkMiFlasher · pvvx, atc1441", R.string.licence_what_flasher, "Public domain", "https://github.com/pvvx/pvvx.github.io"),
)

/** Who made the parts the app and its clock firmware are built from, with their licences. */
@Composable
fun LicencesScreen(navController: NavController) {
    val context = LocalContext.current
    Scaffold(topBar = { StandardTopBar(title = stringResource(R.string.licences_title), navController = navController) }) { padding ->
        AdaptiveScreen(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            columnModifier = Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            @Composable
            fun Row(c: Credit) = SettingCard(
                title = c.name,
                subtitle = stringResource(c.what) + " · " + c.licence,
                onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, c.url.toUri()))
                    } catch (_: Exception) {
                    }
                },
                trailing = { Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null) }
            )
            SectionHeader(stringResource(R.string.licences_app))
            appCredits.forEach { Row(it) }
            SectionHeader(stringResource(R.string.licences_firmware))
            firmwareCredits.forEach { Row(it) }
            Spacer(Modifier.height(24.dp))
        }
    }
}
