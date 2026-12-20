package com.tapwake.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Fall-to-sleep state machine (F1 + F2).
 *
 * Chest/upright -> thigh/lower-waist -> lock. The trigger is a downward/away
 * rotation (the long-axis pitch magnitude decreasing) while moving, then a
 * settled window at the waist orientation with low linear acceleration. The
 * raise-to-wake uses a different metric/threshold, and this engine has its own
 * cooldown after a lock/wake so the two cannot ping-pong.
 *
 * Calibration (right-handed thigh/lower-waist band, observed):
 *   pitch ~ -50 deg, roll -20..-30 deg, tilt 50-60 deg - SOFT ZONE, not a
 *   hard-coded single-hand lock. The engine gates on pitch magnitude + tilt
 *   (angle); it does NOT filter roll, so right-handed holds (-20..-30) are
 *   not dropped.
 *
 * Primary lock gate (do not replace with a static angle): relative pitch
 * delta (fallDelta) + low linear acceleration + settled window 600-1200 ms
 * (default 800). The band above is reference/soft; the gate stays dynamic.
 *
 * False-positive guardrails: cooldown 3-5 s after a lock/wake (default 4 s)
 * + hysteresis (the fall threshold != the raise/wake threshold) to separate
 * sitting/pocket/chair transitions from an active chest-to-thigh fall.
 * lockNow() stays gated by Device Admin/DPO; otherwise dim + one prompt +
 * OS timeout fallback (FallSleepLock).
 *
 * States: IDLE -> FALL_CANDIDATE -> COOLDOWN (the settled lock); IDLE ->
 * COOLDOWN on a wake via noteWake(). Aborts: pitch reversal (raising back),
 * sustained motion without a settle (walking/pocket), invalid samples
 * (freefall/garbage).
 *
 * Verification (see logs): 3-5 real right-handed chest -> thigh/mid-thigh
 * lowering cycles + 3 sitting/walking controls. Report ONLY:
 *   - false-lock count (locks on the controls/sitting that are not real falls),
 *   - lock latency (Fall candidate -> Fall settled/locking, from the TapLog
 *     timestamps; the settle window is included).
 * Log lines: "Fall candidate: ...", "Fall settled (...) -> locking", and
 * "Fall aborted: ..." (false candidates); the cooldown lines. The actual
 * 3-5 cycles/3 controls are a physical run (the user/device) - read the
 * counts/latency from logcat; do not hardcode a single-hand angle.
 */
