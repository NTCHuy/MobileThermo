package com.mobilethermo

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.BatteryManager
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
import kotlin.math.abs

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
    fun scenarioA_pureZeroSensorVm_failsClosedWithZeroFakeData() {
        val vm = ViewModelProvider(composeRule.activity)[MobileThermoViewModel::class.java]
        Thread.sleep(700)
        captureScreenshot("A_01_zero_sensor.png", "A zero-sensor", vm)

        val state = vm.uiState.value
        assertFalse("Battery RC should start OFF in standby by default", state.thermalRcEnabled)
        assertTrue("Expected NaN deltaTC with zero sensors, got ${state.deltaTC}", state.deltaTC.isNaN())
        assertTrue("Expected NaN ambientTempC with zero sensors, got ${state.ambientTempC}", state.ambientTempC.isNaN())
        assertTrue("Expected NaN batteryTempC with zero sensors, got ${state.batteryTempC}", state.batteryTempC.isNaN())
        assertTrue("Expected NaN imuVariance with zero sensors, got ${state.imuVariance}", state.imuVariance.isNaN())
        assertFalse("Motion gate must fail closed when no IMU exists", state.isStationary)
        assertEquals(0, state.confidence)
    }

    @Test
    fun scenarioB_staticEmulatorBattery_noImuNoMic_staysStableWithHonestUncertainty() {
        val app = composeRule.activity.application
        val vm = ViewModelProvider(composeRule.activity)[MobileThermoViewModel::class.java]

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

        // In default standby (BATT OFF, AC OFF), HUD remains cleanly blank until user enables a channel
        Thread.sleep(700)
        val standby = vm.uiState.value
        assertFalse("Expected BATT OFF on cold start standby", standby.thermalRcEnabled)
        assertTrue("Expected NaN batteryTempC while BATT OFF", standby.batteryTempC.isNaN())
        assertTrue("Expected NaN ambientTempC while standby", standby.ambientTempC.isNaN())

        // Explicitly enable BATT ON and verify honest Thermal-RC convergence
        vm.setThermalRcEnabled(true)
        Thread.sleep(1_200)
        captureScreenshot("B_01_static_battery.png", "B static-battery", vm)

        val state = vm.uiState.value
        assertTrue(state.thermalRcEnabled)
        assertEquals(25.0, state.batteryTempC, 0.05)
        assertTrue("Expected finite ambientTempC from battery RC", state.ambientTempC.isFinite())
        assertTrue("Expected honest U_95 >= 1.35 C from battery RC alone, got ${state.uncertainty95C}", state.uncertainty95C >= 1.35)
        assertTrue("Expected stable deltaTC near 0 on static battery, got ${state.deltaTC}", state.deltaTC.isFinite() && abs(state.deltaTC) < 0.25)
        assertFalse("Motion gate must fail closed with no IMU", state.isStationary)

        // Verify AUTO calibration automatically turns BATT ON during soak and restores BATT OFF on cancel
        vm.setThermalRcEnabled(false)
        Thread.sleep(600)
        assertFalse(vm.uiState.value.thermalRcEnabled)

        vm.startCalibration(com.mobilethermo.physics.CalibrationDepth.MIN_1)
        Thread.sleep(700)
        val calState = vm.uiState.value
        assertTrue("AUTO calibration must automatically turn BATT ON", calState.thermalRcEnabled)
        assertTrue("AUTO calibration must display live T_BATT", calState.batteryTempC.isFinite())
        assertTrue("AUTO calibration must display live T_AMB", calState.ambientTempC.isFinite())

        vm.cancelCalibration()
        Thread.sleep(600)
        assertFalse("Cancelling AUTO calibration must restore BATT OFF", vm.uiState.value.thermalRcEnabled)
    }
}
