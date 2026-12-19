package com.tapwake.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Choreographer
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val PREFS_WRITE_DEBOUNCE_MS = 300L

class MainActivity : ComponentActivity() {

    /** Re-read on resume so returning from the system overlay screen refreshes it. */
    private val overlayGranted = mutableStateOf(false)
    private val accessibilityEnabled = mutableStateOf(false)
    /** Re-synced on resume because the battery-optimisation dialog launches a
     * settings activity that interrupts scrolling; on return this reflects the
     * real state instead of optimistically assuming the grant succeeded. */
    private val batteryOptimizationsIgnored = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overlayGranted.value = Settings.canDrawOverlays(this)
        accessibilityEnabled.value = isAccessibilityEnabled(this)
        batteryOptimizationsIgnored.value = isIgnoringBatteryOptimizations(this)
        // WakeService itself reads SharedPreferences in onStartCommand, so start
        // it on the IO thread instead of blocking onCreate / first composition.
        lifecycleScope.launch(Dispatchers.IO) {
            if (Prefs.isEnabled(this@MainActivity)) WakeService.start(this@MainActivity)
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
        overlayGranted.value = Settings.canDrawOverlays(this)
        accessibilityEnabled.value = isAccessibilityEnabled(this)
        batteryOptimizationsIgnored.value = isIgnoringBatteryOptimizations(this)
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
        LaunchedEffect(Unit) {
            scope.launch { prefs.load() }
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
        var airDebug by remember { mutableStateOf("") }

        val jankMonitor = remember { JankMonitor() }
        DisposableEffect(Unit) {
            jankMonitor.start()
            onDispose { jankMonitor.stop() }
        }

        // Proximity debug readout: refreshed every 400 ms while air wave is on.
        // `isActive` makes the loop cancellation-safe when the user toggles air
        // wave off mid-scroll (the effect key changes and the coroutine is
        // cancelled mid-delay instead of leaking), and `airDebug` is cleared on
        // exit. The text is only written when it actually changed, so a steady
        // sensor does not force continuous recomposition.
        LaunchedEffect(airWave) {
            while (isActive && airWave) {
                val text = airWaveDebugText()
                if (text != airDebug) airDebug = text
                delay(400L)
            }
            airDebug = ""
        }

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

            item(key = "toggle-double-tap::enabled=$enabled::canOverlay=$canOverlay") {
                ToggleRow(
                    title = "Double-tap to wake",
                    subtitle = if (canOverlay) "Watching for the screen going off" else "Needs overlay permission first",
                    checked = enabled,
                    onChange = { wanted ->
                        if (wanted && !canOverlay) {
                            openOverlaySettings(context)
                        } else {
                            enabled = wanted
                            scope.launch {
                                withContext(Dispatchers.IO) { PrefsAsync.setEnabled(context, wanted) }
                                if (wanted) WakeService.start(context) else WakeService.stop(context)
                            }
                        }
                    }
                )
            }

            item(key = "toggle-raise-to-wake::liftEnabled=$liftEnabled::enabled=$enabled") {
                ToggleRow(
                    title = "Raise to wake",
                    subtitle = "The screen wakes directly - no black screen, no glow. The real lock screen appears",
                    checked = liftEnabled,
                    onChange = { value ->
                        liftEnabled = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setLiftEnabled(context, value) }
                            if (enabled) WakeService.start(context) else WakeService.stop(context)
                        }
                    }
                )
            }

