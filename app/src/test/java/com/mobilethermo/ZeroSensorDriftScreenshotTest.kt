package com.mobilethermo

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.BatteryManager
import android.view.WindowManager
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

    private fun waitUntil(timeoutMs: Long = 3_000L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            Thread.sleep(50L)
        }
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
            val file = File(outDir, filename)
            FileOutputStream(file).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            file.deleteOnExit()
            bmp.recycle()
        }
    }

    @Test
    fun scenarioA_pureZeroSensorVm_failsClosedWithZeroFakeData() {
        val vm = ViewModelProvider(composeRule.activity)[MobileThermoViewModel::class.java]
        waitUntil(2_500L) { vm.uiState.value.samples.isNotEmpty() }
        captureScreenshot("A_01_zero_sensor.png", "A zero-sensor", vm)

        val flags = composeRule.activity.window.attributes.flags
        assertTrue(
            "Screen must always stay on while app is visible",
            (flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        )

        val state = vm.uiState.value
        assertTrue("Battery RC should default to ON for zero-setup launch", state.thermalRcEnabled)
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

        waitUntil(3_000L) {
            val s = vm.uiState.value
            s.batteryTempC.isFinite() && s.ambientTempC.isFinite() && s.samples.size >= 2
        }
        captureScreenshot("B_01_static_battery.png", "B static-battery", vm)

        val state = vm.uiState.value
        assertTrue(state.thermalRcEnabled)
        assertEquals(25.0, state.batteryTempC, 0.05)
        assertTrue("Expected finite ambientTempC from battery RC immediately on open", state.ambientTempC.isFinite())
        assertEquals(
            "Without IMU stillness confirmation, BATT stability must stay SETTLING",
            com.mobilethermo.physics.BatteryStability.SETTLING,
            state.batteryStability
        )
        assertTrue("Expected honest U_95 >= 1.35 C from battery RC alone, got ${state.uncertainty95C}", state.uncertainty95C >= 1.35)
        assertTrue("Expected stable deltaTC near 0 on static battery, got ${state.deltaTC}", state.deltaTC.isFinite() && abs(state.deltaTC) < 0.25)
        assertFalse("Motion gate must fail closed with no IMU", state.isStationary)

        // Verify the HIGH -> SILENT -> WIDE -> HIGH chirp band toggle works cleanly
        assertEquals(com.mobilethermo.physics.ChirpBand.HIGH, state.chirpBand)
        vm.toggleChirpBand()
        assertEquals(com.mobilethermo.physics.ChirpBand.SILENT, vm.uiState.value.chirpBand)
        vm.toggleChirpBand()
        assertEquals(com.mobilethermo.physics.ChirpBand.WIDE, vm.uiState.value.chirpBand)
        vm.toggleChirpBand()
        assertEquals(com.mobilethermo.physics.ChirpBand.HIGH, vm.uiState.value.chirpBand)
    }

    @Test
    fun scenarioC_referenceCalibrationAtomicRollbackAndAutoBattOff() {
        val app = composeRule.activity.application
        val vm = ViewModelProvider(composeRule.activity)[MobileThermoViewModel::class.java]
        val prefs = app.getSharedPreferences("mobilethermo_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val profileId = vm.uiState.value.selectedProfile.id

        // 1. Without RECORD_AUDIO permission, CAL d must fail explicitly, roll back T_batt, and save nothing
        assertTrue(vm.uiState.value.thermalRcEnabled)
        vm.applyReferenceTemperature(22.5)
        val failed = vm.uiState.value
        assertTrue("Expected calibrationFailed=true when mic permission absent", failed.calibrationFailed)
        assertTrue("Expected non-blank error message", !failed.calibrationMessage.isNullOrBlank())
        assertTrue("Expected thermalRcEnabled rolled back to true", failed.thermalRcEnabled)
        assertFalse("Failed CAL d must not persist ref_temp_c", prefs.contains("ref_temp_c_$profileId"))
        assertFalse("Failed CAL d must not persist rc_bias_c", prefs.contains("rc_bias_c_$profileId"))

        // 2. SET REF anchor must succeed offline, turn T_batt OFF automatically, and anchor T_amb
        vm.applyReferenceAnchorOnly(22.5)
        val anchored = vm.uiState.value
        assertFalse("SET REF must auto-disable T_batt", anchored.thermalRcEnabled)
        assertFalse(anchored.calibrationFailed)
        assertEquals(22.5, anchored.referenceTempC, 1e-4)
        assertEquals(22.5, anchored.ambientTempC, 0.1)
        assertTrue("SET REF should persist ref_temp_c", prefs.contains("ref_temp_c_$profileId"))

        // 3. CLEAR must also reset fusionFilter so the cleared reference anchor does not stick on HUD
        vm.clearCalibration()
        val cleared = vm.uiState.value
        assertTrue("CLEAR must wipe referenceTempC", cleared.referenceTempC.isNaN())
        assertTrue("CLEAR with BATT OFF must wipe stale anchored ambientTempC", cleared.ambientTempC.isNaN())
        assertFalse("CLEAR must remove persisted ref_temp_c", prefs.contains("ref_temp_c_$profileId"))
        assertFalse("CLEAR must remove persisted rc_bias_ts_ms", prefs.contains("rc_bias_ts_ms_$profileId"))
    }

    @Test
    fun helpers_sanitizeTempInputCsvMetaAndRcBiasTtl() {
        // Temperature input validation & sign toggle (including 7-char positive values)
        assertEquals("-20.5", com.mobilethermo.ui.sanitizeTempInput("-20.5"))
        assertEquals("22,5", com.mobilethermo.ui.sanitizeTempInput("22,5"))
        assertEquals(null, com.mobilethermo.ui.sanitizeTempInput("--1"))
        assertEquals(null, com.mobilethermo.ui.sanitizeTempInput("1-2"))
        assertEquals(null, com.mobilethermo.ui.sanitizeTempInput("1.2.3"))
        assertEquals(null, com.mobilethermo.ui.sanitizeTempInput("1,2.3"))
        assertEquals("-12.3456", com.mobilethermo.ui.toggleTempSign("12.3456"))
        assertEquals("12.3456", com.mobilethermo.ui.toggleTempSign("-12.3456"))
        assertEquals("-12.3456", com.mobilethermo.ui.sanitizeTempInput("-12.3456"))

        // CSV metadata sanitization blocks delimiters and leading formula characters
        assertEquals("SUM(A1)", MobileThermoViewModel.sanitizeCsvMeta("=SUM(A1)"))
        assertEquals("1 2 3  x", MobileThermoViewModel.sanitizeCsvMeta("-1+2,3\n\"x\""))
        assertEquals("Galaxy S24 - Ultra", MobileThermoViewModel.sanitizeCsvMeta("Galaxy S24 - Ultra"))

        // Cross-session rcBiasC TTL (24 hours)
        val now = 1_700_000_000_000L
        assertFalse(MobileThermoViewModel.isRcBiasFresh(0L, now))
        assertFalse(MobileThermoViewModel.isRcBiasFresh(now + 1_000L, now))
        assertTrue(MobileThermoViewModel.isRcBiasFresh(now - MobileThermoViewModel.RC_BIAS_TTL_MS, now))
        assertFalse(MobileThermoViewModel.isRcBiasFresh(now - MobileThermoViewModel.RC_BIAS_TTL_MS - 1L, now))
    }
}
