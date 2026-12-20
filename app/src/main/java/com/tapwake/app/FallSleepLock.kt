package com.tapwake.app

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat

/**
 * Lock authority + admin activation for fall-to-sleep (F3).
 *
 * lockNow() needs a Device Admin / DPC. When that capability is missing we do
 * a clean fallback: dim via the existing overlay and show ONE non-intrusive
 * prompt (a notification) with an "Enable admin" action. The OS still locks on
 * its usual timeout if the user ignores it.
 */
object FallSleepLock {

    fun isAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return false
        val admin = runCatching { dpm.isAdminActive(FallAdminReceiver.getComponentName(context)) }.getOrDefault(false)
        // isDeviceOwner is invoked reflectively: it exists on the device but is
        // not always in the compile-time stub, and the DPC path matters here.
        val owner: Boolean = runCatching {
            val m = DevicePolicyManager::class.java.getMethod("isDeviceOwner", String::class.java)
            m.invoke(dpm, context.packageName) as Boolean
        }.getOrDefault(false)
        return admin || owner
    }

    /**
     * Opens the system "Add device admin" screen for FallAdminReceiver.
     * Falls back to the one-shot notification prompt if the screen/OEM blocks it.
     */
    fun enableAdmin(context: Context) {
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
            .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, FallAdminReceiver.getComponentName(context))
        try {
            context.startActivity(intent)
            TapLog.d("TAPWAK", "Device admin activation screen opened")
        } catch (e: ActivityNotFoundException) {
            TapLog.w("TAPWAK", "Device admin screen not found; falling back to prompt", e)
            promptEnableAdmin(context)
        } catch (e: Exception) {
            TapLog.w("TAPWAK", "Device admin launch failed; falling back to prompt", e)
            promptEnableAdmin(context)
        }
    }

    fun lock(context: Context) {
        val admin = isAdminActive(context)
        val kgm = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val kgLocked = kgm?.let { runCatching { it.isKeyguardLocked }.getOrDefault(false) } ?: false
        if (admin) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            if (dpm != null) {
                try {
                    dpm.lockNow()
                    TapLog.d("TAPWAK", "LOCK|adminActive=true lockNow=ok keyguardLocked=$kgLocked")
                    return
                } catch (e: Exception) {
                    TapLog.w("TAPWAK", "LOCK|adminActive=true lockNow=EXCEPTION ${e.javaClass.simpleName}: ${e.message} keyguardLocked=$kgLocked")
                }
            }
        }
        TapLog.w("TAPWAK", "LOCK|adminActive=$admin -> dim + prompt fallback keyguardLocked=$kgLocked")
        fallback(context)
    }

    private fun fallback(context: Context) {
        // Dim: reuse the overlay tap listener at the chosen dim brightness;
        // a tap dismisses it (and the OS timeout still locks on its own schedule).
        val brightness = Prefs.getLiftBrightness(context)
        runCatching {
            context.startActivity(
                Intent(context, OverlayActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(OverlayActivity.EXTRA_WAKE_MODE, OverlayActivity.MODE_TAP)
                    putExtra(OverlayActivity.EXTRA_WAKE_BRIGHTNESS, brightness)
                }
            )
        }
        promptEnableAdmin(context)
    }

    /** One prompt per install/feature cycle; the UI/tile can re-show via promptEnableAdmin(). */
    fun promptEnableAdmin(context: Context) {
        if (Prefs.isFallPromptShown(context)) return
        Prefs.setFallPromptShown(context, true)

        val channelId = "fall_prompt"
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Fall to sleep", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openSettings = Intent(Settings.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val pending = PendingIntent.getActivity(
            context, 0, openSettings,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_wake)
            .setContentTitle("Fall to Sleep needs device admin")
            .setContentText("Instant lock needs Device Admin/DPC. Without it the screen dims and the phone locks on its usual timeout.")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .addAction(NotificationCompat.Action.Builder(0, "Enable admin", pending).build())
            .build()
        manager.notify(2002, notification)
        TapLog.d("TAPWAK", "Fall lock prompt shown (once)")
    }

    /** Call when the user turns the feature on: prompt once if the capability is missing. */
    fun promptIfNeeded(context: Context) {
        if (!isAdminActive(context)) promptEnableAdmin(context)
    }
}