package com.tapwake.app

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Prefs {
    const val NAME = "tapwake"
    const val KEY_SCREEN_DIM = "screen_dim_enabled"
    private const val LEGACY_ENABLED = "enabled"
    private const val LEGACY_DOUBLE_TAP = "double_tap_enabled"
    const val KEY_CHARGING_ONLY = "charging_only"
    const val KEY_LIFT_ENABLED = "lift_enabled"
    const val KEY_LIFT_BRIGHTNESS = "lift_brightness"
    const val KEY_LIFT_SENSITIVITY = "lift_sensitivity"
    const val KEY_VOLUME_WAKE = "volume_wake"
    const val KEY_MEDIA_BUTTON_WAKE = "media_button_wake"
    const val KEY_CHARGER_WAKE = "charger_wake"
    const val KEY_SHAKE_ENABLED = "shake_enabled"
    const val KEY_SHAKE_SENSITIVITY = "shake_sensitivity"
    const val KEY_AIR_WAVE_ENABLED = "air_wave_enabled"
    const val KEY_AIR_WAVE_SENSITIVITY = "air_wave_sensitivity"
    const val KEY_AIR_WAVE_MIGRATED = "air_wave_migrated"
    const val KEY_TILT_LOCK_ENABLED = "tilt_lock_enabled"
    const val KEY_TILT_LOCK_ANGLE = "tilt_lock_angle"
    const val KEY_FALL_SLEEP_ENABLED = "fall_sleep_enabled"
    const val KEY_FALL_THRESHOLD = "fall_threshold"
    const val KEY_FALL_SETTLE_MS = "fall_settle_ms"
    const val KEY_FALL_COOLDOWN_MS = "fall_cooldown_ms"
    const val KEY_FALL_PROMPT_SHOWN = "fall_prompt_shown"

    fun isEnabled(context: Context): Boolean {
            val p = prefs(context)
            if (p.contains(KEY_SCREEN_DIM)) return p.getBoolean(KEY_SCREEN_DIM, true)
            val legacy = when {
                p.contains(LEGACY_ENABLED) -> p.getBoolean(LEGACY_ENABLED, true)
                p.contains(LEGACY_DOUBLE_TAP) -> p.getBoolean(LEGACY_DOUBLE_TAP, true)
                else -> true
            }
            p.edit().putBoolean(KEY_SCREEN_DIM, legacy).apply()
            return legacy
        }

    /** True when any mode needs the foreground screen-off watcher service. */
    fun isWakeServiceEnabled(context: Context): Boolean =
        isEnabled(context) ||
            isLiftEnabled(context) ||
            isVolumeWakeEnabled(context) ||
            isMediaButtonWakeEnabled(context) ||
            isShakeEnabled(context) ||
            isAirWaveEnabled(context) ||
            isFallSleepEnabled(context)

    fun setEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_SCREEN_DIM, enabled).apply()
        }

    fun isChargingOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CHARGING_ONLY, false)

    fun setChargingOnly(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CHARGING_ONLY, value).apply()
    }

    fun isLiftEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LIFT_ENABLED, false)

    fun setLiftEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIFT_ENABLED, value).apply()
    }

    /**
     * Brightness of the double-tap listening screen, 0.03..0.30. Gesture,
     * key and charger wakes no longer use it - they hand the user straight to
     * the real screen at normal brightness. The key keeps its old name so
     * existing saved values survive.
     */
    fun getLiftBrightness(context: Context): Float =
        prefs(context).getFloat(KEY_LIFT_BRIGHTNESS, 0.10f)

    fun setLiftBrightness(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_LIFT_BRIGHTNESS, value).apply()
    }

    /**
     * Raise sensitivity in degrees: how far the phone must tilt away from flat
     * before the wake fires. Lower = wakes sooner, higher = needs a clearer lift.
     */
    fun getLiftSensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_LIFT_SENSITIVITY, 10f)

    fun setLiftSensitivity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_LIFT_SENSITIVITY, value).apply()
    }

    /** When on, a volume key press while the screen is off lights the wake screen. */
    fun isVolumeWakeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VOLUME_WAKE, false)

    fun setVolumeWakeEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_VOLUME_WAKE, value).apply()
    }

    fun isMediaButtonWakeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_MEDIA_BUTTON_WAKE, false)

    fun setMediaButtonWakeEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_MEDIA_BUTTON_WAKE, value).apply()
    }

    fun isChargerWakeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CHARGER_WAKE, false)

    fun setChargerWakeEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_CHARGER_WAKE, value).apply()
    }

    /** Shake to wake: off by default. */
    fun isShakeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SHAKE_ENABLED, false)

    fun setShakeEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHAKE_ENABLED, value).apply()
    }

    /** 1 = very sensitive, 10 = needs a firm shake. */
    fun getShakeSensitivity(context: Context): Float =
        prefs(context).getFloat(KEY_SHAKE_SENSITIVITY, 4f)

    fun setShakeSensitivity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_SHAKE_SENSITIVITY, value).apply()
    }

    /** Wave over the proximity sensor to wake; off by default. */
    fun isAirWaveEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AIR_WAVE_ENABLED, false)

    fun setAirWaveEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AIR_WAVE_ENABLED, value).apply()
    }

    /** 1 = easiest, 10 = easiest one-wave detection; only 1-2 need two waves. */
    fun getAirWaveSensitivity(context: Context): Float {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_AIR_WAVE_MIGRATED, false)) {
            val old = prefs.getFloat(KEY_AIR_WAVE_SENSITIVITY, 5f)
            prefs.edit()
                .putFloat(KEY_AIR_WAVE_SENSITIVITY, if (old == 5f) 8f else old)
                .putBoolean(KEY_AIR_WAVE_MIGRATED, true)
                .apply()
        }
        return prefs.getFloat(KEY_AIR_WAVE_SENSITIVITY, 8f)
    }

    fun setAirWaveSensitivity(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_AIR_WAVE_SENSITIVITY, value).apply()
    }

    /** Lean back past an angle (from upright) to lock the screen; off by default. */
    fun isTiltLockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TILT_LOCK_ENABLED, false)

    fun setTiltLockEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_TILT_LOCK_ENABLED, value).apply()
    }

    /** Degrees leaned back from upright that triggers the lock. */
    fun getTiltLockAngle(context: Context): Float =
        prefs(context).getFloat(KEY_TILT_LOCK_ANGLE, 50f)

    fun setTiltLockAngle(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_TILT_LOCK_ANGLE, value).apply()
    }

    /** Fall to sleep: off by default. */
    fun isFallSleepEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FALL_SLEEP_ENABLED, false)

    fun setFallSleepEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_FALL_SLEEP_ENABLED, value).apply()
    }

    /** Pitch magnitude below which the phone counts as waist/low. */
    fun getFallThreshold(context: Context): Float =
        prefs(context).getFloat(KEY_FALL_THRESHOLD, FallSleepEngine.DEFAULT_FALL_THRESHOLD_DEGREES)

    fun setFallThreshold(context: Context, value: Float) {
        prefs(context).edit().putFloat(KEY_FALL_THRESHOLD, value).apply()
    }

    /** Settled window before the lock fires (600..1200 ms). */
    fun getFallSettleMs(context: Context): Long =
        prefs(context).getLong(KEY_FALL_SETTLE_MS, FallSleepEngine.DEFAULT_SETTLE_MS)

    fun setFallSettleMs(context: Context, value: Long) {
        prefs(context).edit().putLong(KEY_FALL_SETTLE_MS, value).apply()
    }

    /** Cooldown after a lock/wake (3..5 s). */
    fun getFallCooldownMs(context: Context): Long =
        prefs(context).getLong(KEY_FALL_COOLDOWN_MS, FallSleepEngine.DEFAULT_COOLDOWN_MS)

    fun setFallCooldownMs(context: Context, value: Long) {
        prefs(context).edit().putLong(KEY_FALL_COOLDOWN_MS, value).apply()
    }

    fun isFallPromptShown(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FALL_PROMPT_SHOWN, false)

    fun setFallPromptShown(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_FALL_PROMPT_SHOWN, value).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)
}

