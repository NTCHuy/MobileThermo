package com.mobilethermo.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AcousticLifecycleTest {

    @Test
    fun release_blocksSubsequentStartAsyncAndInvokesCallbackFalse() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = AcousticInterferometerEngine(context)
        engine.release()

        val callbackLatch = CountDownLatch(1)
        val callbackResult = AtomicBoolean(true)
        engine.startAsync(sweepFirst = true) { ok ->
            callbackResult.set(ok)
            callbackLatch.countDown()
        }

        assertTrue("startAsync after release must invoke onComplete promptly", callbackLatch.await(2, TimeUnit.SECONDS))
        assertFalse("startAsync after release must return false", callbackResult.get())
        assertFalse("Direct start after release must return false", engine.start(sweepFirst = true))
        assertEquals(AcousticInterferometerEngine.Status.IDLE, engine.reading.value.status)
    }

    @Test
    fun release_isIdempotentAndStopsCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = AcousticInterferometerEngine(context)
        engine.stopAsync()
        engine.release()
        engine.release()
        engine.stopAsync()
        assertEquals(AcousticInterferometerEngine.Status.IDLE, engine.reading.value.status)
    }

    @Test
    fun monoBandSwitch_resweepsWhenEnteringOrLeavingSilent() {
        assertTrue(
            AcousticInterferometerEngine.shouldResweepMonoOnBandSwitch(
                com.mobilethermo.physics.ChirpBand.HIGH,
                com.mobilethermo.physics.ChirpBand.SILENT
            )
        )
        assertTrue(
            AcousticInterferometerEngine.shouldResweepMonoOnBandSwitch(
                com.mobilethermo.physics.ChirpBand.SILENT,
                com.mobilethermo.physics.ChirpBand.WIDE
            )
        )
        assertFalse(
            AcousticInterferometerEngine.shouldResweepMonoOnBandSwitch(
                com.mobilethermo.physics.ChirpBand.HIGH,
                com.mobilethermo.physics.ChirpBand.WIDE
            )
        )
    }
}
