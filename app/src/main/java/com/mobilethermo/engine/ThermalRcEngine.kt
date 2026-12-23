package com.mobilethermo.engine

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Resources
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.mobilethermo.physics.BatteryChargeState
import com.mobilethermo.physics.BatteryCurrentNormalizer
import com.mobilethermo.physics.BatteryEquilibriumTracker
import com.mobilethermo.physics.BatteryReadingGuard
import com.mobilethermo.physics.BatteryStability
import com.mobilethermo.physics.DeviceMotionRegime
import com.mobilethermo.physics.ThermalRcKalmanEstimator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/**
 * Android Thermal-RC + Optional Hardware Environmental Sensor Engine.
 * Thread-safe: battery broadcast updates an immutable @Volatile snapshot without main-thread
 * Binder IPC, while refresh() synchronizes all Kalman state transitions under stateLock.
 * Uses a continuous self-heating model across plug/unplug transitions and sticky uA/mA detection.
 */
class ThermalRcEngine(private val context: Context) : SensorEventListener {

    companion object {
        internal const val MICRO_AMP_THRESHOLD = 4_500L

        internal fun shouldLatchMicroAmps(rawCurrent: Long, avgCurrent: Long = Int.MIN_VALUE.toLong()): Boolean {
            val nowValid = rawCurrent != Int.MIN_VALUE.toLong() && rawCurrent != Long.MIN_VALUE
            val avgValid = avgCurrent != Int.MIN_VALUE.toLong() && avgCurrent != Long.MIN_VALUE
            return (nowValid && abs(rawCurrent) >= MICRO_AMP_THRESHOLD) ||
                (avgValid && abs(avgCurrent) >= MICRO_AMP_THRESHOLD)
        }
    }

    data class ThermalReading(
        val batteryTempC: Double = Double.NaN,
        val rcAmbientEstimateC: Double = Double.NaN,
        val rawRcAmbientEstimateC: Double = Double.NaN,
        val rcVarianceC2: Double = 9.0,
        val selfHeatPowerW: Double = Double.NaN,
        val batteryCurrentMa: Double = 0.0,
        val batteryVoltageV: Double = 0.0,
        val isCharging: Boolean = false,
        val isAdpfThrottled: Boolean = false,
        val thermalHeadroomStatus: Int = 0,
        val batteryStability: BatteryStability = BatteryStability.SETTLING,
        val batterySlopeCPerMin: Double = Double.NaN,
        val hwAmbientTempC: Double? = null,
        val hwHumidityPercent: Double? = null,
        val hwPressureHpa: Double? = null,
        val isAvailable: Boolean = false,
        /** Increases when earlier battery readings turned out to be wrong and the estimate started over. */
        val restartCount: Int = 0
    )

    private data class BatterySnapshot(
        val tempC: Double = Double.NaN,
        val voltageMv: Int = 3850,
        val plugged: Int = 0,
        val status: Int = BatteryManager.BATTERY_STATUS_UNKNOWN,
        val updateSeq: Long = 0L
    )

    private val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val stateLock = Any()
    private val estimator = ThermalRcKalmanEstimator()
    private var pendingAmbientStepC = 0.0
    private var ambientTracked = false
    private val equilibriumTracker = BatteryEquilibriumTracker()
    private val readingGuard = BatteryReadingGuard()
    private var restartCount = 0
    private val _reading = MutableStateFlow(ThermalReading())
    val reading: StateFlow<ThermalReading> = _reading.asStateFlow()

    @Volatile private var batterySnapshot = BatterySnapshot()
    @Volatile private var hwAmbC: Double? = null
    @Volatile private var hwRhPct: Double? = null
    @Volatile private var hwPressHpa: Double? = null

