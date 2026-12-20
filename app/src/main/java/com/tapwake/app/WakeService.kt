package com.tapwake.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Watches for the screen switching off and raises the wake overlay. It is a
 * foreground service so Android does not kill it mid-session; the overlay itself
 * is what allows a background activity start, which needs the SYSTEM_ALERT_WINDOW
 * grant from the user.
 *
 * Also runs the fall-to-sleep watcher while the screen is on (chest -> waist
 * locks); the raise/shake/air/key watchers are screen-off only.
 */
class WakeService : Service() {

    private var screenReceiver: BroadcastReceiver? = null

    /** Accelerometer-based raise-to-wake detector, used when that mode is enabled. */
    private var liftEngine: LiftWakeEngine? = null

    /** Shake-to-wake detector, can run alongside raise/volume watching. */
    private var shakeEngine: ShakeWakeEngine? = null

    /** Proximity wave detector, can run alongside the other screen-off watchers. */
    private var airWaveEngine: AirWaveEngine? = null

    /** Fall-to-sleep state machine, armed while the screen is on. */
    private var fallEngine: FallSleepEngine? = null

    /** Screen-off volume-key wake via a MediaSession remote volume provider. */
    private var volumeWakeSession: VolumeWakeSession? = null

    /**
     * While the screen is off the CPU suspends unless something holds a partial
     * wake lock - and a suspended CPU delivers no accelerometer events, so the
     * raise would never be seen. This lock exists only for that window; it is
     * held indefinitely while armed and released only on disarm (wake, screen
     * on, or service stop), so a long rest never leaves the CPU suspended
     * mid-watch.
     */
    private var keepAwakeLock: PowerManager.WakeLock? = null
    private var liftArmed = false
    private var simulateRegistered = false
    private var volumeRegistered = false
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var watchdogRunnable: Runnable? = null

    /**
     * The overlay turns the screen back on itself, which fires ACTION_SCREEN_ON.
     * That first self-inflicted event must be ignored or the overlay would close
     * immediately after opening.
     */
    private var ignoreNextScreenOn = false

    override fun onCreate() {
        super.onCreate()
        registerScreenReceiver()
        liftEngine = LiftWakeEngine(this) { onLiftDetected() }
        shakeEngine = ShakeWakeEngine(this) { onShakeDetected() }
        airWaveEngine = AirWaveEngine(this) { onAirWaveDetected() }
        fallEngine = FallSleepEngine(this) { onFallLocked() }
        volumeWakeSession = VolumeWakeSession(this) { source ->
            if (source == "media button") onExternalWake(source) else onVolumeWake()
        }
    }

