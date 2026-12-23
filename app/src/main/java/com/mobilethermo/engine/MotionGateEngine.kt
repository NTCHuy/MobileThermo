package com.mobilethermo.engine

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.mobilethermo.physics.DeviceMotionRegime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * IMU-based Motion & Posture Gating Engine.
 * Protects the ultrasonic phase interferometer from Doppler/hand-motion artifacts and
 * classifies device thermal posture (STATIONARY_FLAT, HELD_IN_HAND, IN_MOTION).
 * Fails closed (gateOpen = false) when no accelerometer/linear-acceleration sensor exists.
 */
class MotionGateEngine(context: Context) : SensorEventListener {

    data class MotionReading(
        val accelVarianceM2S4: Double = Double.NaN,
        val gyroNormRadS: Double = Double.NaN,
        val tiltDegrees: Double = Double.NaN,
        val isAcousticGateOpen: Boolean = false,
        val regime: DeviceMotionRegime = DeviceMotionRegime.IN_MOTION,
        val sensorsAvailable: Boolean = false
    )

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val _reading = MutableStateFlow(MotionReading())
    val reading: StateFlow<MotionReading> = _reading.asStateFlow()

    private val windowSize = 25
    private val window = DoubleArray(windowSize)
    private var writeIdx = 0
    private var count = 0

    private val gravity = DoubleArray(3)
    private var gravityInit = false
    private var latestGyro = 0.0
    private var gyroInit = false
    private var latestTilt = 0.0
    private var gateOpen = false
    private var isHeldInHand = false
    private var stableSinceMs = 0L
    private var lastEvalElapsedMs = 0L
    private var hasMotionSensor = false
    private var hasLinearAccel = false
    private var hasGyro = false

    @Synchronized
    fun start() {
        resetInternalState()
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        hasLinearAccel = (linearAccel != null)
        hasGyro = (gyro != null)
        hasMotionSensor = (accel != null || linearAccel != null)
        // Fail closed until real IMU samples arrive and confirm stillness for 450 ms
        gateOpen = false

        accel?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        linearAccel?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        gyro?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }

