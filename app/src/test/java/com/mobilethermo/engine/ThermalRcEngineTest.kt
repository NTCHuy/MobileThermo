package com.mobilethermo.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
}
