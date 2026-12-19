package com.tapwake.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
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
 *
 * Guards: a minimum rest dwell (was actually set down), a short rise window and
 * a minimum angular rate (a fast pickup, not a slow lean), and a debounce.
 */
class LiftWakeEngine(
    context: Context,
    private val onLift: () -> Unit,
) : SensorEventListener {

    private val sensorManager =
        context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelerometer: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var listening = false
    private var armed = false
    private var gravity = FloatArray(3)
    private var gravityReady = false
    private var restSince = 0L
    private var leftRestAt = 0L
    private var moveMinAngle = Float.MAX_VALUE
    private var minAngleAt = 0L
    private var flatMoveSince = 0L
    private var lastLiftAt = 0L

    /** Degrees of tilt away from flat required to fire. Set by the user. */
    var sensitivityDegrees: Float = DEFAULT_SENSITIVITY_DEGREES
        set(value) { field = value.coerceIn(MIN_SENSITIVITY_DEGREES, MAX_SENSITIVITY_DEGREES) }

    fun start() {
        val sensor = accelerometer ?: run {
            TapLog.w("TAPWAK", "No accelerometer - pick up to wake unavailable")
            return
        }
        if (!listening) {
            sensorManager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI, 400_000)
            listening = true
            TapLog.d("TAPWAK", "Accelerometer listener registered")
        }
    }

    fun stop() {
        if (listening) {
            sensorManager?.unregisterListener(this)
            listening = false
        }
        disarm()
    }

    fun arm() {
        armed = true
        resetState()
        TapLog.d("TAPWAK", "Pickup watcher armed (sensitivity=${sensitivityDegrees} deg)")
    }

    fun disarm() {
        armed = false
        resetState()
    }

    private fun resetState() {
        restSince = 0L
        leftRestAt = 0L
        moveMinAngle = Float.MAX_VALUE
        flatMoveSince = 0L
        gravityReady = false
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onSensorChanged(event: SensorEvent) {
        if (!armed || event.sensor.type != Sensor.TYPE_ACCELEROMETER) return

        val raw = event.values
        if (!gravityReady) {
            System.arraycopy(raw, 0, gravity, 0, 3)
            gravityReady = true
        } else {
            gravity[0] = FILTER_ALPHA * gravity[0] + (1f - FILTER_ALPHA) * raw[0]
            gravity[1] = FILTER_ALPHA * gravity[1] + (1f - FILTER_ALPHA) * raw[1]
            gravity[2] = FILTER_ALPHA * gravity[2] + (1f - FILTER_ALPHA) * raw[2]
        }

        val magnitude = sqrt(gravity[0] * gravity[0] + gravity[1] * gravity[1] + gravity[2] * gravity[2])
        if (magnitude < 0.5f) return

        val tiltRatio = (gravity[2] / magnitude).coerceIn(-1f, 1f)
        val angle = Math.toDegrees(acos(abs(tiltRatio)).toDouble()).toFloat()

        // Linear acceleration (gravity removed) tells us still vs moving.
        val dx = raw[0] - gravity[0]
        val dy = raw[1] - gravity[1]
        val dz = raw[2] - gravity[2]
        val linear = sqrt(dx * dx + dy * dy + dz * dz)
        val now = SystemClock.elapsedRealtime()

        if (linear < STILL_THRESHOLD) {
            // Flat slide / straight-up lift that has come to rest again -> horizontal wake
            if (flatMoveSince != 0L && now - flatMoveSince >= FLAT_MOVE_MIN_MS) {
                fireFlatWake(now)
                return
            }
            flatMoveSince = 0L
            // Stationary at ANY angle: a rest, not necessarily flat.
            if (restSince == 0L) restSince = now
            leftRestAt = 0L
            return
        }

        // Moving. Without a prior rest this is not a pickup.
        if (restSince == 0L) return
        if (leftRestAt == 0L) {
            leftRestAt = now
            moveMinAngle = angle
            minAngleAt = now
        }
        if (angle < moveMinAngle) {
            moveMinAngle = angle
            minAngleAt = now
        }

        // Track a flat (near-zero tilt) horizontal move: slide or straight-up lift
        val isFlat = angle < FLAT_ANGLE_MAX
        val isHardMove = linear >= HORIZONTAL_LINEAR_FLOOR
        if (isFlat && isHardMove && flatMoveSince == 0L) flatMoveSince = now
        if (!isFlat) flatMoveSince = 0L   // tilted up - cancel flat gesture, tilt path handles it

        // Tilt wake: pitch or roll lift past the sensitivity angle
        val movedUpright = angle > moveMinAngle + UPRIGHT_EPSILON
        val reachedThreshold = angle >= sensitivityDegrees
        if (movedUpright && reachedThreshold) {
            fireTiltWake(now, angle)
            return
        }

        // Lift window expired: nothing fired
        if (now - leftRestAt > LIFT_WINDOW_MS) {
            restSince = 0L
            leftRestAt = 0L
            moveMinAngle = Float.MAX_VALUE
            flatMoveSince = 0L
        }
    }

    private fun fireTiltWake(now: Long, angle: Float) {
        val restDwell = leftRestAt - restSince
        val riseDuration = now - leftRestAt
        val riseSinceMin = now - minAngleAt
        val rate = if (riseSinceMin > 0) (angle - moveMinAngle) / (riseSinceMin / 1000f) else Float.MAX_VALUE
        val fromAngle = moveMinAngle
        restSince = 0L
        leftRestAt = 0L
        moveMinAngle = Float.MAX_VALUE
        flatMoveSince = 0L

        if (restDwell < REST_DWELL_MS) return          // never really set down
        if (riseDuration > LIFT_WINDOW_MS) return      // too slow to be a pickup
        if (rate < MIN_LIFT_RATE) return               // a slow lean, not a lift
        if (now - lastLiftAt < DEBOUNCE_MS) return

        lastLiftAt = now
        armed = false
        TapLog.d(
            "TAPWAK",
            "Pickup detected (tilt): $angle deg from rest $fromAngle deg (rest ${restDwell}ms, rise ${riseDuration}ms, rate ${rate.toInt()} deg/s)"
        )
        onLift()
    }

    private fun fireFlatWake(now: Long) {
        val flatHeld = now - flatMoveSince
        val restDwell = leftRestAt - restSince
        restSince = 0L
        leftRestAt = 0L
        moveMinAngle = Float.MAX_VALUE
        flatMoveSince = 0L

        if (restDwell < REST_DWELL_MS) return          // phone wasn't really set down
        if (now - lastLiftAt < DEBOUNCE_MS) return

        lastLiftAt = now
        armed = false
        TapLog.d(
            "TAPWAK",
            "Pickup detected (flat/horizontal): rest ${restDwell}ms, flat-move ${flatHeld}ms"
        )
        onLift()
    }

    companion object {
        private const val FILTER_ALPHA = 0.8f
        private const val STILL_THRESHOLD = 0.5f      // m/s^2 linear below this = at rest
        private const val UPRIGHT_EPSILON = 2f        // must tilt at least this much more upright
        private const val REST_DWELL_MS = 300L
        // Tuned for battery + false-positive rejection:
        //   - shorter lift window: fast cycle, slow drifts/leans expire sooner
        //   - tighter flat zone: tilted pocket bumps no longer count as flat
        //   - higher linear floor: walking micro-bumps rarely sustain this
        //   - longer flat-move hold: step transients (~100-150 ms) are rejected,
        //     deliberate slides/lifts hold longer
        //   - higher lift rate: slow pocket creep is not a pickup
        private const val LIFT_WINDOW_MS = 600L
        private const val FLAT_ANGLE_MAX = 12f      // degrees: phone treated as flat
        private const val HORIZONTAL_LINEAR_FLOOR = 0.9f  // m/s^2 deliberate flat move
        private const val FLAT_MOVE_MIN_MS = 250L   // min flat-move duration before settle counts
        private const val MIN_LIFT_RATE = 30f         // deg/s - fast pickup, not a slow lean
        private const val DEBOUNCE_MS = 2_000L

        const val MIN_SENSITIVITY_DEGREES = 5f
        const val MAX_SENSITIVITY_DEGREES = 45f
        const val DEFAULT_SENSITIVITY_DEGREES = 10f
    }
}