            if (liftEnabled) {
                item(key = "lift-sliders::liftEnabled=$liftEnabled") {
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
                                    if (enabled) WakeService.start(context)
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
                                if (enabled) WakeService.start(context)
                            },
                            valueRange = 5f..45f,
                            steps = 7
                        )
                        Text(
                            "Lower wakes as soon as the phone lifts; higher needs a clearer raise.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            item(key = "toggle-volume-keys::volumeWake=$volumeWake") {
                ToggleRow(
                    title = "Volume keys to wake",
                    subtitle = "Pressing volume up or down lights the screen directly, at normal brightness",
                    checked = volumeWake,
                    onChange = { value ->
                        volumeWake = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setVolumeWakeEnabled(context, value) }
                            if (enabled) WakeService.start(context) else WakeService.stop(context)
                        }
                    }
                )
            }

            item(key = "toggle-shake-wake::shakeWake=$shakeWake") {
                ToggleRow(
                    title = "Shake to wake",
                    subtitle = "Shake the phone while the screen is off to light it directly, at normal brightness",
                    checked = shakeWake,
                    onChange = { value ->
                        shakeWake = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setShakeEnabled(context, value) }
                            if (enabled) WakeService.start(context) else WakeService.stop(context)
                        }
                    }
                )
            }

            if (shakeWake) {
                item(key = "shake-sliders::shakeWake=$shakeWake") {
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
                                    if (enabled) WakeService.start(context)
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

            item(key = "toggle-air-wave::airWave=$airWave") {
                ToggleRow(
                    title = "Air wave to wake",
                    subtitle = "Wave your hand over the proximity sensor while the screen is off",
                    checked = airWave,
                    onChange = { value ->
                        airWave = value
                        scope.launch {
                            withContext(Dispatchers.IO) { PrefsAsync.setAirWaveEnabled(context, value) }
                            if (enabled) WakeService.start(context) else WakeService.stop(context)
                        }
                    }
                )
            }

            if (airWave) {
                item(key = "air-wave::airWave=$airWave") {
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
                                    if (enabled) WakeService.start(context)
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
                        if (airDebug.isNotBlank()) {
                            Text(
                                airDebug,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            item(key = "toggle-headset-button::mediaButtonWake=$mediaButtonWake") {
                ToggleRow(
                    title = "Headset button to wake",
                    subtitle = "Play/pause on wired or Bluetooth headphones wakes the screen",
                    checked = mediaButtonWake,
                    onChange = { value ->
                        mediaButtonWake = value
                        scope.launch { withContext(Dispatchers.IO) { PrefsAsync.setMediaButtonWakeEnabled(context, value) } }
                    }
                )
            }

            item(key = "toggle-charger-wake::chargerWake=$chargerWake") {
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

            item(key = "toggle-tilt-lock::tiltLock=$tiltLock") {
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
                item(key = "tilt-lock::tiltLock=$tiltLock") {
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

            if (volumeWake && !volumeAccessEnabled) {
                item(key = "volume-access-card::volumeWake=$volumeWake::volumeAccessEnabled=$volumeAccessEnabled") {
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
                item(key = "battery-optimization::liftEnabled=$liftEnabled::batteryOptimizationsIgnored=$batteryOptimizationsIgnored") {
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

            // Choreographer frame-drop readout: jank count only rises on slow
            // frames, interval updates are throttled to a few times per second.
            item(key = "frame-monitor") {
                Text(
                    "Frame monitor: ${jankMonitor.frameIntervalMs.value} ms frame · " +
                        "${jankMonitor.jankCount.value} jank · ${jankMonitor.droppedFrames.value} dropped",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(16.dp))
            }

            item(key = "toggle-charging-only::chargingOnly=$chargingOnly") {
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
                    onClick = { WakeService.stop(context); Prefs.setEnabled(context, false); enabled = false },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = enabled
                ) { Text("Turn everything off") }
                Spacer(Modifier.height(48.dp))
            }
        }
    }

    private fun airWaveDebugText(): String =
        if (AirWaveDebug.eventCount == 0) {
            "Proximity events: 0 - wave over the sensor while the screen is off"
        } else {
            "Proximity events: ${AirWaveDebug.eventCount} · value=" +
                "%.1f".format(AirWaveDebug.lastValue) +
                " · ${if (AirWaveDebug.lastNear) "near" else "far"}"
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
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                if (subtitle != null) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Switch(checked = checked, onCheckedChange = onChange)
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
    fun <T> rememberDebounceWriter(delayMillis: Long = 300, onWrite: suspend (T) -> Unit): (T) -> Unit {
        val writerScope = rememberCoroutineScope()
        var job by remember { mutableStateOf<Job?>(null) }
        val latestWrite = rememberUpdatedState(onWrite)
        DisposableEffect(job) { onDispose { job?.cancel() } }
        return { value ->
            job?.cancel()
            job = writerScope.launch {
                delay(delayMillis)
                withContext(Dispatchers.IO) { latestWrite.value }
            }
        }
    }

    /**
     * Choreographer-based frame-drop monitor. Posts a frame callback on every
     * Choreographer pulse and counts intervals above JANK_THRESHOLD_NS as dropped
     * frames. Counters and the latest interval are exposed as state so the UI can
     * surface jank without blocking the main thread.
     */
    class JankMonitor {
        private val choreographer = Choreographer.getInstance()
        private val _jankCount = mutableStateOf(0)
        val jankCount: State<Int> = _jankCount
        private val _frameIntervalMs = mutableStateOf(0L)
        val frameIntervalMs: State<Long> = _frameIntervalMs
        private val _droppedFrames = mutableStateOf(0L)
        val droppedFrames: State<Long> = _droppedFrames

        private var lastFrameTimeNanos = -1L
        private var lastIntervalNs = 0L
        private var lastStatsFrameNanos = 0L

        private val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (lastFrameTimeNanos >= 0L) {
                    val intervalNs = frameTimeNanos - lastFrameTimeNanos
                    lastIntervalNs = intervalNs
                    if (intervalNs > JANK_THRESHOLD_NS) {
                        _jankCount.value = _jankCount.value + 1
                        _droppedFrames.value = _droppedFrames.value + (intervalNs / FRAME_BUDGET_NS - 1)
                        _frameIntervalMs.value = intervalNs / 1_000_000L
                    } else if (frameTimeNanos - lastStatsFrameNanos >= STATS_REFRESH_NS) {
                        lastStatsFrameNanos = frameTimeNanos
                        _frameIntervalMs.value = intervalNs / 1_000_000L
                    }
                }
                lastFrameTimeNanos = frameTimeNanos
                choreographer.postFrameCallback(this)
            }
        }

        fun start() {
            lastFrameTimeNanos = -1L
            lastStatsFrameNanos = 0L
            choreographer.postFrameCallback(callback)
        }

        fun stop() {
            choreographer.removeFrameCallback(callback)
            lastFrameTimeNanos = -1L
        }

        companion object {
            private const val JANK_THRESHOLD_NS = 24_000_000L // > ~24 ms is visible jank at 60 fps
            private const val FRAME_BUDGET_NS = 16_666_666L
            private const val STATS_REFRESH_NS = 250_000_000L // throttle interval-state updates to ~4/s
        }
    }
}
