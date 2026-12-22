package com.zonik.app.screenshots

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.android.ide.common.rendering.api.SessionParams
import com.zonik.app.ai.PhoneAi
import com.zonik.app.ui.screens.settings.PhoneAiRows
import com.zonik.app.ui.theme.WithNeutralScheme
import org.junit.Rule
import org.junit.Test

/** The Phone AI settings in each state the model can be in. */
class PhoneAiSettingsTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6,
        theme = "android:Theme.Material.NoActionBar",
        renderingMode = SessionParams.RenderingMode.SHRINK,
        showSystemUi = false,
    )

    @Test
    fun states() = paparazzi.snapshot {
        WithNeutralScheme {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Column {
                    listOf(
                        PhoneAi.State.Ready, PhoneAi.State.NotDownloaded(), PhoneAi.State.NotDownloaded(failed = true),
                        PhoneAi.State.Downloading(1_200_000_000), PhoneAi.State.Unavailable,
                    ).forEach {
                        Column(Modifier.padding(bottom = 16.dp)) { PhoneAiRows(it, true, {}, {}) }
                    }
                }
            }
        }
    }
}