    private var lastSampleElapsedMs: Long = 0L
    @Volatile private var sessionForceMicroAmps: Boolean? = null
    private var consecutiveMicroAmpSpikes: Int = 0
    private var registered = false
    @Volatile private var lastHeadroomPollMs: Long = 0L
    @Volatile private var cachedHeadroomNorm: Double = Double.NaN
    @Volatile private var cachedLightThreshold: Float = 0.85f
    @Volatile private var headroomThresholdsLoaded: Boolean = false
    @Volatile private var maxBrightnessScale: Double = detectSystemMaxBrightness()
    @Volatile private var ambientBiasOffsetC: Double = 0.0

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent != null) {
                parseBatteryIntent(intent, isCached = isInitialStickyBroadcast)
            }
        }
    }

    @Synchronized
    fun start() {
        if (registered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        val sticky = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(batteryReceiver, filter)
        }
        registered = true
        if (sticky != null) parseBatteryIntent(sticky, isCached = true)

        // Optional environmental sensors (only present on select devices)
        sensorManager.getDefaultSensor(Sensor.TYPE_AMBIENT_TEMPERATURE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_RELATIVE_HUMIDITY)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
        sensorManager.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun updateThermalProfile(rThKPerW: Double, tauSec: Double) {
        synchronized(stateLock) {
            estimator.configureThermalParameters(rThKPerW, tauSec)
            equilibriumTracker.reset()
            lastSampleElapsedMs = 0L
        }
    }

    /** Reset Kalman/equilibrium state and stale hardware sensor readings after long background idle. */
    fun resetEstimator() {
        synchronized(stateLock) {
            estimator.reset()
            pendingAmbientStepC = 0.0
            ambientTracked = false
            equilibriumTracker.reset()
            readingGuard.reset()
            lastSampleElapsedMs = 0L
            sessionForceMicroAmps = null
            consecutiveMicroAmpSpikes = 0
        }
        cachedHeadroomNorm = Double.NaN
        hwAmbC = null
        hwRhPct = null
        hwPressHpa = null
    }

    fun setAmbientBiasOffset(offsetC: Double) {
        ambientBiasOffsetC = if (offsetC.isFinite()) offsetC.coerceIn(-8.0, 8.0) else 0.0
    }

    fun clearAmbientBiasOffset() {
        ambientBiasOffsetC = 0.0
    }

    @Synchronized
    fun stop() {
        if (registered) {
            runCatching { context.unregisterReceiver(batteryReceiver) }
            registered = false
        }
        sensorManager.unregisterListener(this)
        synchronized(stateLock) {
            lastSampleElapsedMs = 0L
        }
        hwAmbC = null
        hwRhPct = null
        hwPressHpa = null
    }

    /** Report an ambient change measured acoustically; applied on the next [refresh]. */
    fun reportAcousticAmbientStep(stepC: Double, tracking: Boolean) {
        synchronized(stateLock) {
            if (stepC.isFinite()) pendingAmbientStepC += stepC
            ambientTracked = tracking
        }
    }

    /** Called periodically from Dispatchers.Default loop to propagate the Thermal-RC Kalman filter. */
    fun refresh(motionRegime: DeviceMotionRegime = DeviceMotionRegime.STATIONARY_FLAT): ThermalReading {
        var snap = batterySnapshot
        val nowMs = SystemClock.elapsedRealtime()

        val chargeState = when {
            snap.plugged != 0 && snap.status == BatteryManager.BATTERY_STATUS_FULL -> BatteryChargeState.FULL
            snap.plugged != 0 || snap.status == BatteryManager.BATTERY_STATUS_CHARGING -> BatteryChargeState.CHARGING
            snap.status == BatteryManager.BATTERY_STATUS_DISCHARGING -> BatteryChargeState.DISCHARGING
            else -> BatteryChargeState.UNKNOWN
        }
        val isUnplugged = (snap.plugged == 0)
        val isCharging = chargeState == BatteryChargeState.CHARGING

        val rawCurrent = runCatching {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toLong()
        }.getOrDefault(Int.MIN_VALUE.toLong())
        val avgCurrent = if (sessionForceMicroAmps != true) {
            runCatching {
                batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE).toLong()
            }.getOrDefault(Int.MIN_VALUE.toLong())
        } else {
            Int.MIN_VALUE.toLong()
        }

        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { powerManager.currentThermalStatus }.getOrDefault(0)
        } else {
            0
        }
        // ADPF getThermalHeadroom (API 30+, rate-limited >= 10s; we poll every 15s)
        // Normalized against getThermalHeadroomThresholds() on API 35+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (nowMs - lastHeadroomPollMs >= 15_000L)) {
            lastHeadroomPollMs = nowMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && !headroomThresholdsLoaded) {
                runCatching {
                    val thresholds = powerManager.thermalHeadroomThresholds
                    thresholds[PowerManager.THERMAL_STATUS_LIGHT]?.let { t ->
                        if (t.isFinite() && t > 0.1f) cachedLightThreshold = t
                    }
                    headroomThresholdsLoaded = true
                }
            }
            val rawHeadroom = runCatching { powerManager.getThermalHeadroom(0) }.getOrDefault(Float.NaN)
            cachedHeadroomNorm = if (rawHeadroom.isFinite()) {
                (rawHeadroom / cachedLightThreshold).toDouble()
            } else {
                Double.NaN
            }
        }
        val adpfSoCSelfHeat = (cachedHeadroomNorm.isFinite() && cachedHeadroomNorm >= 1.0) ||
            thermalStatus >= 1

        val voltageV = (snap.voltageMv / 1000.0).coerceIn(3.0, 5.0)
        val screenFrac = readScreenBrightnessFraction()
        val baselineW = 0.25 + 0.80 * screenFrac

        return synchronized(stateLock) {
            // A restart may have replaced the temperature since the snapshot was taken
            snap = snap.copy(tempC = batterySnapshot.tempC, updateSeq = batterySnapshot.updateSeq)
            val dtSec = if (lastSampleElapsedMs == 0L) {
                1.0
            } else {
                ((nowMs - lastSampleElapsedMs) / 1000.0).coerceIn(0.1, 120.0)
            }
            lastSampleElapsedMs = nowMs

            val avgValid = avgCurrent != Int.MIN_VALUE.toLong() && avgCurrent != Long.MIN_VALUE
            if (avgValid && abs(avgCurrent) >= MICRO_AMP_THRESHOLD) {
                sessionForceMicroAmps = true
            } else if (shouldLatchMicroAmps(rawCurrent, Int.MIN_VALUE.toLong())) {
                consecutiveMicroAmpSpikes++
                if (consecutiveMicroAmpSpikes >= 2) sessionForceMicroAmps = true
            } else {
                consecutiveMicroAmpSpikes = 0
            }
            val normCur = BatteryCurrentNormalizer.normalizeToDischargeMa(
                rawValue = rawCurrent,
                chargeState = chargeState,
                forceMicroAmps = sessionForceMicroAmps
            )
            val currentMa = normCur?.dischargeMa ?: 0.0
            val absCurrentA = (normCur?.absCurrentMa ?: 0.0) / 1000.0

            // Continuous self-heating power across plug/unplug:
            // When unplugged and discharging with a valid battery current measurement, total battery
            // power (I * V) already includes display + SoC + radio dissipation (~75% thermalized inside
            // the chassis). When plugged in (CHARGING or FULL) or when current is unavailable, combine
            // display baseline + Joule + charger loss.
            val elecW = absCurrentA * voltageV
            val rIntOhm = 0.08
            val jouleW = absCurrentA * absCurrentA * rIntOhm
            val chargerLossW = if (isCharging) 0.14 * elecW else 0.0
            val pSelfW = if (isUnplugged && !isCharging && normCur != null && elecW > 0.05) {
                (0.75 * elecW + jouleW).coerceIn(0.15, 18.0)
            } else {
                (baselineW + jouleW + chargerLossW).coerceIn(0.05, 18.0)
            }
            val elevatedSelfHeat = isCharging || adpfSoCSelfHeat

            if (snap.tempC.isFinite()) {
                estimator.update(
                    tbMeasC = snap.tempC,
                    pSelfW = pSelfW,
                    dtSec = dtSec,
                    isCharging = elevatedSelfHeat,
                    motionRegime = motionRegime,
                    knownAmbientStepC = pendingAmbientStepC,
                    ambientTracked = ambientTracked
                )
                pendingAmbientStepC = 0.0
            }

            val stab = equilibriumTracker.update(
                elapsedSec = nowMs / 1000.0,
                tbC = snap.tempC,
                updateSeq = snap.updateSeq,
                isDischarging = isUnplugged && !isCharging,
                isStillFlat = motionRegime == DeviceMotionRegime.STATIONARY_FLAT,
                isAdpfThrottled = adpfSoCSelfHeat
            )

            val rawRcAmb = estimator.tAmbEstC
            val debiasedRcAmb = if (rawRcAmb.isFinite()) rawRcAmb - ambientBiasOffsetC else Double.NaN
            val r = ThermalReading(
                batteryTempC = snap.tempC,
                rcAmbientEstimateC = debiasedRcAmb,
                rawRcAmbientEstimateC = rawRcAmb,
                rcVarianceC2 = estimator.varianceAmbC2,
                selfHeatPowerW = if (snap.tempC.isFinite()) pSelfW else Double.NaN,
                batteryCurrentMa = currentMa,
                batteryVoltageV = voltageV,
                isCharging = isCharging,
                isAdpfThrottled = adpfSoCSelfHeat,
                thermalHeadroomStatus = thermalStatus,
                batteryStability = if (snap.tempC.isFinite()) stab.stability else BatteryStability.SETTLING,
                batterySlopeCPerMin = if (stab.slopeCPerSec.isFinite()) stab.slopeCPerSec * 60.0 else Double.NaN,
                hwAmbientTempC = hwAmbC,
                hwHumidityPercent = hwRhPct,
                hwPressureHpa = hwPressHpa,
                isAvailable = snap.tempC.isFinite(),
                restartCount = restartCount
            )
            _reading.value = r
            r
        }
    }

    /** [isCached] marks the stored broadcast Android hands out at registration, which can be hours old. */
    private fun parseBatteryIntent(intent: Intent, isCached: Boolean) {
        val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        synchronized(stateLock) {
            val prev = batterySnapshot
            var tempC = prev.tempC
            var updateSeq = prev.updateSeq
            if (rawTemp in -300..850) {
                val newTempC = rawTemp / 10.0
                when (readingGuard.check(SystemClock.elapsedRealtime() / 1000.0, newTempC, isCached)) {
                    BatteryReadingGuard.Verdict.HOLD -> Unit
                    BatteryReadingGuard.Verdict.ACCEPT -> {
                        tempC = newTempC
                        updateSeq++
                    }
                    BatteryReadingGuard.Verdict.RESTART -> {
                        tempC = newTempC
                        updateSeq++
                        estimator.reset()
                        equilibriumTracker.reset()
                        pendingAmbientStepC = 0.0
                        restartCount++
                    }
                }
            }
            batterySnapshot = BatterySnapshot(
                tempC = tempC,
                voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, prev.voltageMv),
                plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
                status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN),
                updateSeq = updateSeq
            )
        }
    }

    // Android provides no public API for OEM-customized SCREEN_BRIGHTNESS upper bounds across API 24-35.
    @SuppressLint("DiscouragedApi")
    private fun detectSystemMaxBrightness(): Double {
        return runCatching {
            val res = Resources.getSystem()
            val id = res.getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android")
            val maxVal = if (id != 0) res.getInteger(id) else 255
            maxVal.coerceIn(255, 65_535).toDouble()
        }.getOrDefault(255.0)
    }

    private fun readScreenBrightnessFraction(): Double {
        return runCatching {
            val b = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128)
            if (b > maxBrightnessScale) {
                // Adapt to OEMs (e.g. Xiaomi MIUI/HyperOS 0..4095) whose runtime scale exceeds config default
                maxBrightnessScale = when {
                    b <= 2_047 -> 2_047.0
                    b <= 4_095 -> 4_095.0
                    b <= 16_383 -> 16_383.0
                    else -> b.toDouble()
                }
            }
            (b / maxBrightnessScale).coerceIn(0.0, 1.0)
        }.getOrDefault(0.5)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val v = event.values.firstOrNull()?.toDouble() ?: return
        if (!v.isFinite()) return
        when (event.sensor.type) {
            Sensor.TYPE_AMBIENT_TEMPERATURE -> hwAmbC = v
            Sensor.TYPE_RELATIVE_HUMIDITY -> hwRhPct = v.coerceIn(0.0, 100.0)
            Sensor.TYPE_PRESSURE -> hwPressHpa = v.coerceIn(500.0, 1150.0)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
