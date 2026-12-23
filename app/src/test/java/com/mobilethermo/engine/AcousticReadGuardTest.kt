package com.mobilethermo.engine

import org.junit.Assert.assertEquals
import org.junit.Test

class AcousticReadGuardTest {

    @Test
    fun evaluateReadResult_stopsImmediatelyOnNegativeAudioErrorCodes() {
        assertEquals(
            AcousticInterferometerEngine.ReadAction.FATAL_ERROR,
            AcousticInterferometerEngine.evaluateReadResult(-1, 0)
        )
        assertEquals(
            AcousticInterferometerEngine.ReadAction.FATAL_ERROR,
            AcousticInterferometerEngine.evaluateReadResult(-3, 0)
        )
        assertEquals(
            AcousticInterferometerEngine.ReadAction.FATAL_ERROR,
            AcousticInterferometerEngine.evaluateReadResult(-6, 0)
        )
    }

    @Test
    fun evaluateReadResult_retriesBrieflyThenStopsOnSustainedZeroReads() {
        val limit = AcousticInterferometerEngine.MAX_CONSECUTIVE_ZERO_READS
        assertEquals(
            AcousticInterferometerEngine.ReadAction.RETRY_ZERO,
            AcousticInterferometerEngine.evaluateReadResult(0, 0)
        )
        assertEquals(
            AcousticInterferometerEngine.ReadAction.RETRY_ZERO,
            AcousticInterferometerEngine.evaluateReadResult(0, limit - 2)
        )
        assertEquals(
            AcousticInterferometerEngine.ReadAction.FATAL_ERROR,
            AcousticInterferometerEngine.evaluateReadResult(0, limit - 1)
        )
        assertEquals(
            AcousticInterferometerEngine.ReadAction.OK,
            AcousticInterferometerEngine.evaluateReadResult(4096, limit - 1)
        )
    }
}