    /** Debug-only trigger: delivers to the dynamic receiver while the service is running. */
    private val simulateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_SIMULATE_LIFT -> {
                    TapLog.d("TAPWAK", "Simulated lift received (dynamic receiver)")
                    onLiftDetected()
                }
                ACTION_SIMULATE_SHAKE -> {
                    TapLog.d("TAPWAK", "Simulated shake received (dynamic receiver)")
                    onShakeDetected()
                }
                ACTION_SIMULATE_AIR_WAVE -> {
                    TapLog.d("TAPWAK", "Simulated air wave received (dynamic receiver)")
                    onAirWaveDetected()
                }
                ACTION_SIMULATE_FALL -> {
                    TapLog.d("TAPWAK", "Simulated fall lock received (dynamic receiver)")
                    fallEngine?.simulateLock()
                }
            }
        }
    }

    /**
     * Volume rocker as a wake key. The system broadcasts VOLUME_CHANGED_ACTION on
     * every volume step; we only act when the screen is off so the keys keep
     * their normal behaviour the rest of the time.
     */
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != VOLUME_CHANGED_ACTION) return
            if (!Prefs.isVolumeWakeEnabled(context)) return
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (powerManager?.isInteractive == true) return // screen on - leave the keys alone
            TapLog.d("TAPWAK", "Volume key while screen off - waking")
            onLiftDetected()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        TapLog.d("TAPWAK", "SVC|restart action=${intent?.action} fallEngine=${fallEngine != null} receiver=${screenReceiver?.let { System.identityHashCode(it) }}")

        // An external trigger (accessibility service / UI test) must not depend
        // on this service having been alive at the moment of the key press.
        when (intent?.action) {
            ACTION_WAKE_EXTERNAL -> {
                onExternalWake(intent.getStringExtra(EXTRA_WAKE_SOURCE) ?: "external")
                return START_STICKY
            }
            ACTION_SIMULATE_LIFT -> {
                TapLog.d("TAPWAK", "Simulated lift received")
                onLiftDetected()
                return START_STICKY
            }
            ACTION_SIMULATE_SHAKE -> {
                TapLog.d("TAPWAK", "Simulated shake received")
                onShakeDetected()
                return START_STICKY
            }
            ACTION_SIMULATE_AIR_WAVE -> {
                TapLog.d("TAPWAK", "Simulated air wave received")
                onAirWaveDetected()
                return START_STICKY
            }
        }

        // If the service is (re)started while the screen is already off and
        // volume wake is on, take control of the volume keys immediately.
        if ((Prefs.isVolumeWakeEnabled(this) || Prefs.isMediaButtonWakeEnabled(this)) &&
            VolumeWakeSession.screenIsOff(this)
        ) {
            volumeWakeSession?.activate()
        }

        if (!simulateRegistered) {
            try {
                registerReceiver(simulateReceiver, IntentFilter().apply {
                    addAction(ACTION_SIMULATE_LIFT)
                    addAction(ACTION_SIMULATE_SHAKE)
                    addAction(ACTION_SIMULATE_AIR_WAVE)
                    addAction(ACTION_SIMULATE_FALL)
                })
                simulateRegistered = true
            } catch (e: SecurityException) {
                TapLog.w("TAPWAK", "Cannot register simulate receiver", e)
            }
        }
        if (!volumeRegistered) {
            try {
                registerReceiver(volumeReceiver, IntentFilter(VOLUME_CHANGED_ACTION))
                volumeRegistered = true
            } catch (e: SecurityException) {
                TapLog.w("TAPWAK", "Cannot register volume receiver", e)
            }
        }

        // Service (re)started while the screen is already off - e.g. after the
        // system killed it during a long rest. Re-arm the gesture/key watchers
        // so the rest keeps being watched instead of waiting for the next
        // screen-off cycle. START_STICKY brings the process back, but nothing
        // re-arms the sensors on that path.
        if (!liftArmed &&
            VolumeWakeSession.screenIsOff(this) &&
            Prefs.isWakeServiceEnabled(this) &&
            Settings.canDrawOverlays(this)
        ) {
            armForScreenOff(this)
        }
        // Service (re)started with the screen on and fall-to-sleep enabled: arm
        // the fall watcher (it is the screen-on mode for this feature).
        if (Prefs.isFallSleepEnabled(this) && !VolumeWakeSession.screenIsOff(this)) {
            armFallForScreenOn(this)
        }

        startWatchdog()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        watchdogRunnable?.let { watchdogHandler.removeCallbacks(it) }
        watchdogRunnable = null
        releaseKeepAwake()
        volumeWakeSession?.deactivate()
        fallEngine?.stop()
        fallEngine = null
        if (simulateRegistered) {
            try { unregisterReceiver(simulateReceiver) } catch (_: IllegalArgumentException) { }
            simulateRegistered = false
        }
        if (volumeRegistered) {
            try { unregisterReceiver(volumeReceiver) } catch (_: IllegalArgumentException) { }
            volumeRegistered = false
        }
        liftEngine?.stop()
        liftEngine = null
        shakeEngine?.stop()
        shakeEngine = null
        airWaveEngine?.stop()
        airWaveEngine = null
        screenReceiver?.let {
                    TapLog.d("TAPWAK", "SVC|destroy receiver=${System.identityHashCode(it)}")
                    runCatching { unregisterReceiver(it) }
                }
                screenReceiver = null
        super.onDestroy()
    }

    private fun registerScreenReceiver() {
        if (screenReceiver != null) return
        val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> onScreenOff(context)
                    Intent.ACTION_SCREEN_ON -> onScreenOn()
                    Intent.ACTION_USER_PRESENT -> onUserPresent(context)
                }
            }
        }
        screenReceiver = receiver
        registerReceiver(receiver, filter)
    }

    private fun onUserPresent(context: Context) {
            // Unlock/keyguard dismiss: idempotent re-arm. No noteWake() here - the
            // cooldown must only come from lockNow (doLock), not from the unlock.
            TapLog.d("TAPWAK", "REC|USER_PRESENT (keyguard dismiss)")
            ensureFallArmed(context)
        }

    private fun onScreenOff(context: Context) {
        val logging = buildString {
            val charging = isCharging(context)
            append("Screen off: enabled=").append(Prefs.isEnabled(context))
            append(", chargingOnly=").append(Prefs.isChargingOnly(context))
            append(", charging=").append(charging)
            append(", liftEnabled=").append(Prefs.isLiftEnabled(context))
            append(", sensitivity=").append(Prefs.getLiftSensitivity(context))
            append(", shake=").append(Prefs.isShakeEnabled(context))
            append(", air=").append(Prefs.isAirWaveEnabled(context))
            append(", fallEnabled=").append(Prefs.isFallSleepEnabled(context))
            append(", canOverlay=").append(Settings.canDrawOverlays(context))
        }
        TapLog.d("TAPWAK", logging)

        if (Prefs.isChargingOnly(context) && !isCharging(context)) return
        if (!Settings.canDrawOverlays(context)) return

        // The fall watcher is a screen-on mode: stop its sensor listener before arming the
        // screen-off watchers (the lock is moot while the screen is off). Keep the engine
        // instance: SCREEN_ON / USER_PRESENT must re-register and re-arm this same state machine.
        fallEngine?.stop()
        TapLog.d("TAPWAK", "REC|SCREEN_OFF (fall stopped; engine retained)")

        // Arm independent screen-off modes before considering the tap-only mode.
        if (armForScreenOff(context)) return
        if (!Prefs.isEnabled(context)) return

        // Tap mode needs no wake lock: the overlay window itself turns the
        // screen back on and holds it while it is visible. Only this path shows
        // the black listener - a tap has to land on something awake.
        ignoreNextScreenOn = true
        TapLog.d("TAPWAK", "Screen off - launching wake overlay")
        val intent = Intent(context, OverlayActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            // Only the tap path has a dim phase; the slider sets how dark it is.
            putExtra(OverlayActivity.EXTRA_WAKE_BRIGHTNESS, Prefs.getLiftBrightness(context))
            putExtra(OverlayActivity.EXTRA_WAKE_MODE, OverlayActivity.MODE_TAP)
        }
        runCatching { context.startActivity(intent) }
    }

    /**
     * Arms the screen-off gesture/key watchers (raise, shake, air wave, volume).
     * Used both when the screen turns off and when this service is (re)started
     * while the screen is already off - for example after the system killed it
     * during a long rest - so the rest keeps being watched instead of waiting
     * for the next screen-off cycle. Returns true if anything was armed.
     */
    private fun armForScreenOff(context: Context): Boolean {
        val lift = Prefs.isLiftEnabled(context)
        val shake = Prefs.isShakeEnabled(context)
        val air = Prefs.isAirWaveEnabled(context)
        val keys = Prefs.isVolumeWakeEnabled(context) || Prefs.isMediaButtonWakeEnabled(context)
        if (!lift && !shake && !air && !keys) return false

        // Gesture/key modes: stay dark until one of the triggers fires.
        // The partial wake lock keeps the CPU alive for sensor events and
        // for the MediaSession volume callback.
        ignoreNextScreenOn = false
        liftArmed = true
        acquireKeepAwake()

        if (lift) {
            liftEngine?.sensitivityDegrees = Prefs.getLiftSensitivity(context)
            liftEngine?.start()
            liftEngine?.arm()
            TapLog.d("TAPWAK", "Armed raise-to-wake - overlay waits for the raise")
        }
        if (shake) {
            shakeEngine?.sensitivity = Prefs.getShakeSensitivity(context)
            shakeEngine?.start()
            shakeEngine?.arm()
        }
        if (air) {
            airWaveEngine?.sensitivity = Prefs.getAirWaveSensitivity(context)
            airWaveEngine?.start()
            airWaveEngine?.arm()
        }
        if (keys) {
            volumeWakeSession?.activate()
            TapLog.d("TAPWAK", "Volume/headset watch also active")
        }
        return true
    }

    /** Idempotent re-arm: re-register only if detached, skip only during the lockNow cooldown. */
        private fun ensureFallArmed(context: Context) {
            val engine = fallEngine ?: run {
                        TapLog.d("TAPWAK", "FALL|skipReason=engine-null receiver=${screenReceiver?.let { System.identityHashCode(it) }}")
                        return
                    }
                    if (!Prefs.isFallSleepEnabled(context)) {
                        TapLog.d("TAPWAK", "FALL|skipReason=fall-disabled receiver=${screenReceiver?.let { System.identityHashCode(it) }}")
                        return
                    }
                    engine.settleMs = Prefs.getFallSettleMs(context)
                    engine.cooldownMs = Prefs.getFallCooldownMs(context)
                    if (!engine.isListening) {
                        engine.start()
                        engine.arm()
                        TapLog.d("TAPWAK", "FALL|armFall(re-register) receiver=${screenReceiver?.let { System.identityHashCode(it) }} listening=${engine.isListening} cooldownRemainingMs=${engine.cooldownRemainingMs} state=${engine.stateName} armed=${engine.isArmed}")
                        return
                    }
                    if (engine.isCooldownActive) {
                        TapLog.d("TAPWAK", "FALL|skipReason=cooldown receiver=${screenReceiver?.let { System.identityHashCode(it) }} listening=${engine.isListening} cooldownRemainingMs=${engine.cooldownRemainingMs} state=${engine.stateName} armed=${engine.isArmed}")
                        return
                    }
                    engine.arm()
                    TapLog.d("TAPWAK", "FALL|armFall receiver=${screenReceiver?.let { System.identityHashCode(it) }} listening=${engine.isListening} cooldownRemainingMs=${engine.cooldownRemainingMs} state=${engine.stateName} armed=${engine.isArmed}")
        }

        /** Arms the fall watcher while the screen is on (the fall mode). */
        private fun armFallForScreenOn(context: Context) {
        val engine = fallEngine ?: return
        if (!Prefs.isFallSleepEnabled(context)) return
        
        engine.settleMs = Prefs.getFallSettleMs(context)
        engine.cooldownMs = Prefs.getFallCooldownMs(context)
        engine.start()
        engine.arm()
        TapLog.d("TAPWAK", "Armed fall-to-sleep (screen on)")
    }

    /** Called by [LiftWakeEngine] when a flat-to-upright raise is detected. */
    private fun onLiftDetected(source: String = "raise") {
        val context = applicationContext
        fallEngine?.noteWake()
        liftArmed = false
        releaseKeepAwake()
        volumeWakeSession?.deactivate()
        shakeEngine?.disarm()
        airWaveEngine?.disarm()
        val sourceEnabled = when (source) {
            "raise" -> Prefs.isLiftEnabled(context)
            "shake" -> Prefs.isShakeEnabled(context)
            "air wave" -> Prefs.isAirWaveEnabled(context)
            "volume" -> Prefs.isVolumeWakeEnabled(context)
            else -> Prefs.isWakeServiceEnabled(context)
        }
        if (!sourceEnabled || !Settings.canDrawOverlays(context)) {
            liftEngine?.stop()
            shakeEngine?.stop()
            airWaveEngine?.stop()
            return
        }
        ignoreNextScreenOn = true
        // The trigger already proved intent, so there is no black listener here:
        // the window is transparent and hands the user straight to the real
        // lock screen (home for a non-secure lock).
        TapLog.d("TAPWAK", "$source detected - waking the screen directly")
        val intent = Intent(context, OverlayActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(OverlayActivity.EXTRA_WAKE_MODE, OverlayActivity.MODE_DIRECT)
        }
        runCatching { context.startActivity(intent) }
    }

    /** Called by [ShakeWakeEngine] when a deliberate shake is detected. */
    private fun onShakeDetected() {
        onLiftDetected("shake")
    }

    /** Called by [AirWaveEngine] when a hand wave is detected. */
    private fun onAirWaveDetected() {
        onLiftDetected("air wave")
    }

    /** Called when the fall state machine settles: lock (admin) or dim+prompt fallback. */
    private fun onFallLocked() {
        FallSleepLock.lock(applicationContext)
    }

    /** Wakes from a source that can run even if this service was killed. */
    private fun onExternalWake(source: String) {
        val sourceEnabled = when (source) {
            "charger" -> Prefs.isChargerWakeEnabled(this)
            "media button" -> Prefs.isMediaButtonWakeEnabled(this)
            else -> Prefs.isWakeServiceEnabled(this)
        }
        if (!sourceEnabled || !Settings.canDrawOverlays(this)) {
            TapLog.w("TAPWAK", "External wake blocked: source=$source enabled=$sourceEnabled overlay=${Settings.canDrawOverlays(this)}")
            return
        }
        fallEngine?.noteWake()
        liftArmed = false
        releaseKeepAwake()
        volumeWakeSession?.deactivate()
        shakeEngine?.disarm()
        airWaveEngine?.disarm()
        ignoreNextScreenOn = true
        // Same as the gesture paths above: the trigger already fired, so the
        // window is transparent and the user goes straight to the real screen.
        TapLog.d("TAPWAK", "External wake ($source) - waking the screen directly")
        val intent = Intent(this, OverlayActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra(OverlayActivity.EXTRA_WAKE_MODE, OverlayActivity.MODE_DIRECT)
        }
        runCatching { startActivity(intent) }
    }

    /** Called by [VolumeWakeSession] when a volume key arrives with the screen off. */
    private fun onVolumeWake() {
        volumeWakeSession?.deactivate()
        onLiftDetected("volume")
    }

    private fun onScreenOn() {
        val wasSelfWake = ignoreNextScreenOn
        ignoreNextScreenOn = false

        // These sensors are only needed while the display is off. Stop their
        // listeners on screen-on instead of leaving no-op callbacks on the UI thread.
        liftArmed = false
        releaseKeepAwake()
        volumeWakeSession?.deactivate()
        liftEngine?.stop()
        shakeEngine?.stop()
        airWaveEngine?.stop()

        // Fall-to-sleep is the screen-on mode: re-arm it (and start the post-
        // wake cooldown so a freshly woken phone does not fall-lock instantly).
        if (Prefs.isFallSleepEnabled(this)) {
                    TapLog.d("TAPWAK", "REC|SCREEN_ON (fall re-arm)")
                    ensureFallArmed(this)
                }

        if (!wasSelfWake) OverlayActivity.finishActive()
    }

    /**
     * A suspended CPU delivers no accelerometer events, so the raise would never
     * be seen without this. Held indefinitely while the watcher is armed and
     * released only on disarm (wake, screen on, or service stop), so a long
     * rest never leaves the CPU suspended mid-watch.
     */
    private fun acquireKeepAwake() {
        if (keepAwakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        keepAwakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TapWake:keepAwake").apply {
            setReferenceCounted(false)
            acquire() // indefinite while armed; released only on disarm/wake
        }
        TapLog.d("TAPWAK", "Partial wake lock acquired (indefinite) - CPU stays up for the accelerometer")
    }

    private fun releaseKeepAwake() {
        keepAwakeLock?.let { if (it.isHeld) it.release() }
        keepAwakeLock = null
    }

    /**
     * Re-checks every 30s that a screen-off volume watcher is still armed. If a
     * ROM tore down the media session or the wake lock, this re-arms it. The
     * service itself is START_STICKY, so Android also restarts it after a kill.
     */
    private fun startWatchdog() {
        if (watchdogRunnable != null) return
        val runnable = object : Runnable {
                    override fun run() {
                        val ctx = this@WakeService
                        if (Prefs.isFallSleepEnabled(ctx)) ensureFallArmed(ctx)
                        if (VolumeWakeSession.screenIsOff(ctx)) {
                    val keys = Prefs.isVolumeWakeEnabled(ctx) || Prefs.isMediaButtonWakeEnabled(ctx)
                    val gestures = keys || Prefs.isLiftEnabled(ctx) ||
                        Prefs.isShakeEnabled(ctx) || Prefs.isAirWaveEnabled(ctx)
                    if (gestures) {
                        // Re-arm only what is missing; do not tear down and rebuild a live session.
                        if (keys && volumeWakeSession?.isActive() != true) volumeWakeSession?.activate()
                        if (keepAwakeLock?.isHeld != true) acquireKeepAwake()
                    }
                }
                watchdogHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
        watchdogRunnable = runnable
        watchdogHandler.postDelayed(runnable, WATCHDOG_INTERVAL_MS)
    }

    private fun isCharging(context: Context): Boolean {
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun buildNotification(): Notification {
        val channelId = "tapwake_service"
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Double-tap to wake", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, channelId)
            .setSmallIcon(R.drawable.ic_wake)
            .setContentTitle("TapWake")
            .setContentText("Pressing the power button arms the wake screen.")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1001

        /** Debug-only: lets adb trigger the raise path on emulators with no accelerometer. */
        const val ACTION_SIMULATE_LIFT = "com.tapwake.app.action.SIMULATE_LIFT"
        const val ACTION_SIMULATE_SHAKE = "com.tapwake.app.action.SIMULATE_SHAKE"
        const val ACTION_SIMULATE_AIR_WAVE = "com.tapwake.app.action.SIMULATE_AIR_WAVE"
        const val ACTION_SIMULATE_FALL = "com.tapwake.app.action.SIMULATE_FALL"

        /** Wake triggered outside the service (accessibility service / UI test). */
        const val ACTION_WAKE_EXTERNAL = "com.tapwake.app.action.WAKE_EXTERNAL"
        const val EXTRA_WAKE_SOURCE = "tapwake.wake_source"

        /** System broadcast sent on every volume step. */
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        /** How often to verify the screen-off volume watcher is still armed. */
        private const val WATCHDOG_INTERVAL_MS = 30_000L

        /** Keep the foreground watcher alive while at least one service-backed mode is enabled. */
        fun sync(context: Context) {
            if (Prefs.isWakeServiceEnabled(context)) start(context) else stop(context)
        }

        fun start(context: Context) {
            val intent = Intent(context, WakeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Called by the accessibility service and the UI test button. */
        fun wakeFromExternal(context: Context, source: String) {
            val intent = Intent(context, WakeService::class.java).apply {
                action = ACTION_WAKE_EXTERNAL
                putExtra(EXTRA_WAKE_SOURCE, source)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Debug-only entry point used by [SimulateLiftReceiver]. */
        fun startWithAction(context: Context, action: String) {
            val intent = Intent(context, WakeService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeService::class.java))
        }
    }
}