class FallSleepEngine(
    context: Context,
    private val onLock: () -> Unit,
) : SensorEventListener {
    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelerometer: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var listening = false
    private var armed = false
    private val gravity = FloatArray(3)
    private var gravityReady = false
    private var invalidStreak = 0
    private var lastSensorEventAt = 0L
    private val watchdog = Handler(Looper.getMainLooper())
    private var watchdogRunnable: Runnable? = null

    private enum class State { IDLE, FALL_CANDIDATE, COOLDOWN }
    private var state = State.IDLE

    // Rest reference (any orientation; the chest/upright pose is the usual start).
    private var restSince = 0L
    private var restPitch = 0f
    private var restAngle = 0f
    private var restSeeded = false
    private var restAnchorAt = 0L

    // Fall candidate: pitch magnitude decreasing past the threshold/delta.
    private var candidateSince = 0L
    private var candidateMinPitch = Float.MAX_VALUE

    // Settle: stable orientation + low linear acceleration for settleMs.
    private var settleSince = 0L
    private var settlePitch = 0f
    private var settleAngle = 0f

    private var cooldownUntil = 0L

    var fallThresholdDegrees: Float = DEFAULT_FALL_THRESHOLD_DEGREES
        set(value) { field = value.coerceIn(MIN_FALL_THRESHOLD_DEGREES, MAX_FALL_THRESHOLD_DEGREES) }
    var fallDeltaDegrees: Float = DEFAULT_FALL_DELTA_DEGREES
        set(value) { field = value.coerceIn(MIN_FALL_DELTA_DEGREES, MAX_FALL_DELTA_DEGREES) }
    var settleMs: Long = DEFAULT_SETTLE_MS
        set(value) { field = value.coerceIn(MIN_SETTLE_MS, MAX_SETTLE_MS) }
    var cooldownMs: Long = DEFAULT_COOLDOWN_MS
        set(value) { field = value.coerceIn(MIN_COOLDOWN_MS, MAX_COOLDOWN_MS) }

    fun start() {
        val sensor = accelerometer ?: run {
            TapLog.w("TAPWAK", "No accelerometer - fall to sleep unavailable")
            return
        }
        if (!listening) {
            registerAccelerometer(sensor)
            startSensorWatchdog()
            TapLog.d("TAPWAK", "Fall accelerometer listener registered")
        }
    }

    private fun registerAccelerometer(sensor: Sensor) {
        sensorManager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, 0)
        listening = true
    }

    private fun unregisterAccelerometer() {
        if (listening) {
            sensorManager?.unregisterListener(this)
            listening = false
        }
    }

    fun stop() {
        stopSensorWatchdog()
        unregisterAccelerometer()
        disarm()
    }

    private fun startSensorWatchdog() {
        stopSensorWatchdog()
        val runnable = object : Runnable {
            override fun run() {
                if (armed && listening && lastSensorEventAt > 0L) {
                    val gap = SystemClock.elapsedRealtime() - lastSensorEventAt
                    if (gap > SENSOR_GAP_MS) rearmAfterSensorGap()
                }
                watchdog.postDelayed(this, WATCHDOG_POLL_MS)
            }
        }
        watchdogRunnable = runnable
        watchdog.postDelayed(runnable, WATCHDOG_POLL_MS)
    }

    private fun stopSensorWatchdog() {
        watchdogRunnable?.let { watchdog.removeCallbacks(it) }
        watchdogRunnable = null
    }

    private fun rearmAfterSensorGap() {
        val now = SystemClock.elapsedRealtime()
        unregisterAccelerometer()
        accelerometer?.let { registerAccelerometer(it) }
        lastSensorEventAt = now
        resetState()
        TapLog.w("TAPWAK", "No fall sensor events for ${SENSOR_GAP_MS}ms - re-registered listener")
    }

    fun arm() {
        armed = true
        resetState()
        TapLog.d(
            "TAPWAK",
            "Fall watcher armed (threshold=${fallThresholdDegrees} delta=${fallDeltaDegrees} settle=${settleMs}ms cooldown=${cooldownMs}ms)"
        )
    }

    fun disarm() {
        armed = false
        resetState()
    }

    private fun resetState() {
        restSince = 0L
        restPitch = 0f
        restAngle = 0f
        restSeeded = false
        restAnchorAt = 0L
        candidateSince = 0L
        candidateMinPitch = Float.MAX_VALUE
        settleSince = 0L
        settlePitch = 0f
        settleAngle = 0f
        gravityReady = false
        invalidStreak = 0
        TapLog.d("TAPWAK", "Fall watcher state reset")
    }

    /** Call on any wake (raise/keys/external) so the fall cannot fire right after waking. */
    fun noteWake() {
        if (armed) {
            cooldownUntil = maxOf(cooldownUntil, SystemClock.elapsedRealtime() + cooldownMs)
            TapLog.d("TAPWAK", "Fall cooldown after wake: ${cooldownMs}ms")
        }
    }

    /** Debug/test: force the settled-lock path (simulate chest->waist lock). */
    fun simulateLock() {
        if (!armed) return
        if (state != State.IDLE && state != State.FALL_CANDIDATE) return
        doLock(SystemClock.elapsedRealtime(), 0f, 0f, simulated = true)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!armed || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return
        val now = SystemClock.elapsedRealtime()
        if (state == State.COOLDOWN) {
            if (now < cooldownUntil) return
            state = State.IDLE
            candidateSince = 0L
            candidateMinPitch = Float.MAX_VALUE
            settleSince = 0L
        }
        lastSensorEventAt = now

        /* Sample hygiene: garbage / freefall / discontinuities */
        val raw = event.values
        val rawMag = sqrt(raw[0] * raw[0] + raw[1] * raw[1] + raw[2] * raw[2])
        val linearPrev = if (gravityReady) {
            val dx = raw[0] - gravity[0]
            val dy = raw[1] - gravity[1]
            val dz = raw[2] - gravity[2]
            sqrt(dx * dx + dy * dy + dz * dz)
        } else 0f
        if (rawMag < MAGNITUDE_MIN || rawMag > MAGNITUDE_MAX || linearPrev > SPIKE_LINEAR_CEIL) {
            invalidStreak++
            if (invalidStreak >= INVALID_STREAK_MAX) {
                resetMotion(keepRest = true)
                TapLog.w("TAPWAK", "Fall invalid samples (streak=$invalidStreak) - aborted")
            }
            return
        }
        invalidStreak = 0

        if (!gravityReady) {
            System.arraycopy(raw, 0, gravity, 0, 3)
            gravityReady = true
        } else {
            gravity[0] = FILTER_ALPHA * gravity[0] + (1f - FILTER_ALPHA) * raw[0]
            gravity[1] = FILTER_ALPHA * gravity[1] + (1f - FILTER_ALPHA) * raw[1]
            gravity[2] = FILTER_ALPHA * gravity[2] + (1f - FILTER_ALPHA) * raw[2]
        }

        val magnitude = sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2])
        val tiltRatio = (gravity[2] / magnitude).coerceIn(-1f, 1f)
        val angle = Math.toDegrees(acos(abs(tiltRatio).toDouble())).toFloat()
        val gx = gravity[0]
        val gy = gravity[1]
        val gz = gravity[2]
        val pitch = Math.toDegrees(Math.atan2(-gy.toDouble(), Math.sqrt((gx * gx + gz * gz).toDouble()))).toFloat()
        val pitchMag = abs(pitch)

        val dx = raw[0] - gravity[0]
        val dy = raw[1] - gravity[1]
        val dz = raw[2] - gravity[2]
        val linear = sqrt(dx * dx + dy * dy + dz * dz)

        if (linear < STILL_THRESHOLD) {
            when (state) {
                State.FALL_CANDIDATE -> {
                    if (settleSince == 0L) {
                        settleSince = now
                        settlePitch = pitchMag
                        settleAngle = angle
                    } else {
                        val stable = abs(pitchMag - settlePitch) <= SETTLE_BAND_DEGREES &&
                            abs(angle - settleAngle) <= SETTLE_BAND_DEGREES
                        if (stable) {
                            if (now - settleSince >= settleMs && isFallComplete(candidateMinPitch)) {
                                doLock(now, candidateMinPitch, angle)
                                return
                            }
                        } else {
                            settleSince = now
                            settlePitch = pitchMag
                            settleAngle = angle
                        }
                    }
                }
                State.IDLE -> {
                    if (restSince == 0L) {
                        restSince = now
                        restAnchorAt = now
                    }
                    if (!restSeeded) {
                        restPitch = pitchMag
                        restAngle = angle
                        restSeeded = true
                        restAnchorAt = now
                    } else if (now - restAnchorAt >= REST_REANCHOR_MS) {
                        restPitch = pitchMag
                        restAngle = angle
                        restAnchorAt = now
                    } else if (abs(pitchMag - restPitch) > REST_ANGLE_DRIFT_MAX) {
                        restSince = now
                        restPitch = pitchMag
                        restAngle = angle
                        restAnchorAt = now
                    }
                    candidateSince = 0L
                    candidateMinPitch = Float.MAX_VALUE
                    settleSince = 0L
                }
                State.COOLDOWN -> Unit
            }
            return
        }

        // Moving. Without a rest this is not a fall.
        if (restSince == 0L) return

        if (state == State.IDLE) {
            val falling = pitchMag < restPitch - fallDeltaDegrees && pitchMag < fallThresholdDegrees
            if (falling) {
                state = State.FALL_CANDIDATE
                candidateSince = now
                candidateMinPitch = pitchMag
                settleSince = 0L
                TapLog.d("TAPWAK", "Fall candidate: rest ${restPitch} -> ${pitchMag} deg pitch, angle $angle")
            } else if (abs(pitchMag - restPitch) > REST_ANGLE_DRIFT_MAX) {
                // Walking/pocket: re-anchor the rest, never a fall lock.
                restSince = now
                restPitch = pitchMag
                restAngle = angle
                restAnchorAt = now
            }
        } else if (state == State.FALL_CANDIDATE) {
            if (pitchMag > candidateMinPitch + FALL_REVERSAL_EPSILON) {
                resetMotion(keepRest = true)
                TapLog.d("TAPWAK", "Fall aborted: pitch reversed (raising back)")
                return
            }
            if (pitchMag < candidateMinPitch) candidateMinPitch = pitchMag
            if (now - candidateSince > MOTION_CAP_MS) {
                resetMotion(keepRest = true)
                TapLog.d("TAPWAK", "Fall aborted: sustained motion without settle (walking?)")
            }
        }
    }

    private fun isFallComplete(pitchMag: Float): Boolean =
        pitchMag < fallThresholdDegrees && (restPitch - pitchMag) >= fallDeltaDegrees

    private fun doLock(now: Long, pitchMag: Float, angle: Float, simulated: Boolean = false) {
        state = State.COOLDOWN
        cooldownUntil = now + cooldownMs
        armed = false
        TapLog.d(
            "TAPWAK",
            "${if (simulated) "Simulated" else "Fall"} settled (pitch ${pitchMag}°, angle ${angle}°) -> locking; cooldown ${cooldownMs}ms"
        )
        onLock()
    }

    private fun resetMotion(keepRest: Boolean) {
        candidateSince = 0L
        candidateMinPitch = Float.MAX_VALUE
        settleSince = 0L
        settlePitch = 0f
        settleAngle = 0f
        if (!keepRest) {
            restSince = 0L
            restPitch = 0f
            restAngle = 0f
            restSeeded = false
            restAnchorAt = 0L
        }
    }

    companion object {
        private const val FILTER_ALPHA = 0.8f
        private const val STILL_THRESHOLD = 0.5f      // m/s^2 linear below this = at rest
        private const val MAGNITUDE_MIN = 0.5f
        private const val MAGNITUDE_MAX = 40f
        private const val INVALID_STREAK_MAX = 3
        private const val SPIKE_LINEAR_CEIL = 12f
        private const val SETTLE_BAND_DEGREES = 4f
        private const val REST_ANGLE_DRIFT_MAX = 20f
        private const val REST_REANCHOR_MS = 30_000L
        private const val MOTION_CAP_MS = 2_000L
        private const val FALL_REVERSAL_EPSILON = 3f

        const val MIN_FALL_THRESHOLD_DEGREES = 60f
        const val MAX_FALL_THRESHOLD_DEGREES = 90f
        const val DEFAULT_FALL_THRESHOLD_DEGREES = 60f
        const val MIN_FALL_DELTA_DEGREES = 10f
        const val MAX_FALL_DELTA_DEGREES = 40f
        const val DEFAULT_FALL_DELTA_DEGREES = 20f
        const val MIN_SETTLE_MS = 600L
        const val MAX_SETTLE_MS = 1_200L
        const val DEFAULT_SETTLE_MS = 800L
        const val MIN_COOLDOWN_MS = 3_000L
        const val MAX_COOLDOWN_MS = 5_000L
        const val DEFAULT_COOLDOWN_MS = 4_000L

        const val SENSOR_GAP_MS = 5_000L
        const val WATCHDOG_POLL_MS = 5_000L
    }
}