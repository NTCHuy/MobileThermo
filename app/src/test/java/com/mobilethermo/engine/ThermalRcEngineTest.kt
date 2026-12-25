package com.mobilethermo.engine

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThermalRcEngineTest {

    @Test
    fun shouldLatchMicroAmps_catchesUltraLowIdleViaAverageCurrent() {
        // Ultra-low screen-on idle current (3,000 uA) disambiguated by average current (180,000 uA)
        assertTrue(ThermalRcEngine.shouldLatchMicroAmps(rawCurrent = -3_000L, avgCurrent = -180_000L))
        // High single sample still latches directly
        assertTrue(ThermalRcEngine.shouldLatchMicroAmps(rawCurrent = -5_000L, avgCurrent = Int.MIN_VALUE.toLong()))
        // Legacy OEM mA readings stay unlatched so they remain classified as mA
        assertFalse(ThermalRcEngine.shouldLatchMicroAmps(rawCurrent = -250L, avgCurrent = -240L))
        // Sentinel / unsupported values never latch
        assertFalse(
            ThermalRcEngine.shouldLatchMicroAmps(
                rawCurrent = Int.MIN_VALUE.toLong(),
                avgCurrent = Long.MIN_VALUE
            )
        )
    }

    @Test
    fun resetEstimator_clearsCachedReadingsAndStaysFailClosed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = ThermalRcEngine(context)
        engine.start()
        // Populate synthetic bias & refresh state, then verify resetEstimator clears state and stays fail-closed.
        engine.setAmbientBiasOffset(3.5)
        val before = engine.refresh()
        assertTrue(before.batteryTempC.isNaN())
        assertNull(before.hwAmbientTempC)
        assertNull(before.hwHumidityPercent)
        assertNull(before.hwPressureHpa)

        engine.clearAmbientBiasOffset()
        engine.resetEstimator()
        val after = engine.refresh()
        assertTrue("Battery temp must remain NaN with no broadcast", after.batteryTempC.isNaN())
        assertTrue("RC estimate must remain NaN after reset with no battery", after.rcAmbientEstimateC.isNaN())
        assertNull(after.hwAmbientTempC)
        assertNull(after.hwHumidityPercent)
        assertNull(after.hwPressureHpa)
        engine.stop()
    }

    private val app by lazy { ApplicationProvider.getApplicationContext<Application>() }

    private fun battery(tenthsC: Int, sequence: Int?) = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
        putExtra(BatteryManager.EXTRA_TEMPERATURE, tenthsC)
        putExtra(BatteryManager.EXTRA_VOLTAGE, 4_000)
        putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_DISCHARGING)
        putExtra(BatteryManager.EXTRA_PLUGGED, 0)
        if (sequence != null) putExtra("seq", sequence)
    }

    /** The receiver the engine registered with Android, so that a test can deliver stored broadcasts to it. */
    private fun batteryReceiver(): BroadcastReceiver =
        Shadows.shadowOf(app).registeredReceivers
            .last { it.intentFilter.hasAction(Intent.ACTION_BATTERY_CHANGED) }.broadcastReceiver

    @Test
    fun twoStoredBatteryReadings_theTrueOneIsShownAtOnce() {
        for (sequences in listOf(12 to 4_810, null to null)) {
            val engine = ThermalRcEngine(app)
            engine.start()
            // Android 15 hands over both stored readings while the app registers; no newer one may follow for a minute
            batteryReceiver().onReceive(app, battery(358, sequences.first))
            assertEquals(35.8, engine.refresh().batteryTempC, 0.01)
            batteryReceiver().onReceive(app, battery(263, sequences.second))
            val real = engine.refresh()
            assertEquals(26.3, real.batteryTempC, 0.01)
            assertEquals(1, real.restartCount)
            assertTrue("ambient follows the old reading: ${real.rcAmbientEstimateC}", real.rcAmbientEstimateC < 26.3)
            engine.stop()
        }
    }

    @Test
    fun batteryTemperature_followsStoredAndLiveBroadcasts() {
        app.sendStickyBroadcast(battery(358, 12))
        val engine = ThermalRcEngine(app)
        engine.start()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("stored reading reaches the receiver", 35.8, engine.refresh().batteryTempC, 0.01)
        app.sendStickyBroadcast(battery(263, 4_810))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(26.3, engine.refresh().batteryTempC, 0.01)
        // The old reading delivered once more must change nothing
        batteryReceiver().onReceive(app, battery(358, 12))
        assertEquals(26.3, engine.refresh().batteryTempC, 0.01)
        engine.stop()
    }

    @Test
    fun resetEstimator_clearsStaleBatterySnapshotAfterIdle() {
        val engine = ThermalRcEngine(app)
        engine.start()
        batteryReceiver().onReceive(app, battery(358, 12))
        assertEquals(35.8, engine.refresh().batteryTempC, 0.01)

        // Simulate >10 s background idle: stop + resetEstimator must clear cached 35.8 C before new sticky arrives
        engine.stop()
        engine.resetEstimator()
        engine.start()
        val beforeSticky = engine.refresh()
        assertTrue("Stale pre-background batteryTempC must be cleared, got ${beforeSticky.batteryTempC}", beforeSticky.batteryTempC.isNaN())
        assertTrue("Stale pre-background RC estimate must be cleared, got ${beforeSticky.rcAmbientEstimateC}", beforeSticky.rcAmbientEstimateC.isNaN())

        batteryReceiver().onReceive(app, battery(220, 5_000))
        val fresh = engine.refresh()
        assertEquals(22.0, fresh.batteryTempC, 0.01)
        assertTrue("Fresh estimate must start below 22.0 C, got ${fresh.rcAmbientEstimateC}", fresh.rcAmbientEstimateC < 22.0)
        engine.stop()
    }
}
