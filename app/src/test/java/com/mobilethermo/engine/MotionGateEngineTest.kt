package com.mobilethermo.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mobilethermo.physics.DeviceMotionRegime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MotionGateEngineTest {

    @Test
    fun motionGate_failsClosedOnStartBeforeSensorSamplesArrive() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = MotionGateEngine(context)
        engine.start()
        val initial = engine.reading.value
        assertFalse("Gate must start closed before real IMU samples confirm calm", initial.isAcousticGateOpen)
        assertEquals(DeviceMotionRegime.IN_MOTION, initial.regime)
        assertTrue("Variance must be NaN before IMU samples arrive", initial.accelVarianceM2S4.isNaN())
        assertTrue("Gyro norm must be NaN before IMU samples arrive", initial.gyroNormRadS.isNaN())
        engine.stop()
    }

    @Test
    fun motionGate_stopResetsReadingToFailClosed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = MotionGateEngine(context)
        engine.start()
        engine.stop()
        val stopped = engine.reading.value
        assertFalse("Gate must stay closed after stop()", stopped.isAcousticGateOpen)
        assertEquals(DeviceMotionRegime.IN_MOTION, stopped.regime)
        assertTrue("Variance must be NaN after stop()", stopped.accelVarianceM2S4.isNaN())
        assertTrue("Gyro norm must be NaN after stop()", stopped.gyroNormRadS.isNaN())
        assertTrue("Tilt must be NaN after stop()", stopped.tiltDegrees.isNaN())
    }
}