        _reading.value = MotionReading(
            accelVarianceM2S4 = Double.NaN,
            gyroNormRadS = Double.NaN,
            tiltDegrees = Double.NaN,
            isAcousticGateOpen = false,
            regime = DeviceMotionRegime.IN_MOTION,
            sensorsAvailable = hasMotionSensor
        )
    }

    @Synchronized
    fun stop() {
        sensorManager.unregisterListener(this)
        resetInternalState()
        _reading.value = MotionReading(sensorsAvailable = hasMotionSensor)
    }

    private fun resetInternalState() {
        window.fill(0.0)
        writeIdx = 0
        count = 0
        gravity.fill(0.0)
        gravityInit = false
        latestGyro = 0.0
        gyroInit = false
        latestTilt = 0.0
        gateOpen = false
        isHeldInHand = false
        stableSinceMs = 0L
        lastEvalElapsedMs = 0L
    }

    @Synchronized
    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size < 3) return
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0].toDouble()
                val ay = event.values[1].toDouble()
                val az = event.values[2].toDouble()
                if (!ax.isFinite() || !ay.isFinite() || !az.isFinite()) return
                if (!gravityInit) {
                    gravity[0] = ax; gravity[1] = ay; gravity[2] = az
                    gravityInit = true
                } else {
                    val alpha = 0.85
                    gravity[0] = alpha * gravity[0] + (1.0 - alpha) * ax
                    gravity[1] = alpha * gravity[1] + (1.0 - alpha) * ay
                    gravity[2] = alpha * gravity[2] + (1.0 - alpha) * az
                }
                val gNorm = sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2])
                if (gNorm > 1.0) {
                    val cosTilt = (kotlin.math.abs(gravity[2]) / gNorm).coerceIn(-1.0, 1.0)
                    latestTilt = Math.toDegrees(acos(cosTilt))
                }
                // Only push high-pass accel samples when TYPE_LINEAR_ACCELERATION is unavailable;
                // interleaving both sensors into one ring buffer injects bimodal variance.
                if (!hasLinearAccel) {
                    val lx = ax - gravity[0]
                    val ly = ay - gravity[1]
                    val lz = az - gravity[2]
                    pushSample(sqrt(lx * lx + ly * ly + lz * lz))
                }
                evaluateThrottled()
            }
            Sensor.TYPE_LINEAR_ACCELERATION -> {
                val lx = event.values[0].toDouble()
                val ly = event.values[1].toDouble()
                val lz = event.values[2].toDouble()
                if (!lx.isFinite() || !ly.isFinite() || !lz.isFinite()) return
                pushSample(sqrt(lx * lx + ly * ly + lz * lz))
                evaluateThrottled()
            }
            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0].toDouble()
                val gy = event.values[1].toDouble()
                val gz = event.values[2].toDouble()
                if (!gx.isFinite() || !gy.isFinite() || !gz.isFinite()) return
                val instGyro = sqrt(gx * gx + gy * gy + gz * gz)
                latestGyro = if (!gyroInit) {
                    gyroInit = true
                    instGyro
                } else {
                    0.75 * latestGyro + 0.25 * instGyro
                }
                evaluateThrottled()
            }
        }
    }

    private fun pushSample(mag: Double) {
        if (!mag.isFinite()) return
        window[writeIdx] = mag
        writeIdx = (writeIdx + 1) % windowSize
        if (count < windowSize) count++
    }

    private fun evaluateThrottled() {
        if (!hasMotionSensor || count < 5) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastEvalElapsedMs < 20L) return
        lastEvalElapsedMs = now

        val variance = computeVariance()
        val meanSq = computeMeanSquare()
        val g = if (hasGyro) latestGyro else 0.0

        val movingNow = (variance > 0.08) || (meanSq > 0.25) || (g > 0.28)
        val calmNow = (variance < 0.025) && (meanSq < 0.09) && (g < 0.12)

        if (movingNow) {
            gateOpen = false
            stableSinceMs = 0L
        } else if (!gateOpen) {
            if (calmNow) {
                if (stableSinceMs == 0L) {
                    stableSinceMs = now
                } else if (now - stableSinceMs >= 450L) {
                    gateOpen = true
                }
            } else {
                // Deadband vibration interrupts continuous calm dwell
                stableSinceMs = 0L
            }
        }

        if (!gateOpen) {
            isHeldInHand = false
        } else if (!isHeldInHand) {
            if (latestTilt > 26.0 || g > 0.06) isHeldInHand = true
        } else {
            if (latestTilt <= 22.0 && g <= 0.035) isHeldInHand = false
        }
        val regime = when {
            !gateOpen -> DeviceMotionRegime.IN_MOTION
            isHeldInHand -> DeviceMotionRegime.HELD_IN_HAND
            else -> DeviceMotionRegime.STATIONARY_FLAT
        }

        _reading.value = MotionReading(
            accelVarianceM2S4 = variance,
            gyroNormRadS = if (hasGyro) g else Double.NaN,
            tiltDegrees = latestTilt,
            isAcousticGateOpen = gateOpen,
            regime = regime,
            sensorsAvailable = hasMotionSensor
        )
    }

    private fun computeMeanSquare(): Double {
        if (count < 1) return 0.0
        var sumSq = 0.0
        for (i in 0 until count) {
            val v = window[i]
            sumSq += v * v
        }
        return sumSq / count
    }

    private fun computeVariance(): Double {
        if (count < 2) return 0.0
        var sum = 0.0
        for (i in 0 until count) sum += window[i]
        val mean = sum / count
        var sq = 0.0
        for (i in 0 until count) {
            val d = window[i] - mean
            sq += d * d
        }
        return sq / count
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
