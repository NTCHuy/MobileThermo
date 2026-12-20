package com.mobilethermo

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.BatteryManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w412dp-h915dp-420dpi")
class ZeroSensorDriftScreenshotTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private val outDir = File(System.getProperty("java.io.tmpdir"), "mobilethermo_shots").apply {
        mkdirs()
    }

    private fun captureScreenshot(filename: String, label: String, vm: MobileThermoViewModel) {
        composeRule.waitForIdle()
        val state = vm.uiState.value
        val logLine = String.format(
            Locale.US,
            "[%s] dT=%s  T_amb=%s  U95=%s  T_batt=%s  P_self=%s  SNR=%s  IMU_var=%s  conf=%d  stat=%s  acStatus=%s  samples=%d",
            label,
            if (state.deltaTC.isFinite()) String.format(Locale.US, "%+.4f", state.deltaTC) else "NaN",
            if (state.ambientTempC.isFinite()) String.format(Locale.US, "%.3f", state.ambientTempC) else "NaN",
            if (state.uncertainty95C.isFinite()) String.format(Locale.US, "%.3f", state.uncertainty95C) else "NaN",
            if (state.batteryTempC.isFinite()) String.format(Locale.US, "%.2f", state.batteryTempC) else "NaN",
            if (state.selfHeatPowerW.isFinite()) String.format(Locale.US, "%.3f", state.selfHeatPowerW) else "NaN",
            if (state.snrDb.isFinite()) String.format(Locale.US, "%.1f", state.snrDb) else "NaN",
            if (state.imuVariance.isFinite()) String.format(Locale.US, "%.5f", state.imuVariance) else "NaN",
            state.confidence,
            state.isStationary,
            state.acousticStatus.name,
            state.samples.size
        )
        println(logLine)

        composeRule.runOnUiThread {
            val decorView = composeRule.activity.window.decorView
            val w = decorView.width.coerceAtLeast(1080)
            val h = decorView.height.coerceAtLeast(2400)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            decorView.draw(canvas)
            FileOutputStream(File(outDir, filename)).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            bmp.recycle()
        }
    }

    @Test
    fun scenarioA_pureZeroSensorVm_sequentialScreenshots() {
        val vm = ViewModelProvider(composeRule.activity)[MobileThermoViewModel::class.java]
        println("=== SCENARIO A: PURE ZERO-SENSOR ANDROID VM (NO BATTERY BROADCAST, NO IMU, NO MIC) ===")

        captureScreenshot("A_01_t0s.png", "A t=0s", vm)
        Thread.sleep(2500)
        captureScreenshot("A_02_t2.5s.png", "A t=2.5s", vm)
        Thread.sleep(3500)
        captureScreenshot("A_03_t6s.png", "A t=6s", vm)
        Thread.sleep(4000)
        captureScreenshot("A_04_t10s.png", "A t=10s", vm)
    }

    @Test
    fun scenarioB_staticEmulatorBattery_noImuNoMic_sequentialScreenshots() {
        val app = composeRule.activity.application
        val vm = ViewModelProvider(composeRule.activity)[MobileThermoViewModel::class.java]
        println("=== SCENARIO B: STATIC EMULATOR BATTERY (25.0C, 4.2V, 0mA, DISCHARGING, NO IMU, NO MIC) ===")

        // Send a realistic Android Emulator sticky ACTION_BATTERY_CHANGED intent
        val batteryIntent = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_TEMPERATURE, 250) // 25.0 C
            putExtra(BatteryManager.EXTRA_VOLTAGE, 4200)    // 4.2 V
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, 0)
            putExtra(BatteryManager.EXTRA_LEVEL, 80)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
        }
        app.sendStickyBroadcast(batteryIntent)
        Shadows.shadowOf(app.mainLooper).idle()

        Thread.sleep(700)
        captureScreenshot("B_01_t0.7s.png", "B t=0.7s", vm)
        Thread.sleep(2500)
        captureScreenshot("B_02_t3.2s.png", "B t=3.2s", vm)
        Thread.sleep(3500)
        captureScreenshot("B_03_t6.7s.png", "B t=6.7s", vm)
        Thread.sleep(4000)
        captureScreenshot("B_04_t10.7s.png", "B t=10.7s", vm)
    }
}
