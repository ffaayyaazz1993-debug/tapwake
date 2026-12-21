package com.tapwake.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Detects a "pick up to wake" gesture using only the accelerometer.
 *
 * Geometry: gravity points through the screen (z) when the phone lies flat and
 * along the long edge (y) when upright, so acos(|gz| / |g|) is the tilt away
 * from flat in degrees (0 flat, 90 upright).
 *
 * The rest does NOT have to be flat. A phone propped on a surface at a negative
 * or inclined angle must still wake when picked up, so "rest" is detected as
 * stillness (low linear acceleration) at ANY orientation, not a flat-only zone.
 *
 * State machine:
 *  1. Phone is still (any angle) -> record restSince + restAngle.
 *  2. Phone starts moving -> record leftRestAt (the pickup began).
 *  3. It tilts further upright than the rest angle AND reaches the user's
 *     sensitivity, quickly and with a fast enough angular rate -> fire once.
 *  4. A flat (near-zero tilt), deliberate horizontal slide that comes to rest
 *     again -> horizontal wake.
 *
 * Guards: a minimum rest dwell (was actually set down), a short rise window and
 * a minimum angular rate (a fast pickup, not a slow lean), a debounce, plus the
 * edge-case guards below.
 *
 * Edge-case robustness:
 *  * magnitude < 0.5f / garbage samples: raw-magnitude validity gate; sustained
 *    invalid samples (freefall) abort any in-flight gesture instead of letting
 *    a stale frozen gravity vector fake a tilt after the drop.
 *  * sensor discontinuities (spikes): single-sample linear jumps vs the frozen
 *    gravity vector are skipped without touching state.
 *  * rapid tilt transitions: tilting away then back to flat mid-gesture aborts
 *    the tilt attempt; a mid-lift dip of 10+ degrees aborts too.
 *  * partial slides that cancel mid-motion: flat moves shorter than
 *    FLAT_MOVE_MIN_MS are discarded on settle; tilting up cancels flat tracking.
 *  * concurrent tilt + flat: flat tracking is cancelled the moment the phone
 *    tilts up (>= FLAT_ANGLE_MAX); tilt and flat paths keep independent debounces.
 *  * no wake during walking / pocket: rest orientation must stay within
 *    REST_ANGLE_DRIFT_MAX while dwell accumulates, and sustained motion without
 *    a settle aborts the gesture (GESTURE_MOTION_CAP_MS).
 */