/** All user preferences, captured in one off-main-thread read. */
data class PrefsSnapshot(
    val isEnabled: Boolean = true,
    val isChargingOnly: Boolean = false,
    val isLiftEnabled: Boolean = false,
    val liftBrightness: Float = 0.10f,
    val liftSensitivity: Float = 10f,
    val isVolumeWakeEnabled: Boolean = false,
    val isMediaButtonWakeEnabled: Boolean = false,
    val isChargerWakeEnabled: Boolean = false,
    val isShakeEnabled: Boolean = false,
    val shakeSensitivity: Float = 4f,
    val isAirWaveEnabled: Boolean = false,
    val airSensitivity: Float = 8f,
    val isTiltLockEnabled: Boolean = false,
    val tiltLockAngle: Float = 50f,
    val isFallSleepEnabled: Boolean = false,
    val isFallAdminActive: Boolean = false,
)

/**
 * Reads every preference once. Call from `withContext(Dispatchers.IO)` so the UI
 * thread never blocks on SharedPreferences disk I/O.
 */
fun loadAll(context: Context): PrefsSnapshot =
    PrefsSnapshot(
        isEnabled = Prefs.isEnabled(context),
        isChargingOnly = Prefs.isChargingOnly(context),
        isLiftEnabled = Prefs.isLiftEnabled(context),
        liftBrightness = Prefs.getLiftBrightness(context),
        liftSensitivity = Prefs.getLiftSensitivity(context),
        isVolumeWakeEnabled = Prefs.isVolumeWakeEnabled(context),
        isMediaButtonWakeEnabled = Prefs.isMediaButtonWakeEnabled(context),
        isChargerWakeEnabled = Prefs.isChargerWakeEnabled(context),
        isShakeEnabled = Prefs.isShakeEnabled(context),
        shakeSensitivity = Prefs.getShakeSensitivity(context),
        isAirWaveEnabled = Prefs.isAirWaveEnabled(context),
        airSensitivity = Prefs.getAirWaveSensitivity(context),
        isTiltLockEnabled = Prefs.isTiltLockEnabled(context),
        tiltLockAngle = Prefs.getTiltLockAngle(context),
        isFallSleepEnabled = Prefs.isFallSleepEnabled(context),
        isFallAdminActive = FallSleepLock.isAdminActive(context),
    )

