package com.darsh.autoswitch

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import com.darsh.autoswitch.ui.AutoSwitchTheme
import com.darsh.autoswitch.ui.MainScreen
import org.junit.Rule
import org.junit.Test

class ScreenTest {
    @get:Rule
    val paparazzi = Paparazzi(
        deviceConfig = DeviceConfig.PIXEL_6.copy(screenHeight = 10400, softButtons = false),
        maxPercentDifference = 1.0,
        useDeviceResolution = true,
    )

    private val owner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) = Unit
        }
    }

    private fun shoot() = paparazzi.snapshot {
        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
            AutoSwitchTheme { MainScreen(tick = 0) }
        }
    }

    @Test
    fun firstLaunch() {
        Store.preview(Settings(), StateInfo(), emptyList())
        shoot()
    }

    @Test
    fun configured() {
        val now = System.currentTimeMillis()
        Store.preview(
            Settings(
                enabled = true,
                ssids = listOf("Home WiFi", "Home WiFi 5G"),
                locationEnabled = true,
                lat = 19.07609, lng = 72.87766, radiusM = 250,
                sleepEnabled = true,
                sleepActions = mapOf(Toggle.WIFI to Mode.OFF, Toggle.MOBILE_DATA to Mode.OFF, Toggle.BATTERY_SAVER to Mode.ON),
            ),
            StateInfo(Presence.HOME, now - 3_600_000, "Home WiFi"),
            listOf(
                LogEntry(now - 3_600_000, "Back on Home WiFi", "Bluetooth off, Mobile data off", true),
                LogEntry(now - 20_000_000, "Left Home WiFi", "Mobile data on", true),
                LogEntry(now - 50_000_000, "Left your place", "Mobile data failed (Shizuku isn't running)", false),
            ),
        )
        shoot()
    }

    @Test
    fun sleeping() {
        val now = System.currentTimeMillis()
        Store.preview(
            Settings(enabled = true, ssids = listOf("Home WiFi"), sleepEnabled = true),
            StateInfo(Presence.HOME, now - 3_600_000, "Home WiFi"),
            listOf(LogEntry(now - 600_000, "Sleep time started", "Mobile data off, Bluetooth off, Battery saver on", true)),
            sleeping = true,
        )
        shoot()
    }
}