class LiftWakeEngine(
    context: Context,
    private val onLift: () -> Unit,
) : SensorEventListener {

    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelerometer: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val powerManager =
        context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private var listening = false
    private var armed = false
    private val gravity = FloatArray(3)
    private var gravityReady = false

    /* Rest tracking */
    private var restSince = 0L
    private var restAngle = 0f               // orientation when rest began (drift guard)
    private var restAngleSeeded = false      // true once restAngle came from a real sample
    private var restAnchorAt = 0L            // last periodic rest re-anchor (long-rest freshness)
    private var leftRestAt = 0L              // moment the phone left its rest pose
    private var moveMinAngle = Float.MAX_VALUE
    private var minAngleAt = 0L
    private var movePeakAngle = 0f           // highest tilt reached in this gesture
    private var tiltedAway = false           // true once the gesture left the flat band
    private var lastStillAt = 0L             // last sample below STILL_THRESHOLD

    /* Flat (horizontal) move tracking */
    private var flatMoveSince = 0L

    /* Debounce - separate per path so neither path suppresses the other */
    private var lastTiltWakeAt = 0L
    private var lastFlatWakeAt = 0L

    /* Sample hygiene */
    private var invalidStreak = 0

    /** Sensor timestamps are reset on every registration/arm cycle. */
    private var lastSensorEventAt = 0L
    private var listenerRegisteredAt = 0L
    private var lastRegistrationAttemptAt = 0L
    private var registrationFailureLogged = false
    private var lastUiUpdateAt = 0L
    private var lastUiTilt = Float.MAX_VALUE

    /** Sensor delivery watchdog, including the case where the first callback never arrives. */
    private val sensorWatchdog = Handler(Looper.getMainLooper())
    private var sensorWatchdogRunnable: Runnable? = null

    /** Degrees of tilt away from flat required to fire. Set by the user. */
    var sensitivityDegrees: Float = DEFAULT_SENSITIVITY_DEGREES
        set(value) { field = value.coerceIn(MIN_SENSITIVITY_DEGREES, MAX_SENSITIVITY_DEGREES) }

    fun start() {
        val sensor = accelerometer ?: run {
            Log.w(TAG, "No accelerometer - pick up to wake unavailable")
            return
        }
        if (!listening) registerAccelerometer(sensor)
        startSensorWatchdog()
    }

    private fun registerAccelerometer(sensor: Sensor): Boolean {
        val now = SystemClock.elapsedRealtime()
        lastRegistrationAttemptAt = now
        lastSensorEventAt = 0L
        val registered = sensorManager?.registerListener(
            this,
            sensor,
            SensorManager.SENSOR_DELAY_NORMAL,
            0
        ) == true
        listening = registered
        listenerRegisteredAt = if (registered) now else 0L

        if (registered) {
            registrationFailureLogged = false
            Log.i(TAG, "Accelerometer listener registered (SENSOR_DELAY_NORMAL)")
        } else if (!registrationFailureLogged) {
            registrationFailureLogged = true
            Log.w(TAG, "Accelerometer registration rejected; watchdog will retry")
        }
        return registered
    }

    private fun unregisterAccelerometer() {
        if (listening) sensorManager?.unregisterListener(this)
        listening = false
        listenerRegisteredAt = 0L
        lastSensorEventAt = 0L
        registrationFailureLogged = false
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
                if (armed) {
                    val now = SystemClock.elapsedRealtime()
                    if (!listening) {
                        if (now - lastRegistrationAttemptAt >= WATCHDOG_POLL_MS) {
                            accelerometer?.let { registerAccelerometer(it) }
                        }
                    } else {
                        // Use registration time until the first sensor callback arrives.
                        val lastSignal = if (lastSensorEventAt > 0L) {
                            lastSensorEventAt
                        } else {
                            listenerRegisteredAt
                        }
                        if (lastSignal > 0L && now - lastSignal >= SENSOR_GAP_MS) {
                            rearmAfterSensorGap()
                        }
                    }
                }
                sensorWatchdog.postDelayed(this, WATCHDOG_POLL_MS)
            }
        }
        sensorWatchdogRunnable = runnable
        sensorWatchdog.postDelayed(runnable, WATCHDOG_POLL_MS)
    }

    private fun stopSensorWatchdog() {
        sensorWatchdogRunnable?.let { sensorWatchdog.removeCallbacks(it) }
        sensorWatchdogRunnable = null
    }

    /**
     * Doze can silently suspend sensor delivery from a registered listener.
     * Re-register to restart delivery, then re-arm so the current pose becomes
     * the fresh rest reference (the pre-gap rest is no longer trustworthy).
     */
    private fun rearmAfterSensorGap() {
        val now = SystemClock.elapsedRealtime()
        unregisterAccelerometer()
        resetState()
        // The phone was already at rest before the listener stalled. Start a
        // fresh dwell anchor now; do not leave restSince at zero after recovery.
        restSince = now
        restAnchorAt = now
        val registered = accelerometer?.let { registerAccelerometer(it) } == true
        Log.w(
            TAG,
            "Sensor gap >=${SENSOR_GAP_MS}ms; listener re-register=$registered " +
                "(deviceIdle=${powerManager?.isDeviceIdleMode == true})"
        )
    }

    fun arm() {
        armed = true
        resetState()
        // Anchor the rest dwell at arm time instead of waiting for the first
        // still sensor sample. A phone that has rested for hours must satisfy
        // REST_DWELL_MS the instant it is picked up; recording restSince only
        // motion has already begun leaves restDwell near zero and the wake is
        // rejected as "never really set down" - exactly the slow-wake-after-
        // long-rest failure.
        restSince = SystemClock.elapsedRealtime()
        restAnchorAt = restSince
        lastSensorEventAt = 0L
        if (!listening) accelerometer?.let { registerAccelerometer(it) }
        if (sensorWatchdogRunnable == null) startSensorWatchdog()
        TapLog.d("TAPWAK", "Pickup watcher armed (sensitivity=${sensitivityDegrees} deg)")
    }

    fun disarm() {
        armed = false
        resetState()
    }

    private fun resetState() {
        restSince = 0L
        restAngle = 0f
        restAngleSeeded = false
        leftRestAt = 0L
        moveMinAngle = Float.MAX_VALUE
        minAngleAt = 0L
        movePeakAngle = 0f
        tiltedAway = false
        flatMoveSince = 0L
        lastStillAt = 0L
        gravityReady = false
        invalidStreak = 0
        TapLog.d("TAPWAK", "Watcher state reset")
    }

    /** Abort an in-flight gesture. keepRest preserves the last valid rest pose. */
    private fun abortGesture(keepRest: Boolean) {
        leftRestAt = 0L
        moveMinAngle = Float.MAX_VALUE
        minAngleAt = 0L
        movePeakAngle = 0f
        tiltedAway = false
        flatMoveSince = 0L
        if (!keepRest) {
            restSince = 0L
            restAngle = 0f
            restAngleSeeded = false
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!armed || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return

        val raw = event.values
        val now = SystemClock.elapsedRealtime()
        val firstSampleThisRegistration = lastSensorEventAt == 0L
        lastSensorEventAt = now
        if (firstSampleThisRegistration && listenerRegisteredAt > 0L) {
            Log.i(TAG, "First accelerometer sample received after ${now - listenerRegisteredAt}ms")
        }

        /* ---------- sample hygiene: garbage / freefall / discontinuities ---------- */
        val rawMag = sqrt(raw[0] * raw[0] + raw[1] * raw[1] + raw[2] * raw[2])
        val linearPrev = if (gravityReady) {
            val dx = raw[0] - gravity[0]
            val dy = raw[1] - gravity[1]
            val dz = raw[2] - gravity[2]
            sqrt(dx * dx + dy * dy + dz * dz)
        } else 0f
        val invalid =
            rawMag < MAGNITUDE_MIN || rawMag > MAGNITUDE_MAX || linearPrev > SPIKE_LINEAR_CEIL

        if (invalid) {
            invalidStreak++
            if (invalidStreak >= INVALID_STREAK_MAX) {
                // Sustained garbage or freefall: kill any in-flight gesture so a
                // stale gravity vector cannot fabricate a tilt when motion returns.
                abortGesture(keepRest = true)
                TapLog.w("TAPWAK", "Invalid sensor samples (streak=$invalidStreak) - gesture aborted")
            }
            return // gravity frozen; nothing else touched
        }
        invalidStreak = 0

        /* Gravity low-pass (only from plausible samples) */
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
                        val roll = Math.toDegrees(Math.atan2(gx.toDouble(), gz.toDouble())).toFloat()
                val uiNow = SystemClock.elapsedRealtime()
                if (uiNow - lastUiUpdateAt >= 100L || abs(angle - lastUiTilt) >= 0.5f) {
                    lastUiUpdateAt = uiNow
                    lastUiTilt = angle
                    AngleReadoutState.update(pitch, roll, angle, sensitivityDegrees)
                }

                /* Linear acceleration (gravity removed) tells us still vs moving. */
        val dx = raw[0] - gravity[0]
        val dy = raw[1] - gravity[1]
        val dz = raw[2] - gravity[2]
        val linear = sqrt(dx * dx + dy * dy + dz * dz)

        if (linear < STILL_THRESHOLD) {
            lastStillAt = now

            // Flat slide / straight-up lift that has come to rest again -> horizontal wake
            if (flatMoveSince != 0L && now - flatMoveSince >= FLAT_MOVE_MIN_MS) {
                fireFlatWake(now)
                return
            }

            // Stationary at ANY angle: a rest, not necessarily flat.
            if (restSince == 0L) {
                restSince = now
                restAnchorAt = now
            }
            if (!restAngleSeeded) {
                // Seed the drift anchor from the first real sample. This must
                // not disturb restSince, which arm() already anchored so a
                // long rest survives into the pickup gesture.
                restAngle = angle
                restAngleSeeded = true
                restAnchorAt = now
            } else if (now - restAnchorAt >= REST_REANCHOR_MS) {
                // Long, still rest: refresh the rest reference every 30s so
                // multi-hour sensor bias drift cannot stale the pose a pickup
                // is measured from. restSince is preserved so the dwell guard
                // still measures from the original set-down (REST_DWELL_MS).
                restAngle = angle
                restAnchorAt = now
                TapLog.d("TAPWAK", "Rest re-anchored during long stillness")
            } else if (abs(angle - restAngle) > REST_ANGLE_DRIFT_MAX) {
                // Orientation drifted while "resting" (walking / pocket): re-anchor
                // instead of accumulating dwell toward a false wake.
                restSince = now
                restAngle = angle
                restAnchorAt = now
            }
            // A gesture attempt that petered out ends here; the rest pose stays valid.
            // Guard each reset so a long stillness spell doesn't rewrite the same
            // values on every accelerometer sample (state churn).
            if (leftRestAt != 0L) leftRestAt = 0L
            if (moveMinAngle != Float.MAX_VALUE) moveMinAngle = Float.MAX_VALUE
            if (movePeakAngle != 0f) movePeakAngle = 0f
            if (tiltedAway) tiltedAway = false
            if (flatMoveSince != 0L) flatMoveSince = 0L
            return
        }

        // Moving. Without a prior rest this is not a pickup.
        if (restSince == 0L) return

        // Sustained motion without a settle aborts the gesture (walking/pocket guard).
        if (leftRestAt != 0L && now - lastStillAt > GESTURE_MOTION_CAP_MS) {
            abortGesture(keepRest = true)
            return
        }

        if (leftRestAt == 0L) {
                    leftRestAt = now
                    moveMinAngle = angle
            minAngleAt = now
            movePeakAngle = angle
            tiltedAway = false
        }
        if (angle < moveMinAngle) {
            moveMinAngle = angle
            minAngleAt = now
        }
        if (angle > movePeakAngle) movePeakAngle = angle
        if (angle >= FLAT_ANGLE_MAX) tiltedAway = true

        // Rapid tilt transition: tilted away, then brought back flat -> abort tilt attempt.
        if (tiltedAway && angle < FLAT_ANGLE_MAX && now - leftRestAt > FLAT_RETURN_DELAY_MS) {
            abortGesture(keepRest = true)
            return
        }

        // Mid-lift dip: phone dipped well below its peak -> not a clean lift.
        if (movePeakAngle > moveMinAngle + UPRIGHT_EPSILON &&
            angle < movePeakAngle - TILT_DIP_EPSILON) {
            abortGesture(keepRest = true)
            return
        }

        // Track a flat (near-zero tilt) horizontal move: slide or straight-up lift
        val isFlat = angle < FLAT_ANGLE_MAX
        val isHardMove = linear >= HORIZONTAL_LINEAR_FLOOR
        if (isFlat && isHardMove && flatMoveSince == 0L) flatMoveSince = now
        if (!isFlat) flatMoveSince = 0L   // tilted up - cancel flat gesture, tilt path handles it

        // Use the unsigned gravity tilt, not absolute pitch/roll cut-offs.
        // Pitch/roll change sign and range with portrait/landscape grip; an
        // absolute pitch >= -5 or roll +/-30 gate rejects valid pickup angles.
        // The tilt magnitude is 0..90 degrees and is already direction-agnostic.
        val movedUpright = angle > moveMinAngle + UPRIGHT_EPSILON
        val reachedThreshold = angle >= sensitivityDegrees
        if (movedUpright && reachedThreshold) {
            fireTiltWake(now, angle, pitch, roll)
            return
        }

        // Lift window expired: nothing fired
        if (now - leftRestAt > LIFT_WINDOW_MS) {
            abortGesture(keepRest = false)
        }
    }

    private fun fireTiltWake(now: Long, angle: Float, pitch: Float, roll: Float) {
        val restDwell = leftRestAt - restSince
        val riseDuration = now - leftRestAt
        val riseSinceMin = now - minAngleAt
        val rate = if (riseSinceMin > 0) (angle - moveMinAngle) / (riseSinceMin / 1000f) else Float.MAX_VALUE
        val fromAngle = moveMinAngle
        abortGesture(keepRest = false)

        if (restDwell < REST_DWELL_MS) return          // never really set down
                if (riseDuration > LIFT_WINDOW_MS) return      // too slow to be a pickup
                if (rate < MIN_LIFT_RATE) return               // a slow lean, not a lift
                if (now - lastTiltWakeAt < DEBOUNCE_MS) return // per-path debounce

        lastTiltWakeAt = now
        armed = false
        TapLog.d(
            "TAPWAK",
            "Pickup detected (tilt): pitch=$pitch roll=$roll angle=$angle deg from rest $fromAngle deg (rest ${restDwell}ms, rise ${riseDuration}ms, rate ${rate.toInt()} deg/s)"
        )
        onLift()
    }

    private fun fireFlatWake(now: Long) {
        val flatHeld = now - flatMoveSince
        val restDwell = leftRestAt - restSince
        abortGesture(keepRest = false)

        if (restDwell < REST_DWELL_MS) return          // phone wasn't really set down
        if (now - lastFlatWakeAt < DEBOUNCE_MS) return // per-path debounce

        lastFlatWakeAt = now
        armed = false
        TapLog.d(
            "TAPWAK",
            "Pickup detected (flat/horizontal): rest ${restDwell}ms, flat-move ${flatHeld}ms, angle ${Math.toDegrees(acos(((gravity[2] / sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2])).toDouble().coerceIn(-1.0, 1.0)))).toFloat().toInt()} deg"
        )
        onLift()
    }

    companion object {
        private const val TAG = "TapWakeRaise"
        private const val FILTER_ALPHA = 0.8f
        private const val STILL_THRESHOLD = 0.5f      // m/s^2 linear below this = at rest

        // Sample validity: freefall and garbage clips fall outside this band.
        private const val MAGNITUDE_MIN = 0.5f        // m/s^2 raw magnitude floor
        private const val MAGNITUDE_MAX = 40f         // m/s^2 raw magnitude ceiling
        private const val INVALID_STREAK_MAX = 3      // sustained invalid samples abort the gesture
        private const val SPIKE_LINEAR_CEIL = 12f     // m/s^2 single-sample jump vs frozen gravity

        private const val UPRIGHT_EPSILON = 2f        // minimum tilt progress during pickup
        private const val REST_DWELL_MS = 300L
        private const val LIFT_WINDOW_MS = 800L
        private const val FLAT_ANGLE_MAX = 15f        // degrees: phone treated as flat
        private const val HORIZONTAL_LINEAR_FLOOR = 0.7f  // m/s^2 deliberate flat move
        private const val FLAT_MOVE_MIN_MS = 150L     // min flat-move duration before settle counts
        private const val REST_ANGLE_DRIFT_MAX = 20f  // rest orientation must stay this stable
        private const val TILT_DIP_EPSILON = 10f      // mid-lift dip of this size aborts
        private const val FLAT_RETURN_DELAY_MS = 150L // return-to-flat abort window
        private const val GESTURE_MOTION_CAP_MS = 2_000L // sustained motion aborts gesture
        private const val MIN_LIFT_RATE = 25f         // deg/s - fast pickup, not a slow lean
        private const val DEBOUNCE_MS = 2_000L

        const val MIN_SENSITIVITY_DEGREES = 5f
        const val MAX_SENSITIVITY_DEGREES = 45f
        const val DEFAULT_SENSITIVITY_DEGREES = 10f

        const val SENSOR_GAP_MS = 5_000L      // no callback this long means the listener stalled
        const val WATCHDOG_POLL_MS = 2_000L   // also retries when the first callback never arrives
        const val REST_REANCHOR_MS = 30_000L  // re-anchor rest reference every 30s during a long rest
    }
}
