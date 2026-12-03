package com.tapwake.app

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.GestureDetector
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity

/**
 * Two screens, one class - the wake trigger decides which one runs.
 *
 * TAP mode: the classic double-tap listener. A near-black screen at zero
 * brightness that is awake, so the digitizer can see a double tap while the
 * phone looks asleep. That black surface is the price of tap-to-wake - the tap
 * has to land on something awake, and nothing awake is invisible. On the second
 * tap it restores brightness and finishes, handing the user to the lock screen.
 *
 * DIRECT mode: a raise, a shake, a wave, the volume keys, a headset key or the
 * charger already proved the user's intent, so there is nothing to listen for.
 * The window is transparent, turns the screen on, asks for a non-secure
 * keyguard to be dismissed, and steps aside after a moment. The user lands on
 * the real lock screen or home - never on a black surface to push away.
 */
class OverlayActivity : ComponentActivity() {

    private var detector: GestureDetector? = null
    private var rootView: View? = null
    private val handler = Handler(Looper.getMainLooper())
    private var screenLock: PowerManager.WakeLock? = null

    /** TAP while this run is the black listener; DIRECT from the moment a gesture lands. */
    private var tapMode = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)

        tapMode = intent?.getStringExtra(EXTRA_WAKE_MODE) != MODE_DIRECT
        if (tapMode) setUpTapMode() else setUpDirectMode()

        activeInstance = this
    }

    /**
     * A launch that arrives while an instance already exists (singleInstance +
     * SINGLE_TOP) is delivered here instead of onCreate. A gesture that fires
     * while the black listener is still up must drop the listener and take the
     * direct path instead of leaving the user staring at the black screen.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getStringExtra(EXTRA_WAKE_MODE) == MODE_DIRECT && tapMode) {
            tapMode = false
            setUpDirectMode()
        }
    }

    private fun setUpTapMode() {
        tapMode = true
        TapLog.d("TAPWAK", "Overlay shown - tap mode (black listener waiting for double tap)")

        // The service decides how bright this screen should appear: dark for the
        // tap path, or the brighter dim level chosen on the slider.
        val brightness = intent?.getFloatExtra(EXTRA_WAKE_BRIGHTNESS, BRIGHTNESS_ASLEEP) ?: BRIGHTNESS_ASLEEP
        applyBrightness(brightness)

        val gestureListener = object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(event: MotionEvent): Boolean {
                TapLog.d("TAPWAK", "Double tap detected - waking screen")
                wake()
                return true
            }
        }
        val gestures = GestureDetector(this, gestureListener).apply {
            setIsLongpressEnabled(false)
        }
        detector = gestures

        val view = View(this).apply { setBackgroundColor(BLACK) }
        view.setOnTouchListener { _, event -> gestures.onTouchEvent(event) }
        rootView = view
        setContentView(view)
    }

    /**
     * Be invisible, keep the display on, and get out of the way.
     *
     * The theme paints this window black, so its background is replaced outright
     * and the view is transparent too - the lock screen behind must show through
     * immediately. A non-secure keyguard (swipe or none) is dismissed by the
     * request; a PIN, pattern, password, fingerprint or face unlock is never
     * bypassed and simply stays up.
     *
     * The wake lock is what stops the display dropping again in the moment
     * between this window appearing and the lock screen taking over.
     */
    private fun setUpDirectMode() {
        tapMode = false
        TapLog.d("TAPWAK", "Overlay shown - direct mode (screen on, handing user to the real screen)")

        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.statusBarColor = Color.TRANSPARENT
        applyBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)

        val view = View(this).apply { setBackgroundColor(Color.TRANSPARENT) }
        rootView = view
        setContentView(view)

        runCatching {
            val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            keyguard?.requestDismissKeyguard(this, null)
        }

        screenLock = (getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                    PowerManager.ACQUIRE_CAUSES_WAKEUP or
                    PowerManager.ON_AFTER_RELEASE,
                "TapWake:directWake"
            )
            ?.apply { acquire(DIRECT_HOLD_MS) }

        // Transparent from the first frame, so this delay is invisible: the user
        // already sees the lock screen. The window only stays alive this long to
        // guarantee the display does not drop before it takes over.
        handler.postDelayed({
            if (!isFinishing && !isDestroyed) finish()
        }, DIRECT_FINISH_DELAY_MS)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        screenLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        screenLock = null
        if (activeInstance === this) activeInstance = null
        rootView = null
        detector = null
        super.onDestroy()
    }

    private fun wake() {
        applyBrightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
        finish()
    }

    private fun applyBrightness(brightness: Float) {
        val attributes = window.attributes
        attributes.screenBrightness = brightness
        window.attributes = attributes
    }

    companion object {
        private const val BLACK = 0xFF000000.toInt()
        private const val BRIGHTNESS_ASLEEP = 0.03f

        /** How long the direct wake holds the display on before stepping aside. */
        private const val DIRECT_HOLD_MS = 2_000L

        /** When the transparent window finishes - invisible to the user. */
        private const val DIRECT_FINISH_DELAY_MS = 1_500L

        /** Intent extra: screen brightness this overlay should use when shown. */
        const val EXTRA_WAKE_BRIGHTNESS = "tapwake.wake_brightness"

        /**
         * Intent extra: which screen this launch runs. [MODE_TAP] is the black
         * double-tap listener; [MODE_DIRECT] is a trigger that already fired and
         * must hand the user straight to the real screen.
         */
        const val EXTRA_WAKE_MODE = "tapwake.wake_mode"
        const val MODE_TAP = "tap"
        const val MODE_DIRECT = "direct"

        @Volatile
        private var activeInstance: OverlayActivity? = null

        /** Called when the screen comes on without a double tap - dismiss any leftover overlay. */
        fun finishActive() {
            activeInstance?.runOnUiThread { activeInstance?.finish() }
        }
    }
}
