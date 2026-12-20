package com.tapwake.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

private const val PREFS_WRITE_DEBOUNCE_MS = 300L

class MainActivity : ComponentActivity() {
    private val resumeTick = mutableStateOf(0)

    /** Re-read on resume so returning from the system overlay screen refreshes it. */
    private val overlayGranted = mutableStateOf(false)
    private val accessibilityEnabled = mutableStateOf(false)
    /** Re-synced on resume because the battery-optimisation dialog launches a
     * settings activity that interrupts scrolling; on return this reflects the
     * real state instead of optimistically assuming the grant succeeded. */
    private val batteryOptimizationsIgnored = mutableStateOf(false)

    private val angleManager by lazy { getSystemService(SensorManager::class.java) }
    private val angleSensor by lazy { angleManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) }
    private var angleListener: SensorEventListener? = null

    private fun registerAngleReader() {
        if (angleListener != null || angleSensor == null) return
        val listener = object : SensorEventListener {
            private var lastAt = 0L
            private var lastTilt = Float.MAX_VALUE
            override fun onSensorChanged(event: SensorEvent) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastAt < 100) return
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val mag = sqrt(gx * gx + gy * gy + gz * gz)
                if (mag <= 0f) return
                val tilt = Math.toDegrees(acos(abs(gz / mag).toDouble())).toFloat()
                val pitch = Math.toDegrees(Math.atan2(-gy.toDouble(), Math.sqrt((gx * gx + gz * gz).toDouble()))).toFloat()
                val roll = Math.toDegrees(Math.atan2(gx.toDouble(), gz.toDouble())).toFloat()
                if (now - lastAt >= 100 || abs(tilt - lastTilt) >= 0.5f) {
                    lastAt = now
                    lastTilt = tilt
                    AngleReadoutState.update(pitch, roll, tilt, Prefs.getLiftSensitivity(this@MainActivity))
                }
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        angleListener = listener
        angleManager.registerListener(listener, angleSensor, SensorManager.SENSOR_DELAY_NORMAL, 0)
    }

    private fun unregisterAngleReader() {
        angleListener?.let { angleManager.unregisterListener(it) }
        angleListener = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overlayGranted.value = Settings.canDrawOverlays(this)
        accessibilityEnabled.value = isAccessibilityEnabled(this)
        batteryOptimizationsIgnored.value = isIgnoringBatteryOptimizations(this)
        // WakeService itself reads SharedPreferences in onStartCommand, so start
        // it on the IO thread instead of blocking onCreate / first composition.
        lifecycleScope.launch(Dispatchers.IO) {
            WakeService.sync(this@MainActivity)
        }
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    HomeScreen(
                        canOverlay = overlayGranted.value,
                        volumeAccessEnabled = accessibilityEnabled.value,
                        batteryOptimizationsIgnored = batteryOptimizationsIgnored.value,
                    )
                }
            }
        }
    }

    override fun onResume() {
            super.onResume()
            resumeTick.value++
            overlayGranted.value = Settings.canDrawOverlays(this)
            accessibilityEnabled.value = isAccessibilityEnabled(this)
            batteryOptimizationsIgnored.value = isIgnoringBatteryOptimizations(this)
            registerAngleReader()
        }

        override fun onPause() {
            unregisterAngleReader()
            super.onPause()
        }

    @Composable
    private fun HomeScreen(
        canOverlay: Boolean,
        volumeAccessEnabled: Boolean,
        batteryOptimizationsIgnored: Boolean,
    ) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        // Read all Prefs once on a background thread at composition start -
        // instead of ~15 synchronous reads on the main thread during composition.
        val prefs = remember(context) { HomeScreenPrefs(context) }
        LaunchedEffect(resumeTick.value) {
                    prefs.load()
                }

        var enabled by prefs.enabled
        var chargingOnly by prefs.chargingOnly
        var liftEnabled by prefs.liftEnabled
        var liftBrightness by prefs.liftBrightness
        var liftSensitivity by prefs.liftSensitivity
        var volumeWake by prefs.volumeWake
        var mediaButtonWake by prefs.mediaButtonWake
        var chargerWake by prefs.chargerWake
        var shakeWake by prefs.shakeWake
        var shakeSensitivity by prefs.shakeSensitivity
        var airWave by prefs.airWave
        var airSensitivity by prefs.airSensitivity
        var tiltLock by prefs.tiltLock
                var tiltLockAngle by prefs.tiltLockAngle
                var fallSleep by prefs.fallSleep
                var fallAdminActive by prefs.fallAdminActive
                val readout by AngleReadoutState.readout.collectAsState()
                        val anyWakeEnabled = enabled || liftEnabled || volumeWake || mediaButtonWake ||
                                    chargerWake || shakeWake || airWave || tiltLock || fallSleep

        // Slider writes are debounced (300 ms after the last drag frame) and the
        // actual SharedPreferences commit runs on Dispatchers.IO, so rapid drags
        // never block the UI thread and never stack up.
        val writeLiftBrightness = rememberDebounceWriter<Float> { value ->
            withContext(Dispatchers.IO) { PrefsAsync.setLiftBrightness(context, value) }
        }
        val writeLiftSensitivity = rememberDebounceWriter<Float> { value ->
            withContext(Dispatchers.IO) { PrefsAsync.setLiftSensitivity(context, value) }
        }
        val writeShakeSensitivity = rememberDebounceWriter<Float> { value ->
            withContext(Dispatchers.IO) { PrefsAsync.setShakeSensitivity(context, value) }
        }
        val writeAirSensitivity = rememberDebounceWriter<Float> { value ->
            withContext(Dispatchers.IO) { PrefsAsync.setAirWaveSensitivity(context, value) }
        }
        val writeTiltLockAngle = rememberDebounceWriter<Float> { value ->
            withContext(Dispatchers.IO) { PrefsAsync.setTiltLockAngle(context, value) }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(20.dp),
        ) {
            item(key = "header") {
                Text("TapWake", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Tap or raise the screen to light it up again.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(20.dp))
            }

            if (!canOverlay) {
                item(key = "permission-card") {
                    PermissionCard(onClick = { openOverlaySettings(context) })
                }
            }

            item(key = "toggle-screen-dim") {
                            ToggleRow(
                                title = "Screen Dim",
                                subtitle = if (canOverlay) "Dims after 30s; double tap wakes" else "Needs overlay permission first",
                    checked = enabled,
                    onChange = { wanted ->
                        if (wanted && !canOverlay) {
                            openOverlaySettings(context)
                        } else {
                            enabled = wanted
                            scope.launch {
                                withContext(Dispatchers.IO) { PrefsAsync.setEnabled(context, wanted) }
                                WakeService.sync(context)
                            }
                        }
                    }
                )
            }

            item(key = "toggle-raise-to-wake") {
                ToggleRow(
                    title = "Raise to wake",
                    subtitle = "The screen wakes directly - no black screen, no glow. The real lock screen appears" +
                        if (batteryOptimizationsIgnored) " • Battery: Unrestricted" else " • Battery optimization ON - exempt TapWake",
                    checked = liftEnabled,
                    onChange = { value ->
                                            liftEnabled = value
                                            scope.launch {
                                                withContext(Dispatchers.IO) { PrefsAsync.setLiftEnabled(context, value) }
                                                if (value) WakeService.start(context) else WakeService.sync(context)
                                            }
                                        }
                )
            }

            if (liftEnabled) {
                item(key = "lift-sliders") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        Text(
                            "Tap screen brightness: ${(liftBrightness * 100).roundToInt()}%",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = liftBrightness,
                            onValueChange = { value ->
                                liftBrightness = value
                                writeLiftBrightness(value)
                            },
                            onValueChangeFinished = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        PrefsAsync.setLiftBrightness(context, liftBrightness)
                                    }
                                    WakeService.sync(context)
                                }
                            },
                            valueRange = 0.03f..0.30f
                        )
                        Text(
                            "Raise sensitivity: ${liftSensitivity.roundToInt()} deg",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = liftSensitivity,
                            onValueChange = { value ->
                                liftSensitivity = value
                                writeLiftSensitivity(value)
                            },
                            onValueChangeFinished = {
                                WakeService.sync(context)
                            },
                            valueRange = 5f..45f,
                            steps = 7
                        )
                        Text(
                                                    "Lower wakes as soon as the phone lifts; higher needs a clearer raise.",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                val r = readout
                                                Text(
                                                    "Pitch ${r?.pitchDeg?.roundToInt() ?: 0}°   Roll ${r?.rollDeg?.roundToInt() ?: 0}°   Tilt ${r?.tiltDeg?.roundToInt() ?: 0}°   Target ${r?.thresholdDeg?.roundToInt() ?: 0}°",
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    listOf(5f, 10f, 15f).forEach { t ->
                                                        val activeT = r?.tiltDeg?.let { tilt -> listOf(5f, 10f, 15f).lastOrNull { it <= tilt } } ?: -1f
                                                        Text(
                                                            if (t == activeT) "● ${t.toInt()}°" else "${t.toInt()}°",
                                                            style = MaterialTheme.typography.labelMedium,
                                                            color = if (t == activeT) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

            item(key = "toggle-volume-keys") {
                ToggleRow(
                    title = "Volume keys to wake",
                    subtitle = if (volumeAccessEnabled) "Pressing volume up or down lights the screen directly, at normal brightness" else "Enable TapWake in Settings > Accessibility for volume keys",
                    checked = volumeWake,
                    onChange = { value ->
                        volumeWake = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setVolumeWakeEnabled(context, value) }
                            WakeService.sync(context)
                        }
                    }
                )
            }

            item(key = "toggle-shake-wake") {
                ToggleRow(
                    title = "Shake to wake",
                    subtitle = "Shake the phone while the screen is off to light it directly, at normal brightness",
                    checked = shakeWake,
                    onChange = { value ->
                        shakeWake = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setShakeEnabled(context, value) }
                            WakeService.sync(context)
                        }
                    }
                )
            }

            if (shakeWake) {
                item(key = "shake-sliders") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        Text(
                            "Shake sensitivity: ${shakeSensitivity.roundToInt()}/10",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = shakeSensitivity,
                            onValueChange = { value ->
                                shakeSensitivity = value
                                writeShakeSensitivity(value)
                            },
                            onValueChangeFinished = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        PrefsAsync.setShakeSensitivity(context, shakeSensitivity)
                                    }
                                    WakeService.sync(context)
                                }
                            },
                            valueRange = 1f..10f,
                            steps = 8
                        )
                        Text(
                            "Lower wakes on a gentle nudge; higher ignores small movements.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item(key = "toggle-air-wave") {
                ToggleRow(
                    title = "Air wave to wake",
                    subtitle = "Wave your hand over the proximity sensor while the screen is off",
                    checked = airWave,
                    onChange = { value ->
                        airWave = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setAirWaveEnabled(context, value) }
                            WakeService.sync(context)
                        }
                    }
                )
            }

            if (airWave) {
                item(key = "air-wave") {
                    val sensorInfo = remember { AirWaveEngine.info(context) }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        Text(
                            "Air sensitivity: ${airSensitivity.roundToInt()}/10",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = airSensitivity,
                            onValueChange = { value ->
                                airSensitivity = value
                                writeAirSensitivity(value)
                            },
                            onValueChangeFinished = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        PrefsAsync.setAirWaveSensitivity(context, airSensitivity)
                                    }
                                    WakeService.sync(context)
                                }
                            },
                            valueRange = 1f..10f,
                            steps = 8
                        )
                        Text(
                            if (airSensitivity.roundToInt() <= 2)
                                "Two quick waves are required to avoid pocket and bed false wakes."
                            else
                                "One clear wave wakes the screen.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            if (sensorInfo.available)
                                "Proximity: ${sensorInfo.name} · wake-up=${sensorInfo.wakeUp} · range=${sensorInfo.maxRange} cm"
                            else
                                "No proximity sensor found. Air wave will not work on this device.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        AirWaveDebugText()
                    }
                }
            }

            item(key = "toggle-headset-button") {
                ToggleRow(
                    title = "Headset button to wake",
                    subtitle = "Play/pause on wired or Bluetooth headphones wakes the screen",
                    checked = mediaButtonWake,
                    onChange = { value ->
                        mediaButtonWake = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setMediaButtonWakeEnabled(context, value) }
                            WakeService.sync(context)
                        }
                    }
                )
            }

            item(key = "toggle-charger-wake") {
                ToggleRow(
                    title = "Charger to wake",
                    subtitle = "Plugging in the USB cable lights the screen",
                    checked = chargerWake,
                    onChange = { value ->
                        chargerWake = value
                        scope.launch { withContext(Dispatchers.IO) { PrefsAsync.setChargerWakeEnabled(context, value) } }
                    }
                )
            }

            item(key = "toggle-tilt-lock") {
                ToggleRow(
                    title = "Lean back to lock",
                    subtitle = "After holding it upright, lean the phone back past the angle to lock the screen",
                    checked = tiltLock,
                    onChange = { value ->
                        tiltLock = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setTiltLockEnabled(context, value) }
                            VolumeKeyAccessibilityService.refreshTiltLock()
                            if (value && !volumeAccessEnabled) openAccessibilitySettings(context)
                        }
                    }
                )
            }

            if (tiltLock) {
                item(key = "tilt-lock") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                    ) {
                        Text(
                            "Lock when leaned back: ${tiltLockAngle.roundToInt()} deg from upright",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = tiltLockAngle,
                            onValueChange = { value ->
                                tiltLockAngle = value
                                writeTiltLockAngle(value)
                            },
                            onValueChangeFinished = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        PrefsAsync.setTiltLockAngle(context, tiltLockAngle)
                                    }
                                    VolumeKeyAccessibilityService.refreshTiltLock()
                                }
                            },
                            valueRange = 10f..80f,
                            steps = 13
                        )
                        Text(
                            "The opposite of pick-up-to-wake: lean it back this far and it locks. " +
                                "Locking uses the accessibility service.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!volumeAccessEnabled) {
                                                    Spacer(Modifier.height(8.dp))
                                                    Button(onClick = { openAccessibilitySettings(context) }) {
                                                        Text("Enable accessibility to allow locking")
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    item(key = "toggle-fall-to-sleep") {
                                        ToggleRow(
                                            title = "Fall to sleep",
                                            subtitle = if (fallAdminActive) "Lock when the phone goes from chest to waist (admin active)" else "Chest -> waist locks; fallback: dim + prompt (device admin not active)",
                                            checked = fallSleep,
                                            onChange = { value ->
                                                fallSleep = value
                                                scope.launch {
                                                    withContext(Dispatchers.IO) { PrefsAsync.setFallSleepEnabled(context, value) }
                                                    if (value) FallSleepLock.promptIfNeeded(context)
                                                    WakeService.sync(context)
                                                }
                                            }
                                        )
                                    }

                                    if (fallSleep && !fallAdminActive) {
                                        item(key = "fall-admin-card") {
                                            Surface(
                                                tonalElevation = 2.dp,
                                                shape = MaterialTheme.shapes.medium,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Column(Modifier.padding(16.dp)) {
                                                    Text("Device admin needed for instant lock", style = MaterialTheme.typography.titleMedium)
                                                    Spacer(Modifier.height(6.dp))
                                                    Text(
                                                        "Without Device Admin/DPC, fall-to-sleep dims the screen and shows one prompt; " +
                                                            "the phone still locks on its usual timeout.",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                    Spacer(Modifier.height(12.dp))
                                                    Button(onClick = { FallSleepLock.enableAdmin(context) }) {
                                                        Text("Enable device admin")
                                                    }
                                                }
                                            }
                                            Spacer(Modifier.height(16.dp))
                                        }
                                    }

                                    if (volumeWake && !volumeAccessEnabled) {
                item(key = "volume-access-card") {
                    Surface(
                        tonalElevation = 2.dp,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Volume key access (optional)", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Volume wake runs permanently through TapWake's foreground service " +
                                    "and media session. Accessibility is only a fallback for phones " +
                                    "that block it. Android itself may switch it off after an app " +
                                    "update - volume wake still works without it.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = { openAccessibilitySettings(context) }) {
                                Text("Open Accessibility settings")
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }

            if (liftEnabled && !batteryOptimizationsIgnored) {
                item(key = "battery-optimization") {
                    Surface(
                        tonalElevation = 2.dp,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Battery optimisation", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Some phones pause the watcher while the screen is off unless the app " +
                                    "is excluded from battery optimisation.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = {
                                requestIgnoreBatteryOptimizations(context)
                                // The flag re-syncs from the real state in onResume when the
                                // settings activity returns; do not assume the grant succeeded.
                            }) { Text("Allow unrestricted") }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }

            item(key = "toggle-charging-only") {
                ToggleRow(
                    title = "Only while charging",
                    subtitle = "Keep daily battery drain at zero - the watcher runs only when plugged in",
                    checked = chargingOnly,
                    onChange = { value ->
                        chargingOnly = value
                        scope.launch { withContext(Dispatchers.IO) { PrefsAsync.setChargingOnly(context, value) } }
                    }
                )
                Spacer(Modifier.height(24.dp))
            }

            item(key = "how-it-works") {
                Text("How it works", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Text(
                    "Tap mode: when the screen goes off, TapWake shows a black screen that is awake " +
                        "at near-zero brightness so the digitizer can see your double tap. That black " +
                        "screen is the price of tap-to-wake - a tap has to land on something awake, " +
                        "and nothing awake is invisible. The tap-screen brightness slider sets how " +
                        "dark it is; the display pipeline has to stay active for it, the cost no app " +
                        "can avoid; firmware double-tap-to-wake is cheaper because the touch controller " +
                        "does it with the processor asleep.\n\n" +
                        "Raise mode: only the accelerometer listens. Once the phone tilts past the " +
                        "sensitivity angle, the screen wakes straight to your real lock screen or " +
                        "home - no black screen, no glow - which costs far less than keeping the " +
                        "display lit.\n\n" +
                        "Shake: the accelerometer watches for a deliberate shake at your chosen " +
                        "sensitivity.\n\n" +
                        "Air wave: the proximity sensor sees a hand pass over the phone. Low " +
                        "sensitivity needs two waves; high sensitivity accepts one. A long cover " +
                        "is ignored, so a pocket or pillow will not wake it.\n\n" +
                        "Headset and charger wake use system broadcasts.\n\n" +
                        "Volume keys: when enabled, volume up or down lights the screen directly, at " +
                        "normal brightness. Headset and charger wake use system broadcasts " +
                        "and need no accessibility service.\n\n" +
                        "With 'Only while charging' on, the watcher switches itself off whenever the " +
                        "phone is unplugged, so everyday use costs nothing.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    "A PIN or pattern is still asked for after waking. This app does not bypass " +
                        "your lock screen.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(32.dp))
            }

            item(key = "turn-everything-off") {
                OutlinedButton(
                    onClick = {
                        Prefs.setEnabled(context, false)
                        Prefs.setLiftEnabled(context, false)
                        Prefs.setVolumeWakeEnabled(context, false)
                        Prefs.setMediaButtonWakeEnabled(context, false)
                        Prefs.setChargerWakeEnabled(context, false)
                        Prefs.setShakeEnabled(context, false)
                        Prefs.setAirWaveEnabled(context, false)
                        Prefs.setTiltLockEnabled(context, false)
                                                Prefs.setFallSleepEnabled(context, false)
                                                enabled = false
                                                liftEnabled = false
                                                volumeWake = false
                                                mediaButtonWake = false
                                                chargerWake = false
                                                shakeWake = false
                                                airWave = false
                                                tiltLock = false
                                                fallSleep = false
                        VolumeKeyAccessibilityService.refreshTiltLock()
                        WakeService.sync(context)
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = anyWakeEnabled
                ) { Text("Turn everything off") }
                Spacer(Modifier.height(48.dp))
            }
        }
    }

    @Composable
    private fun AirWaveDebugText() {
        // Scoped to the air-wave item: its own LaunchedEffect + own state, so a
        // 400 ms tick only recomposes the air-wave section, not the whole screen.
        var debug by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            while (isActive) {
                val text = if (AirWaveDebug.eventCount == 0) {
                    "Proximity events: 0 - wave over the sensor while the screen is off"
                } else {
                    "Proximity events: ${AirWaveDebug.eventCount} · value=" +
                        "%.1f".format(AirWaveDebug.lastValue) +
                        " · ${if (AirWaveDebug.lastNear) "near" else "far"}"
                }
                if (text != debug) debug = text
                delay(400L)
            }
        }
        if (debug.isNotBlank()) {
            Text(
                debug,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    @Composable
    private fun PermissionCard(onClick: () -> Unit) {
        Surface(
            tonalElevation = 2.dp,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp)) {
                Text("Display over other apps", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Required so the wake screen can appear above the lock screen.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = onClick) { Text("Allow") }
            }
        }
    }

    @Composable
    private fun ToggleRow(
        title: String,
        subtitle: String?,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ) {
        Surface(
            onClick = { onChange(!checked) },
            shape = RoundedCornerShape(12.dp),
            color = if (checked) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
            border = BorderStroke(
                1.5.dp,
                if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (checked) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                    )
                    if (subtitle != null) {
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (checked) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                    modifier = Modifier
                        .height(36.dp)
                        .width(36.dp)
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        Text(
                            if (checked) "\u2713" else "\u2715",
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (checked) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }

    private fun requestIgnoreBatteryOptimizations(context: Context) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val component = ComponentName(context, VolumeKeyAccessibilityService::class.java).flattenToString()
        return enabled.split(':').any { it.equals(component, ignoreCase = true) }
    }

    private fun openAccessibilitySettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun openOverlaySettings(context: Context) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /**
     * Holds every Preference the home screen needs.
     * All values are read exactly once, in one background pass over the SharedPreferences
     * file, at composition start - instead of ~15 synchronous reads on the main thread
     * during every composition.
     */
    class HomeScreenPrefs(private val context: Context) {
            val enabled = mutableStateOf(true)
            val chargingOnly = mutableStateOf(false)
            val liftEnabled = mutableStateOf(false)
            val liftBrightness = mutableStateOf(0.10f)
            val liftSensitivity = mutableStateOf(10f)
            val volumeWake = mutableStateOf(false)
            val mediaButtonWake = mutableStateOf(false)
            val chargerWake = mutableStateOf(false)
            val shakeWake = mutableStateOf(false)
            val shakeSensitivity = mutableStateOf(4f)
            val airWave = mutableStateOf(false)
            val airSensitivity = mutableStateOf(8f)
            val tiltLock = mutableStateOf(false)
            val tiltLockAngle = mutableStateOf(50f)
            val fallSleep = mutableStateOf(false)
            val fallAdminActive = mutableStateOf(false)

            /** One background pass over the prefs file, then publish all values on the main thread. */
            suspend fun load() {
                val snapshot = withContext(Dispatchers.IO) {
                    Snapshot(
                        enabled = Prefs.isEnabled(context),
                        chargingOnly = Prefs.isChargingOnly(context),
                        liftEnabled = Prefs.isLiftEnabled(context),
                        liftBrightness = Prefs.getLiftBrightness(context),
                        liftSensitivity = Prefs.getLiftSensitivity(context),
                        volumeWake = Prefs.isVolumeWakeEnabled(context),
                        mediaButtonWake = Prefs.isMediaButtonWakeEnabled(context),
                        chargerWake = Prefs.isChargerWakeEnabled(context),
                        shakeWake = Prefs.isShakeEnabled(context),
                        shakeSensitivity = Prefs.getShakeSensitivity(context),
                        airWave = Prefs.isAirWaveEnabled(context),
                        airSensitivity = Prefs.getAirWaveSensitivity(context),
                        tiltLock = Prefs.isTiltLockEnabled(context),
                        tiltLockAngle = Prefs.getTiltLockAngle(context),
                        fallSleep = Prefs.isFallSleepEnabled(context),
                        fallAdminActive = FallSleepLock.isAdminActive(context),
                    )
                }
                withContext(Dispatchers.Main) {
                    enabled.value = snapshot.enabled
                    chargingOnly.value = snapshot.chargingOnly
                    liftEnabled.value = snapshot.liftEnabled
                    liftBrightness.value = snapshot.liftBrightness
                    liftSensitivity.value = snapshot.liftSensitivity
                    volumeWake.value = snapshot.volumeWake
                    mediaButtonWake.value = snapshot.mediaButtonWake
                    chargerWake.value = snapshot.chargerWake
                    shakeWake.value = snapshot.shakeWake
                    shakeSensitivity.value = snapshot.shakeSensitivity
                    airWave.value = snapshot.airWave
                    airSensitivity.value = snapshot.airSensitivity
                    tiltLock.value = snapshot.tiltLock
                    tiltLockAngle.value = snapshot.tiltLockAngle
                    fallSleep.value = snapshot.fallSleep
                    fallAdminActive.value = snapshot.fallAdminActive
                }
            }

            private data class Snapshot(
                val enabled: Boolean,
                val chargingOnly: Boolean,
                val liftEnabled: Boolean,
                val liftBrightness: Float,
                val liftSensitivity: Float,
                val volumeWake: Boolean,
                val mediaButtonWake: Boolean,
                val chargerWake: Boolean,
                val shakeWake: Boolean,
                val shakeSensitivity: Float,
                val airWave: Boolean,
                val airSensitivity: Float,
                val tiltLock: Boolean,
                val tiltLockAngle: Float,
                val fallSleep: Boolean,
                val fallAdminActive: Boolean,
            )
        }

    /**
     * Writes slider values to Prefs `debounceMillis` after the last drag frame
     * instead of writing on every drag frame. The actual commit runs on
     * [Dispatchers.IO] via the supplied [onWrite], so rapid drags never block
     * the UI thread and never stack up. The previous pending write is cancelled
     * whenever a newer value arrives, so only the last value is persisted.
     */
    @Composable
    fun <T> rememberDebounceWriter(delayMillis: Long = PREFS_WRITE_DEBOUNCE_MS, onWrite: suspend (T) -> Unit): (T) -> Unit {
        val writerScope = rememberCoroutineScope()
        val pendingJob = remember { arrayOfNulls<Job>(1) }
        val latestWrite = rememberUpdatedState(onWrite)
        DisposableEffect(Unit) {
            onDispose { pendingJob[0]?.cancel() }
        }
        return remember(writerScope, delayMillis) {
            { value: T ->
                pendingJob[0]?.cancel()
                pendingJob[0] = writerScope.launch {
                    delay(delayMillis)
                    latestWrite.value(value)
                }
            }
        }
    }


}