/** Async wrapper around [Prefs] that performs every write on [Dispatchers.IO] */
object PrefsAsync {
    suspend fun setEnabled(context: Context, enabled: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setEnabled(context, enabled)
    }

    suspend fun setChargingOnly(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setChargingOnly(context, value)
    }

    suspend fun setLiftEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setLiftEnabled(context, value)
    }

    suspend fun setLiftBrightness(context: Context, value: Float) = withContext(Dispatchers.IO) {
        Prefs.setLiftBrightness(context, value)
    }

    suspend fun setLiftSensitivity(context: Context, value: Float) = withContext(Dispatchers.IO) {
        Prefs.setLiftSensitivity(context, value)
    }

    suspend fun setVolumeWakeEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setVolumeWakeEnabled(context, value)
    }

    suspend fun setMediaButtonWakeEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setMediaButtonWakeEnabled(context, value)
    }

    suspend fun setChargerWakeEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setChargerWakeEnabled(context, value)
    }

    suspend fun setShakeEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setShakeEnabled(context, value)
    }

    suspend fun setShakeSensitivity(context: Context, value: Float) = withContext(Dispatchers.IO) {
        Prefs.setShakeSensitivity(context, value)
    }

    suspend fun setAirWaveEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setAirWaveEnabled(context, value)
    }

    suspend fun setAirWaveSensitivity(context: Context, value: Float) = withContext(Dispatchers.IO) {
        Prefs.setAirWaveSensitivity(context, value)
    }

    suspend fun setTiltLockEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setTiltLockEnabled(context, value)
    }

    suspend fun setTiltLockAngle(context: Context, value: Float) = withContext(Dispatchers.IO) {
        Prefs.setTiltLockAngle(context, value)
    }

    suspend fun setFallSleepEnabled(context: Context, value: Boolean) = withContext(Dispatchers.IO) {
        Prefs.setFallSleepEnabled(context, value)
    }

    suspend fun setFallThreshold(context: Context, value: Float) = withContext(Dispatchers.IO) {
        Prefs.setFallThreshold(context, value)
    }

    suspend fun setFallSettleMs(context: Context, value: Long) = withContext(Dispatchers.IO) {
        Prefs.setFallSettleMs(context, value)
    }

    suspend fun setFallCooldownMs(context: Context, value: Long) = withContext(Dispatchers.IO) {
        Prefs.setFallCooldownMs(context, value)
    }
}